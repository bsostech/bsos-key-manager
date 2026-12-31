package tw.bsos.hsmsigning.api;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.JsonNode;
import tw.bsos.hsmsigning.api.ClientAuthenticator.Authenticated;
import tw.bsos.hsmsigning.api.SigningStore.AddressRow;
import tw.bsos.hsmsigning.api.SigningStore.Filters;
import tw.bsos.hsmsigning.api.SigningStore.IdempotencyRow;
import tw.bsos.hsmsigning.api.SigningStore.Page;
import tw.bsos.hsmsigning.api.SigningStore.SignRow;
import tw.bsos.hsmsigning.db.Housekeeping;
import tw.bsos.hsmsigning.db.InstitutionLock;
import tw.bsos.hsmsigning.db.TaipeiDays;
import tw.bsos.hsmsigning.hsm.HsmService;
import tw.bsos.hsmsigning.hsm.HsmUnavailableException;
import tw.bsos.hsmsigning.hsm.Secp256k1;
import tw.bsos.hsmsigning.hsm.Signature;
import tw.bsos.hsmsigning.signlock.SignLockStore;
import tw.bsos.hsmsigning.signlock.SignLockStore.Lock;

/**
 * POST /v1/sign 與簽名紀錄的查詢。伺服器只簽客戶送來的 32 bytes 摘要，不加任何前綴。
 *
 * 簽名在<b>一個資料庫交易</b>裡做：先搶冪等代號、請 HSM 簽、寫簽名紀錄與呼叫紀錄，一起提交。
 * HSM 失敗時交易回滾，代號被釋放，所以 HSM 恢復後同一個代號重送能簽成功；失敗那次另開小交易記一筆 rejected。
 * 簽好了卻提交失敗時，簽章只存在記憶體、沒有交給客戶，客戶以同一個代號重送會再簽一次，不補寫。
 *
 * 簽核鎖：approvals 的格式一律檢查；地址要求簽核鎖時，在冪等檢查之後、送 HSM 之前還原簽名者，
 * 登記的（未移除的）簽核鎖位址每一個都要簽，少一個就拒簽（403，不留簽名紀錄）；沒登記的位址多簽了不算數、也不會因此被拒。
 * 要求簽核鎖卻沒有登記任何位址時一律拒簽（不會因為「沒有人要簽」就放行）。放行的位址與簽名紀錄同一個交易寫入。
 * 地址的設定在請求開始時讀一次，整個請求用同一份。
 */
@Service
public class SigningService {
    private static final Logger LOG = LoggerFactory.getLogger(SigningService.class);
    private static final Duration IDEMPOTENCY_TTL = Housekeeping.IDEMPOTENCY_TTL;
    static final Pattern ADDRESS = Pattern.compile("^0x[0-9a-fA-F]{40}$");
    static final Pattern DIGEST = Pattern.compile("^0x[0-9a-fA-F]{64}$");
    private static final int HSM_RETRY_SECONDS = 5;

    /** HSM 這一步失敗：讓交易回滾，外層再另開小交易記一筆 rejected。 */
    private static final class HsmFailure extends RuntimeException {
        final int status;
        final String code;
        final int latencyMs;

        HsmFailure(int status, String code, String message, int latencyMs) {
            super(message, null, false, false);
            this.status = status;
            this.code = code;
            this.latencyMs = latencyMs;
        }
    }

    private final SigningStore store;
    private final SignLockStore signLocks;
    private final HsmService hsm;
    private final Clock clock;
    private final TransactionTemplate tx;
    private final Semaphore permits;
    private final int waitMs;

    SigningService(SigningStore store, SignLockStore signLocks, ObjectProvider<HsmService> hsmService, Clock clock, TransactionTemplate tx,
                   @Value("${custody.signing.max-concurrent:6}") int maxConcurrent,
                   @Value("${custody.signing.idempotency-wait-ms:8000}") int waitMs) {
        this.store = store;
        this.signLocks = signLocks;
        this.hsm = hsmService.getIfAvailable();
        this.clock = clock;
        this.tx = tx;
        this.permits = new Semaphore(maxConcurrent);
        this.waitMs = waitMs;
    }

    /** 測試用：取得簽名名額，模擬名額被占滿。 */
    public Semaphore permits() {
        return permits;
    }

    Reply sign(Authenticated auth, JsonNode request, String idempotencyKey, String requestId, Audit audit) {
        String addressText = text(request, "address", 42, true);
        String hashText = text(request, "hash", 66, true);
        String reference = text(request, "reference", 64, false);
        if (idempotencyKey != null && idempotencyKey.length() > 128) throw new ApiException(400, "INVALID_REQUEST", "Idempotency-Key 長度不可超過 128");
        NulChar.reject(idempotencyKey, "Idempotency-Key");
        String key = idempotencyKey == null || idempotencyKey.isBlank() ? null : idempotencyKey;
        if (!ADDRESS.matcher(addressText).matches()) throw new ApiException(400, "INVALID_REQUEST", "address 需為 0x 開頭、40 位十六進位的地址");
        String address = addressText.toLowerCase();

        // 檢查順序：地址（404／410）→ 摘要與 approvals 格式（400）→ 冪等代號 → 簽核鎖（400／403）→ HSM
        AddressRow a = store.findAddress(auth.institutionId(), address);
        if (a == null) throw new ApiException(404, "ADDRESS_NOT_FOUND", "地址不屬於本機構或不存在");
        if (a.retired()) throw new ApiException(410, "ADDRESS_RETIRED", "地址已變更，請改用目前的簽名地址（GET /v1/addresses）");
        if (!DIGEST.matcher(hashText).matches()) throw new ApiException(400, "INVALID_REQUEST", "hash 需為 32 bytes 的 0x 十六進位字串");
        String digest = hashText.toLowerCase();
        List<String> approvals = Approvals.parse(request == null ? null : request.get("approvals"));
        Lock lock = signLocks.lock(address);
        Gate gate = new Gate(lock, approvals);

        // 名額每個服務實例各算各的，保護的是資料庫連線（HSM 呼叫在交易內）；多實例時總量是名額乘以台數
        if (!tryAcquire()) throw new ApiException(429, "RATE_LIMITED", "同時處理的簽名請求過多，請稍後重試").retryAfter(1);
        try {
            return locked(() -> tx.execute(s -> signInTransaction(auth, a, address, digest, reference, key, gate, requestId, audit)));
        } catch (HsmFailure f) {
            recordRejected(auth, address, digest, reference, key, gate.approvedBy, requestId, f);
            ApiException e = new ApiException(f.status, f.code, f.getMessage());
            throw f.status == 503 ? e.retryAfter(HSM_RETRY_SECONDS) : e;
        } finally {
            permits.release();
        }
    }

    /**
     * 這個請求的簽核鎖：地址的設定（請求開始時讀的那一份）、格式已檢查的 approvals 與冪等用的指紋；
     * 通過檢查後記下放行的位址（HSM 失敗時寫 rejected 紀錄也要用）。
     */
    private static final class Gate {
        final Lock lock;
        final List<String> approvals;
        final String fingerprint;
        List<String> approvedBy = List.of();

        Gate(Lock lock, List<String> approvals) {
            this.lock = lock;
            this.approvals = approvals;
            this.fingerprint = Approvals.fingerprint(approvals);
        }

        /**
         * 地址要求簽核鎖時還原簽名者，登記的簽核鎖要每一個都簽到，少一個丟 403；沒登記的簽名者不算數，也不因此拒簽。
         * 要求卻沒有登記任何位址（後台不允許，只有資料被直接改過才會發生）也丟 403，不簽。
         * 不要求時什麼都不做（不還原、不計數、不記錄）。
         */
        void check(String address, String digest) {
            if (!lock.policy().required()) return;
            Set<String> registered = new TreeSet<>(lock.lockAddresses());
            if (registered.isEmpty()) {
                throw new ApiException(403, "LOCK_APPROVAL_INSUFFICIENT", "這個簽名地址要求簽核鎖，但沒有登記簽核鎖位址");
            }
            List<String> valid = Approvals.approvedBy(Approvals.recover(approvals, address, digest), registered);
            int need = registered.size();
            if (valid.size() < need) {
                throw new ApiException(403, "LOCK_APPROVAL_INSUFFICIENT", "這個簽名地址要求簽核鎖：登記的 " + need + " 個簽核鎖都要簽名，有效 " + valid.size() + " 個");
            }
            approvedBy = valid;
        }
    }

    private Reply signInTransaction(Authenticated auth, AddressRow a, String address, String digest, String reference, String key,
                                    Gate gate, String requestId, Audit audit) {
        String institutionId = auth.institutionId();
        String signRequestId = Ids.newId("sr");
        if (key != null) {
            IdempotencyRow existing = reserve(institutionId, key, signRequestId, gate.fingerprint);
            if (existing != null) return replay(auth, existing, address, digest, gate.fingerprint, audit);
        }
        gate.check(address, digest);   // 失敗丟 400／403，交易回滾，冪等代號跟著釋放

        // 同一列的地址要由這把公鑰推得；資料還原或人工修補弄錯時，簽出來的會是別的地址
        String derived;
        try {
            derived = Secp256k1.address(Secp256k1.fromHex(a.publicKey()));
        } catch (RuntimeException e) {
            derived = null;   // 公鑰欄位格式壞掉也當成不一致，一樣留下拒絕紀錄
        }
        if (!a.address().equals(derived)) {
            LOG.error("簽名地址與登記的公鑰不一致，不簽名 institutionId={} address={} derived={} requestId={}", institutionId, a.address(), derived, requestId);
            throw new HsmFailure(500, "INTERNAL_ERROR", "系統內部錯誤", 0);
        }

        long started = System.nanoTime();
        Signature signature;
        try {
            if (hsm == null) throw new HsmUnavailableException("沒有設定 HSM");
            signature = hsm.sign(a.hsmKeyLabel(), Secp256k1.fromHex(digest), a.publicKey());
        } catch (HsmUnavailableException e) {
            throw new HsmFailure(503, "HSM_UNAVAILABLE", "HSM 暫時無法服務，請稍後重試", elapsedMs(started));
        } catch (RuntimeException e) {
            LOG.error("HSM 簽名發生未預期的錯誤 requestId={}", requestId, e);
            throw new HsmFailure(500, "INTERNAL_ERROR", "系統內部錯誤", elapsedMs(started));
        }

        store.insertSigned(signRequestId, requestId, institutionId, auth.apiKeyId(), address, digest, reference, key, signature.hex(), elapsedMs(started));
        signLocks.insertApprovals(signRequestId, gate.approvedBy);
        SignRow row = store.findSignRequest(institutionId, signRequestId);
        if (row == null) throw new IllegalStateException("剛寫入的簽名紀錄讀不到");
        Map<String, Object> out = result(row, gate.approvedBy, false);
        String summary = "簽名 " + shortDigest(digest) + (gate.approvedBy.isEmpty() ? "" : "（簽核鎖 " + gate.approvedBy.size() + " 個）");
        audit.record(institutionId, auth.apiKeyId(), summary, out, null);
        return new Reply(out, summary, null);
    }

    /**
     * 同一個代號、同樣內容（地址、摘要、approvals）：回原本的結果，HSM 不再簽、簽核鎖不再檢查；內容不同：409。
     * approvals 以指紋比對，順序不同算相同。
     */
    private Reply replay(Authenticated auth, IdempotencyRow existing, String address, String digest, String approvalsHash, Audit audit) {
        SignRow original = store.findSignRequest(auth.institutionId(), existing.signRequestId());
        if (original == null) throw new IllegalStateException("冪等代號指向的簽名紀錄不存在");
        if (!original.address().equals(address) || !original.digest().equals(digest) || !Objects.equals(existing.approvalsHash(), approvalsHash)) {
            throw new ApiException(409, "IDEMPOTENCY_CONFLICT", "相同 Idempotency-Key 但請求內容不同");
        }
        Map<String, Object> out = result(original, approvedBy(original.id()), true);
        String summary = "冪等重送 " + original.id();
        audit.record(auth.institutionId(), auth.apiKeyId(), summary, out, null);
        return new Reply(out, summary, null);
    }

    /**
     * 搶代號；搶到回 null，否則回現有那一列。代號過期（7 天）視為不存在：只刪過期的那一列再搶一次，
     * 兩個請求同時遇到過期的列也只會有一個搶到。
     */
    private IdempotencyRow reserve(String institutionId, String key, String signRequestId, String approvalsHash) {
        Instant cutoff = clock.instant().minus(IDEMPOTENCY_TTL);
        for (int attempt = 0; attempt < 3; attempt++) {
            if (store.reserve(institutionId, key, signRequestId, approvalsHash, waitMs)) return null;
            IdempotencyRow row = store.findIdempotency(institutionId, key);
            if (row == null) continue;
            if (row.createdAt().isBefore(cutoff)) {
                store.deleteExpired(institutionId, key, cutoff);
                continue;
            }
            return row;
        }
        IdempotencyRow row = store.findIdempotency(institutionId, key);
        if (row == null) throw ApiKeyService.busy();
        return row;
    }

    /**
     * HSM 失敗那次的簽名紀錄：主交易已回滾，另開小交易寫一筆 rejected，不寫冪等代號。呼叫紀錄由控制器照失敗的呼叫寫。
     * 走到 HSM 表示已通過簽核鎖，放行的位址一併記下（對帳看得到這次嘗試是誰批准的）。
     */
    private void recordRejected(Authenticated auth, String address, String digest, String reference, String key, List<String> approvedBy,
                                String requestId, HsmFailure f) {
        tx.executeWithoutResult(s -> {
            String id = Ids.newId("sr");
            store.insertRejected(id, requestId, auth.institutionId(), auth.apiKeyId(), address, digest, reference, key, f.code, f.getMessage(), f.latencyMs);
            signLocks.insertApprovals(id, approvedBy);
        });
    }

    Reply list(Authenticated auth, Map<String, String> query) {
        Instant from = instant(query.get("from"), false), to = instant(query.get("to"), true);
        String status = blankToNull(query.get("status"));
        if (status != null && !status.equals("signed") && !status.equals("rejected")) throw new ApiException(400, "INVALID_REQUEST", "status 需為 signed 或 rejected");
        String address = blankToNull(query.get("address")), reference = blankToNull(query.get("reference"));
        NulChar.reject(address, "address");
        NulChar.reject(reference, "reference");
        int page = clamp(query.get("page"), 1, 100_000), size = clamp(query.get("pageSize"), 20, 100);
        Page result = store.list(auth.institutionId(), new Filters(from, to, address == null ? null : address.toLowerCase(), status,
            reference), page, size);

        Map<String, List<String>> approvals = signLocks.approvalsOf(result.rows().stream().map(SignRow::id).toList());
        List<Map<String, Object>> data = new ArrayList<>();
        for (SignRow r : result.rows()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.id());
            m.put("address", r.address());
            m.put("hash", r.digest());
            m.put("status", r.status());
            m.put("reference", r.reference());
            m.put("errorCode", r.errorCode());
            m.put("approvedBy", approvals.getOrDefault(r.id(), List.of()));
            m.put("createdAt", r.createdAt().toString());
            data.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("data", data);
        out.put("page", Map.of("page", page, "pageSize", size, "total", result.total()));
        return new Reply(out, "查詢簽名紀錄 第 " + page + " 頁（共 " + result.total() + " 筆）", null);
    }

    Reply get(Authenticated auth, String id) {
        SignRow row = store.findSignRequest(auth.institutionId(), id);
        if (row == null) throw new ApiException(404, "SIGN_REQUEST_NOT_FOUND", "簽名紀錄不存在");
        return new Reply(result(row, approvedBy(row.id()), false), "查詢簽名紀錄 " + row.id(), null);
    }

    private List<String> approvedBy(String signRequestId) {
        return signLocks.approvalsOf(List.of(signRequestId)).getOrDefault(signRequestId, List.of());
    }

    /** 簽章存成 65 bytes 的 hex（r‖s‖v），回應時拆回 r、s、v、yParity。 */
    private static Map<String, Object> result(SignRow r, List<String> approvedBy, boolean replayed) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.id());
        m.put("status", r.status());
        m.put("address", r.address());
        m.put("hash", r.digest());
        m.put("reference", r.reference());
        m.put("idempotencyKey", r.idempotencyKey());
        if (r.signatureHex() != null) {
            String hex = r.signatureHex();
            int v = Integer.parseInt(hex.substring(130, 132), 16);
            Map<String, Object> sig = new LinkedHashMap<>();
            sig.put("r", "0x" + hex.substring(2, 66));
            sig.put("s", "0x" + hex.substring(66, 130));
            sig.put("v", v);
            sig.put("yParity", v - 27);
            sig.put("hex", hex);
            m.put("signature", sig);
        }
        m.put("approvedBy", approvedBy);
        m.put("errorCode", r.errorCode());
        m.put("errorMessage", r.errorMessage());
        if (replayed) m.put("replayed", true);
        m.put("createdAt", r.createdAt().toString());
        m.put("latencyMs", r.latencyMs());
        return m;
    }

    private boolean tryAcquire() {
        try {
            return permits.tryAcquire(1, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** 等不到冪等代號的鎖（對方還在簽）時回 503 CONCURRENT_OPERATION，請客戶以同一個代號稍後重送。 */
    private static <T> T locked(java.util.function.Supplier<T> action) {
        try {
            return action.get();
        } catch (DataAccessException e) {
            if (InstitutionLock.isLockTimeout(e)) throw ApiKeyService.busy();
            throw e;
        }
    }

    /** 台北整日（YYYY-MM-DD）或 ISO 8601；規則與後台紀錄查詢共用（{@link TaipeiDays}）。 */
    private static Instant instant(String v, boolean end) {
        try {
            return TaipeiDays.parse(v, end);
        } catch (IllegalArgumentException e) {
            throw new ApiException(400, "INVALID_REQUEST", (end ? "to" : "from") + " 需為 YYYY-MM-DD 或 ISO 8601");
        }
    }

    private static int clamp(String v, int fallback, int max) {
        try {
            int n = Integer.parseInt(v.trim());
            return Math.min(Math.max(n, 1), max);
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    private static String text(JsonNode body, String field, int max, boolean required) {
        JsonNode n = body == null ? null : body.get(field);
        if (n == null || n.isNull() || (n.isString() && n.asString().isEmpty())) {
            if (required) throw new ApiException(400, "INVALID_REQUEST", "缺少 " + field);
            return null;
        }
        if (!n.isString()) throw new ApiException(400, "INVALID_REQUEST", field + " 需為字串");
        if (n.asString().length() > max) throw new ApiException(400, "INVALID_REQUEST", field + " 長度不可超過 " + max);
        NulChar.reject(n.asString(), field);
        return n.asString();
    }

    private static String shortDigest(String digest) {
        return digest.substring(0, 10) + "…" + digest.substring(digest.length() - 4);
    }

    private static int elapsedMs(long startedNanos) {
        return (int) ((System.nanoTime() - startedNanos) / 1_000_000);
    }
}
