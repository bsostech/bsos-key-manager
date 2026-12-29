package tw.bsos.hsmsigning.api;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.JsonNode;
import tw.bsos.hsmsigning.admin.PendingChangeService;
import tw.bsos.hsmsigning.api.ClientAuthenticator.Identified;
import tw.bsos.hsmsigning.change.PendingChangeStore;
import tw.bsos.hsmsigning.change.PendingChangeStore.Change;
import tw.bsos.hsmsigning.db.InstitutionLock;
import tw.bsos.hsmsigning.signlock.SignLockStore;
import tw.bsos.hsmsigning.signlock.SignLockStore.Lock;

/**
 * 客戶提早同意待生效的變更（GET /v1/pending-changes、POST /v1/pending-changes/{id}/approve）。不需要 API Key：
 * 重發啟用碼時 API Key 已經撤銷，客戶手上沒有。要拿出的是平常簽名時要拿的東西：
 * <ul>
 *   <li>目前登記的客戶端憑證（跟啟用一樣以憑證找出客戶，客戶狀態、憑證效期、來源 IP 一樣要過，見 {@link ClientAuthenticator#identifyByCertificate}）；</li>
 *   <li>目前的簽名地址要求簽核鎖時，登記的每一個簽核鎖對這筆變更的簽名（EIP-191，簽登記變更時存下的文字，見 PendingChangeService.approvalMessage）。</li>
 * </ul>
 * 拿不出來（舊憑證過期、簽核鎖私鑰遺失）就只能等冷卻期結束。沒有拒絕的端點：不是客戶提出的變更，由服務窗口在後台取消。
 */
@Service
public class ChangeApprovalService {
    /** logged 是寫進呼叫紀錄的版本（簽核鎖位址的備註已遮掉）。 */
    record Result(Object body, String summary, Object logged, String institutionId) {}

    private final ClientAuthenticator authenticator;
    private final PendingChangeStore changes;
    private final PendingChangeService pendingChanges;
    private final SignLockStore signLocks;
    private final InstitutionLock lock;
    private final Clock clock;
    private final TransactionTemplate tx;

    ChangeApprovalService(ClientAuthenticator authenticator, PendingChangeStore changes, PendingChangeService pendingChanges, SignLockStore signLocks,
                          InstitutionLock lock, Clock clock, TransactionTemplate tx) {
        this.authenticator = authenticator;
        this.changes = changes;
        this.pendingChanges = pendingChanges;
        this.signLocks = signLocks;
        this.lock = lock;
        this.clock = clock;
        this.tx = tx;
    }

    /** 這家客戶還在等生效的變更，附提早同意時簽核鎖要簽的文字與要簽的位址。 */
    Result list(PresentedCert cert, String clientIp) {
        Identified caller = authenticator.identifyByCertificate(cert, clientIp);
        String address = changes.activeAddress(caller.institutionId());
        Lock signLock = address == null ? null : signLocks.lock(address);
        List<Change> pending = changes.pending(caller.institutionId());
        List<Map<String, Object>> data = pending.stream().map(c -> view(c, signLock)).toList();
        List<Map<String, Object>> logged = pending.stream().map(c -> logged(view(c, signLock), c)).toList();
        return new Result(Map.of("data", data), "查詢待生效的變更（" + data.size() + " 筆）", Map.of("data", logged), caller.institutionId());
    }

    Result approve(String changeId, JsonNode request, PresentedCert cert, String clientIp, Audit audit) {
        Identified caller = authenticator.identifyByCertificate(cert, clientIp);
        try {
            List<String> approvals = Approvals.parse(request == null ? null : request.get("approvals"));
            return ApiKeyService.locked(() -> tx.execute(s -> {
                lock.lock(caller.institutionId());
                Change c = changes.find(changeId);
                if (c == null || !c.institutionId().equals(caller.institutionId())) throw new ApiException(404, "CHANGE_NOT_FOUND", "找不到這筆待生效的變更");
                if (!c.pending()) throw new ApiException(409, "CHANGE_NOT_PENDING", "這筆變更已經" + closed(c.status()) + "，不需要同意");
                // 簽核鎖看目前的簽名地址：要求時，登記的每一個都要對這筆變更簽名（要移除的那一個也算）
                String address = changes.activeAddress(caller.institutionId());
                Lock signLock = address == null ? null : signLocks.lock(address);
                if (signLock != null && signLock.policy().required()) {
                    byte[] message = c.approvalMessage().getBytes(StandardCharsets.UTF_8);
                    Set<String> signers = new HashSet<>(Approvals.recoverPersonal(approvals, message));
                    List<String> missing = signLock.lockAddresses().stream().filter(a -> !signers.contains(a)).toList();
                    if (!missing.isEmpty() || signLock.keys().isEmpty()) {
                        throw new ApiException(403, "LOCK_APPROVAL_INSUFFICIENT", "簽名地址要求簽核鎖：登記的 " + signLock.keys().size() + " 個簽核鎖每一個都要對這筆變更簽名，缺 "
                            + missing.size() + " 個");
                    }
                }
                Instant now = clock.instant();
                String status = pendingChanges.applyLocked(c, now, "institution");
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("id", c.id());
                out.put("kind", c.kind());
                out.put("summary", c.summary());
                out.put("status", status);
                out.put("closedAt", now.toString());
                String summary = "提早同意待生效的變更 " + c.id() + (status.equals("applied") ? "，已生效" : "，條件已不成立、沒有生效");
                audit.record(caller.institutionId(), null, summary, out, logged(out, c));
                return new Result(out, summary, logged(out, c), caller.institutionId());
            }));
        } catch (ApiException e) {
            if (e.institutionId() == null) e.attributedTo(caller.institutionId(), null, null);
            throw e;
        }
    }

    private static Map<String, Object> logged(Map<String, Object> out, Change c) {
        Map<String, Object> m = new LinkedHashMap<>(out);
        m.put("summary", CallLogMask.changeSummary(c.kind(), c.summary()));
        return m;
    }

    private static Map<String, Object> view(Change c, Lock signLock) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", c.id());
        m.put("kind", c.kind());
        m.put("summary", c.summary());
        m.put("requestedAt", c.requestedAt().toString());
        m.put("effectiveAt", c.effectiveAt().toString());
        boolean required = signLock != null && signLock.policy().required();
        Map<String, Object> approval = new LinkedHashMap<>();
        approval.put("message", c.approvalMessage());
        approval.put("signLockRequired", required);
        approval.put("lockAddresses", required ? signLock.lockAddresses() : List.of());
        m.put("approval", approval);
        return m;
    }

    private static String closed(String status) {
        return switch (status) {
            case "applied" -> "生效";
            case "cancelled" -> "取消";
            default -> "結案";
        };
    }
}
