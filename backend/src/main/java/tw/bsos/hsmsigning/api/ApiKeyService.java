package tw.bsos.hsmsigning.api;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.JsonNode;
import tw.bsos.hsmsigning.api.ApiStore.KeyDetail;
import tw.bsos.hsmsigning.db.InstitutionLock;
import tw.bsos.hsmsigning.db.RowLockTimeoutException;

/**
 * API Key 的列表、輪替與撤銷。
 * 狀態變更一律先鎖客戶列、在鎖內重讀再判斷，所以「最多一把寬限」「不能撤銷最後一把」在並發下也守得住；簽名不受這把鎖影響。
 * 明文只在產生它的那次回應裡，資料庫存 SHA-256，呼叫紀錄存的是換掉明文的副本。
 */
@Service
public class ApiKeyService {
    private static final String PREFIX = "ak_live_";
    static final String SECRET_NOT_KEPT = "（僅回傳一次，不留存）";

    record Issued(String id, String secret, String hint) {}

    private final ApiStore store;
    private final InstitutionLock lock;
    private final Clock clock;
    private final TransactionTemplate tx;

    ApiKeyService(ApiStore store, InstitutionLock lock, Clock clock, TransactionTemplate tx) {
        this.store = store;
        this.lock = lock;
        this.clock = clock;
        this.tx = tx;
    }

    Reply list(String institutionId, String currentKeyId) {
        Instant now = clock.instant();
        List<KeyDetail> keys = store.keysOf(institutionId);
        return new Reply(Map.of("data", keys.stream().map(k -> view(k, currentKeyId, now)).toList()), "列出 API Key（" + keys.size() + " 把）", null);
    }

    Reply rotate(String institutionId, String callerKeyId, JsonNode request, Audit audit) {
        int graceHours = graceHours(request);
        Map<String, Object> out = locked(() -> tx.execute(s -> {
            lock.lock(institutionId);
            requireNotSuspended(institutionId);
            Instant now = clock.instant();
            // 寬限中的舊金鑰不能輪替：否則外洩的舊金鑰可延長自己的寬限、撤銷使用中的金鑰並拿到新金鑰
            KeyDetail caller = store.findKey(institutionId, callerKeyId);
            if (caller == null || !caller.status().equals("active")) throw new ApiException(409, "KEY_NOT_ACTIVE", "只有使用中的 API Key 能輪替");
            store.revokeOthers(institutionId, callerKeyId, now);   // 更早的寬限中金鑰立即撤銷，同時最多兩把可用
            if (graceHours > 0) store.graceKey(callerKeyId, now.plus(Duration.ofHours(graceHours)));
            else store.revokeKey(callerKeyId, now, "institution");
            Issued fresh = issue(institutionId, "institution");
            // 回應的內容在鎖還握著的時候組好：提交之後才讀，可能讀到別的操作剛改過的狀態
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("apiKey", view(required(store.findKey(institutionId, fresh.id())), null, now));
            result.put("secret", fresh.secret());
            result.put("previous", view(required(store.findKey(institutionId, callerKeyId)), null, now));
            audit.record(institutionId, callerKeyId, "輪替 API Key（寬限 " + graceHours + " 小時）", result, withoutSecret(result));
            return result;
        }));
        return new Reply(out, "輪替 API Key（寬限 " + graceHours + " 小時）", withoutSecret(out));
    }

    /**
     * 認證只在請求開始時看一次客戶狀態，等鎖的期間客戶可能剛被凍結（凍結也拿同一把客戶列鎖）：
     * 鎖內重讀，已停用就不發也不改 Key，跟啟用一樣。否則凍結之後還能輪替出新 Key，恢復時若保留金鑰，這把新 Key 就會留下來。
     */
    private void requireNotSuspended(String institutionId) {
        ApiStore.InstitutionRow ins = store.findInstitution(institutionId);
        if (ins == null) throw new IllegalStateException("通過認證的客戶讀不到");
        if (ins.status().equals("suspended")) throw new ApiException(403, "INSTITUTION_SUSPENDED", "機構已停用，請聯繫服務窗口");
    }

    Reply revoke(String institutionId, String callerKeyId, String keyId, Audit audit) {
        KeyDetail revoked = locked(() -> tx.execute(s -> {
            lock.lock(institutionId);
            requireNotSuspended(institutionId);
            KeyDetail target = store.findKey(institutionId, keyId);
            if (target == null) throw new ApiException(404, "KEY_NOT_FOUND", "API Key 不存在或不屬於本機構");
            if (target.status().equals("revoked") || ApiKeyGrace.ended(target.status(), target.graceUntil(), clock.instant())) throw new ApiException(409, "KEY_ALREADY_REVOKED", "API Key 已是撤銷狀態");
            if (!store.hasOtherActiveKey(institutionId, keyId)) {
                // 另一把還在寬限期內時客戶手上有兩把能用的，「唯一可用」說不通：說明寬限中的不算，並指出下一步
                boolean otherInGrace = target.status().equals("active") && store.hasOtherGraceKey(institutionId, keyId, clock.instant());
                throw new ApiException(409, "LAST_KEY_CANNOT_REVOKE", otherInGrace ? "不能撤銷唯一使用中的 API Key；寬限中的不算，請先輪替再撤銷" : "不能撤銷唯一可用的 API Key");
            }
            store.revokeKey(keyId, clock.instant(), "institution");
            KeyDetail done = required(store.findKey(institutionId, keyId));
            audit.record(institutionId, callerKeyId, "撤銷 API Key " + done.hint(), revokedView(done), null);
            return done;
        }));
        return new Reply(revokedView(revoked), "撤銷 API Key " + revoked.hint(), null);
    }

    /** 產生並寫入一把新的使用中金鑰；明文只在回傳值裡，資料庫只存 SHA-256。必須在交易內呼叫（啟用與輪替共用）。 */
    Issued issue(String institutionId, String createdBy) {
        String secret = PREFIX + Ids.randomString(40);
        String id = Ids.newId("key");
        String hint = secret.substring(0, PREFIX.length() + 4) + "…" + secret.substring(secret.length() - 4);
        store.insertApiKey(id, institutionId, KeyHash.of(secret), hint, createdBy);
        return new Issued(id, secret, hint);
    }

    static <T> T locked(java.util.function.Supplier<T> action) {
        try {
            return action.get();
        } catch (RowLockTimeoutException e) {
            throw busy();
        }
    }

    private static Map<String, Object> revokedView(KeyDetail revoked) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", revoked.id());
        out.put("hint", revoked.hint());
        out.put("status", "revoked");
        out.put("revokedAt", revoked.revokedAt().toString());
        return out;
    }

    /** 剛寫進去的資料列讀不回來就不要照常回應：不假設資料庫一定如預期。 */
    private static KeyDetail required(KeyDetail k) {
        if (k == null) throw new IllegalStateException("剛寫入的 API Key 讀不到");
        return k;
    }

    static ApiException busy() {
        return new ApiException(503, "CONCURRENT_OPERATION", "同一個客戶的另一個操作正在處理，請稍後重試").retryAfter(5);
    }

    static Map<String, Object> withoutSecret(Map<String, Object> out) {
        Map<String, Object> logged = new LinkedHashMap<>(out);
        logged.put("secret", SECRET_NOT_KEPT);
        return logged;
    }

    static boolean validGraceHours(JsonNode n) {
        return n.isIntegralNumber() && n.canConvertToInt() && n.asInt() >= 0 && n.asInt() <= 168;
    }

    private static int graceHours(JsonNode request) {
        JsonNode raw = request == null ? null : request.get("graceHours");
        if (raw == null || raw.isNull()) return 24;
        if (!validGraceHours(raw)) {
            throw new ApiException(400, "INVALID_REQUEST", "graceHours 需為 0～168 的整數");
        }
        return raw.asInt();
    }

    /** 寬限期已過的 Key 顯示為已撤銷（到期自動失效），不必等排程把資料列改掉。 */
    static Map<String, Object> view(KeyDetail k, String currentId, Instant now) {
        boolean expired = ApiKeyGrace.ended(k.status(), k.graceUntil(), now);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", k.id());
        m.put("hint", k.hint());
        m.put("status", expired ? "revoked" : k.status());
        m.put("createdAt", k.createdAt().toString());
        m.put("createdBy", k.createdBy());
        m.put("graceUntil", expired || k.graceUntil() == null ? null : k.graceUntil().toString());
        m.put("revokedAt", expired ? k.graceUntil().toString() : k.revokedAt() == null ? null : k.revokedAt().toString());
        m.put("lastUsedAt", k.lastUsedAt() == null ? null : k.lastUsedAt().toString());
        m.put("current", k.id().equals(currentId));
        return m;
    }
}
