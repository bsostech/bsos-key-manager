package tw.bsos.hsmsigning.api;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.JsonNode;
import tw.bsos.hsmsigning.admin.PendingChangeService;
import tw.bsos.hsmsigning.api.ApiStore.ActivationRow;
import tw.bsos.hsmsigning.api.ClientAuthenticator.Identified;
import tw.bsos.hsmsigning.db.InstitutionLock;
import tw.bsos.hsmsigning.mail.MailService;
import tw.bsos.hsmsigning.mail.MailService.Fact;
import tw.bsos.hsmsigning.mail.SecurityEvent;
import tw.bsos.hsmsigning.security.ActivationCodes;
import tw.bsos.hsmsigning.security.Argon2idHasher;

/**
 * POST /v1/activate：以一次性啟用碼換取第一把 API Key。不需 API Key，但一定要有客戶端憑證。
 * 便宜的檢查全部在前、最貴的 argon2id 在最後：憑證指紋找出客戶、客戶是否停用、憑證效期（閘道轉整張憑證時）、來源 IP（都在
 * {@link ClientAuthenticator#identifyByCertificate}）、統一編號，都通過才比對啟用碼，而且只比對這個客戶自己的幾列。
 * 慢雜湊在資料庫交易之外做，不握著任何鎖；同時進行的比對數有上限，超過回 429。
 */
@Service
public class ActivationService {
    static final int MAX_COMPARISONS = 4;
    /** 統一編號不符、啟用碼不存在、別家的啟用碼，客戶看到的是同一句話，不洩漏是哪一種。 */
    private static final String INVALID = "啟用碼無效，或統一編號不符";

    record Result(Object body, String summary, Object logged, String institutionId, String apiKeyId) {}

    private final ClientAuthenticator authenticator;
    private final ApiStore store;
    private final Argon2idHasher hasher;
    private final InstitutionLock lock;
    private final ApiKeyService keys;
    private final MailService mail;
    private final PendingChangeService pendingChanges;
    private final Clock clock;
    private final TransactionTemplate tx;
    private final Semaphore permits;

    ActivationService(ClientAuthenticator authenticator, ApiStore store, Argon2idHasher hasher, InstitutionLock lock, ApiKeyService keys,
                      MailService mail, PendingChangeService pendingChanges, Clock clock, TransactionTemplate tx,
                      @Value("${custody.activation.max-concurrent:4}") int maxConcurrent) {
        this.authenticator = authenticator;
        this.store = store;
        this.hasher = hasher;
        this.lock = lock;
        this.keys = keys;
        this.mail = mail;
        this.pendingChanges = pendingChanges;
        this.clock = clock;
        this.tx = tx;
        this.permits = new Semaphore(maxConcurrent);
    }

    /** 測試用：取得比對名額，模擬名額被占滿。 */
    public Semaphore permits() {
        return permits;
    }

    Result activate(JsonNode request, PresentedCert cert, String clientIp, Audit audit) {
        Identified caller = authenticator.identifyByCertificate(cert, clientIp);
        try {
            String code = ActivationCodes.normalize(required(request, "activationCode", 40));
            String taxId = required(request, "taxId", 8).trim();
            if (!caller.taxId().equals(taxId)) throw invalid(caller);

            // 名額每個服務實例各算各的，保護的是這台的記憶體；多實例時總量是名額乘以台數
            ActivationRow matched = matchCode(caller, code);

            return ApiKeyService.locked(() -> tx.execute(s -> {
                lock.lock(caller.institutionId());
                ActivationRow current = store.findActivationCode(matched.id());   // 鎖內重讀：兩個請求同時用同一個碼，後者在這裡看到 activated
                if (current == null) throw invalid(caller);   // 不假設這一列一定還在
                Instant now = clock.instant();
                switch (current.status()) {
                    case "activated" -> throw error(caller, 409, "ACTIVATION_CODE_USED", "啟用碼已被使用；若非貴公司所為請立即聯繫服務窗口");
                    case "superseded" -> throw error(caller, 400, "INVALID_ACTIVATION_CODE", "啟用碼已作廢，請使用最新產生的啟用碼");
                    default -> {
                        // 重發的啟用碼要等冷卻期過了才能用；客戶提出的可以先用 POST /v1/pending-changes/{id}/approve 提早同意
                        if (current.validFrom().isAfter(now)) {
                            throw error(caller, 409, "ACTIVATION_CODE_NOT_YET_VALID", "啟用碼於 " + MailService.taipeiTime(current.validFrom())
                                + "（台北時間）起才能使用；若是貴公司提出的重發，可以先以 POST /v1/pending-changes/{id}/approve 同意變更");
                        }
                        if (current.validFrom().plus(ActivationCodes.TTL).isBefore(now)) {
                            throw error(caller, 409, "ACTIVATION_CODE_EXPIRED", "啟用碼已過期，請洽服務窗口重新產生");
                        }
                    }
                }
                ApiStore.InstitutionRow freshInstitution = store.findInstitution(caller.institutionId());   // 比對期間可能剛被凍結，也不假設這一列還在
                if (freshInstitution == null) throw invalid(caller);
                if (freshInstitution.status().equals("suspended")) throw error(caller, 403, "INSTITUTION_SUSPENDED", "機構已停用，請聯繫服務窗口");

                ApiKeyService.Issued issued = keys.issue(caller.institutionId(), "activation");
                store.markActivated(current.id(), now, clientIp, issued.id());
                // 冷卻期剛過、排程還沒輪到時，指向這組啟用碼的待生效重發在這裡結案（不然排程會把它當成失敗）
                pendingChanges.activationUsed(caller.institutionId(), current.id(), now);

                Map<String, Object> out = new LinkedHashMap<>();
                out.put("customerCode", caller.institutionCode());
                ApiStore.KeyDetail created = store.findKey(caller.institutionId(), issued.id());
                if (created == null) throw new IllegalStateException("剛寫入的 API Key 讀不到");
                out.put("apiKey", ApiKeyService.view(created, null, now));
                out.put("secret", issued.secret());
                String summary = "以啟用碼 " + current.hint() + " 換取第一把 API Key";
                audit.record(caller.institutionId(), issued.id(), summary, out, ApiKeyService.withoutSecret(out));
                mail.generate(SecurityEvent.ACTIVATED, caller.institutionId(), now, Map.of("時間", MailService.taipeiTime(now), "來源IP", clientIp, "API Key", created.hint()),
                    List.of(new Fact("來源 IP", clientIp), new Fact("API Key", created.hint())));
                return new Result(out, summary, ApiKeyService.withoutSecret(out), caller.institutionId(), issued.id());
            }));
        } catch (ApiException e) {
            if (e.institutionId() == null) e.attributedTo(caller.institutionId(), null, null);
            throw e;
        }
    }

    private ActivationRow matchCode(Identified caller, String code) {
        List<ActivationRow> candidates = store.activationCandidates(caller.institutionId(), MAX_COMPARISONS);
        if (!permits.tryAcquire()) {
            throw new ApiException(429, "RATE_LIMITED", "同時處理的啟用請求過多，請稍後以相同的啟用碼重試").retryAfter(2);
        }
        try {
            for (ActivationRow candidate : candidates) {
                if (hasher.verify(code, candidate.codeHash())) return candidate;
            }
        } finally {
            permits.release();
        }
        throw invalid(caller);
    }

    private static ApiException invalid(Identified caller) {
        return error(caller, 400, "INVALID_ACTIVATION_CODE", INVALID);
    }

    private static ApiException error(Identified caller, int status, String code, String message) {
        return new ApiException(status, code, message).attributedTo(caller.institutionId(), null, null);
    }

    private static String required(JsonNode body, String field, int max) {
        JsonNode n = body == null ? null : body.get(field);
        if (n == null || n.isNull() || (n.isString() && n.asString().isEmpty())) throw new ApiException(400, "INVALID_REQUEST", "缺少 " + field);
        if (!n.isString()) throw new ApiException(400, "INVALID_REQUEST", field + " 需為字串");
        if (n.asString().length() > max) throw new ApiException(400, "INVALID_REQUEST", field + " 長度不可超過 " + max);
        return n.asString();
    }
}
