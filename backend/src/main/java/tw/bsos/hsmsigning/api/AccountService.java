package tw.bsos.hsmsigning.api;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.JsonNode;
import tw.bsos.hsmsigning.api.ApiStore.AddressView;
import tw.bsos.hsmsigning.api.ApiStore.InstitutionRow;
import tw.bsos.hsmsigning.api.ClientAuthenticator.Authenticated;
import tw.bsos.hsmsigning.db.InstitutionLock;
import tw.bsos.hsmsigning.mail.MailService;
import tw.bsos.hsmsigning.mail.MailService.Fact;
import tw.bsos.hsmsigning.mail.SecurityEvent;
import tw.bsos.hsmsigning.signlock.SignLockStore;

/**
 * GET /v1/addresses 與 POST /v1/suspend。每個地址附唯讀的簽核鎖狀態（signLock），設定只在後台改。
 * 凍結先鎖客戶列、在鎖內重讀再判斷，呼叫紀錄與狀態變更同一個交易；凍結後認證鏈的第一關就擋下所有呼叫（包括簽名）。
 * 凍結的當下已經通過認證、正在簽的那一筆照常簽完。恢復只有管理員能做，不在客戶 API。
 */
@Service
public class AccountService {
    static final String REASON_PREFIX = "客戶自助凍結";

    private final ApiStore store;
    private final SignLockStore signLocks;
    private final InstitutionLock lock;
    private final MailService mail;
    private final Clock clock;
    private final TransactionTemplate tx;

    AccountService(ApiStore store, SignLockStore signLocks, InstitutionLock lock, MailService mail, Clock clock, TransactionTemplate tx) {
        this.store = store;
        this.signLocks = signLocks;
        this.lock = lock;
        this.mail = mail;
        this.clock = clock;
        this.tx = tx;
    }

    Reply addresses(String institutionId) {
        List<AddressView> rows = store.addressesOf(institutionId);
        List<Map<String, Object>> data = rows.stream().map(a -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", a.id());
            m.put("address", a.address());
            m.put("publicKey", a.publicKey());
            m.put("status", a.retiredAt() == null ? "active" : "retired");
            m.put("createdAt", a.createdAt().toString());
            m.put("retiredAt", a.retiredAt() == null ? null : a.retiredAt().toString());
            m.put("signLock", signLock(a.address()));
            return m;
        }).toList();
        return new Reply(Map.of("data", data), "列出簽名地址（" + data.size() + " 個）", null);
    }

    /**
     * 唯讀的簽核鎖狀態：要求時 {required: true, lockAddresses}（依登記時間排序，每一個都要簽），不要求時只有 {required: false}。
     * 已停用的舊地址照樣回它保留下來的設定。
     */
    private Map<String, Object> signLock(String address) {
        SignLockStore.Policy policy = signLocks.policy(address);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("required", policy.required());
        if (policy.required()) {
            m.put("lockAddresses", signLocks.activeKeys(address).stream().map(SignLockStore.Key::lockAddress).toList());
        }
        return m;
    }

    Reply suspend(Authenticated auth, JsonNode request, Audit audit) {
        String reason = reason(request);
        String stored = reason == null ? REASON_PREFIX : REASON_PREFIX + "：" + reason;
        String summary = "自助凍結" + (reason == null ? "" : "（有填原因）");   // 原因是自由文字，不進呼叫紀錄；內容在客戶資料與通知信
        Map<String, Object> out = ApiKeyService.locked(() -> tx.execute(s -> {
            lock.lock(auth.institutionId());
            InstitutionRow ins = store.findInstitution(auth.institutionId());
            Instant now = clock.instant();
            // 鎖內重讀：另一個凍結剛做完，這一個就是已停用
            if (ins == null) throw new IllegalStateException("通過認證的客戶讀不到");
            if (!ins.status().equals("active") || !store.suspendByInstitution(auth.institutionId(), now, stored)) {
                throw new ApiException(403, "INSTITUTION_SUSPENDED", "機構已停用，請聯繫服務窗口");
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("customerCode", ins.code());
            result.put("status", "suspended");
            result.put("suspendedAt", now.toString());
            result.put("message", "已凍結，所有 API 呼叫將被拒絕；請聯繫服務窗口核身後恢復");
            audit.record(auth.institutionId(), auth.apiKeyId(), summary, result, null);
            mail.generate(SecurityEvent.SUSPENDED, auth.institutionId(), now, Map.of("狀態", "停用", "時間", MailService.taipeiTime(now), "原因", stored),
                List.of(new Fact("停用方式", "客戶以 API 自助凍結"), new Fact("原因", stored)));
            return result;
        }));
        return new Reply(out, summary, null);
    }

    private static String reason(JsonNode request) {
        JsonNode n = request == null ? null : request.get("reason");
        if (n == null || n.isNull()) return null;
        if (!n.isString()) throw new ApiException(400, "INVALID_REQUEST", "reason 需為字串");
        String v = n.asString().strip();
        if (v.length() > 200) throw new ApiException(400, "INVALID_REQUEST", "reason 長度不可超過 200");
        NulChar.reject(v, "reason");
        return v.isEmpty() ? null : v;
    }
}
