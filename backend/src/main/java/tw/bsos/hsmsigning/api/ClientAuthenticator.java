package tw.bsos.hsmsigning.api;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.function.UnaryOperator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import tw.bsos.hsmsigning.api.ApiStore.InstitutionRow;
import tw.bsos.hsmsigning.api.ApiStore.KeyRow;

/**
 * 客戶 API 的認證鏈，順序固定：
 * API Key → 客戶狀態 → 客戶端憑證（指紋相符；閘道轉整張憑證時再看憑證本身的效期）→ 來源 IP 白名單，全部通過才計入速率限制。
 * 後台登記的到期日只用在到期標示與到期提醒信，不決定放不放行。
 * 先便宜的檢查再貴的。API Key 對得上之後的任何失敗，都帶著客戶識別，呼叫紀錄記在那家客戶名下。
 */
@Service
public class ClientAuthenticator {
    private static final Logger LOG = LoggerFactory.getLogger(ClientAuthenticator.class);
    private static final Duration LAST_USED_INTERVAL = Duration.ofSeconds(60);

    public record Authenticated(String institutionId, String institutionCode, String apiKeyId, String keyHint, RateLimiter.Result rate) {}

    public record Identified(String institutionId, String institutionCode, String taxId) {}

    private final ApiStore store;
    private final RateLimiter rateLimiter;
    private final Clock clock;

    ClientAuthenticator(ApiStore store, RateLimiter rateLimiter, Clock clock) {
        this.store = store;
        this.rateLimiter = rateLimiter;
        this.clock = clock;
    }

    /**
     * 通過回傳客戶與金鑰；任一關不過丟 {@link ApiException}。cert 是閘道交來的客戶端憑證，沒有為 null。
     * countsRate 為 false 時不計入速率限制（只有緊急的自助凍結）：金鑰外洩被狂打時，客戶仍要能凍結。
     */
    public Authenticated authenticate(String apiKeySecret, PresentedCert cert, String clientIp, boolean countsRate) {
        if (apiKeySecret == null || apiKeySecret.isBlank()) throw new ApiException(401, "UNAUTHORIZED", "缺少 X-API-Key 標頭");
        KeyRow key = store.findKeyByHash(KeyHash.of(apiKeySecret.trim()));
        InstitutionRow ins = key == null ? null : store.findInstitution(key.institutionId());
        if (key == null || ins == null) throw new ApiException(401, "UNAUTHORIZED", "API Key 無效");

        Instant now = clock.instant();
        if (key.status().equals("revoked")) throw fail(key, 401, "KEY_REVOKED", "API Key 已撤銷");
        if (ApiKeyGrace.ended(key.status(), key.graceUntil(), now)) throw fail(key, 401, "KEY_EXPIRED", "API Key 寬限期已過");
        checkInstitution(ins, cert, clientIp, now, e -> e.attributedTo(key.institutionId(), key.id(), key.hint()));

        RateLimiter.Result rate = countsRate ? rateLimiter.hit(ins.id()) : null;
        if (rate != null && rate.exceeded()) {
            throw fail(key, 429, "RATE_LIMITED", "超過速率限制（每分鐘 " + rate.limit() + " 次），請 " + rate.resetSeconds() + " 秒後再試").rateLimited(rate);
        }
        touchLastUsed(key, now);
        return new Authenticated(ins.id(), ins.code(), key.id(), key.hint(), rate);
    }

    /** 啟用用：不需要 API Key，以客戶端憑證指紋找出客戶，再跑與一般呼叫同一段檢查（客戶狀態、憑證、白名單），也不計速率。 */
    public Identified identifyByCertificate(PresentedCert cert, String clientIp) {
        if (cert == null) throw new ApiException(403, "CLIENT_CERT_REQUIRED", "未提供客戶端憑證（mTLS），連線被拒");
        InstitutionRow ins = store.findInstitutionByFingerprint(cert.fingerprint());
        if (ins == null) throw new ApiException(403, "CLIENT_CERT_MISMATCH", "客戶端憑證與本服務登記的不符");
        checkInstitution(ins, cert, clientIp, clock.instant(), e -> e.attributedTo(ins.id(), null, null));
        return new Identified(ins.id(), ins.code(), ins.taxId());
    }

    /**
     * 客戶狀態 → 客戶端憑證（指紋相符、在憑證本身的效期內）→ 來源 IP 白名單；順序只在這裡定義一次。attribute 決定失敗時記在誰名下。
     * 閘道只轉指紋時看不到效期，這裡不檢查，由閘道全權負責（deploy/README.md 閘道介接規格）。
     * 還沒生效的憑證與閘道一樣回 CLIENT_CERT_MISMATCH，不另開錯誤碼。
     */
    private void checkInstitution(InstitutionRow ins, PresentedCert cert, String clientIp, Instant now, UnaryOperator<ApiException> attribute) {
        if (ins.status().equals("suspended")) throw attribute.apply(new ApiException(403, "INSTITUTION_SUSPENDED", "機構已停用，請聯繫服務窗口"));
        if (cert == null) throw attribute.apply(new ApiException(403, "CLIENT_CERT_REQUIRED", "未提供客戶端憑證（mTLS），連線被拒"));
        if (!cert.fingerprint().equals(ins.certFingerprint())) throw attribute.apply(new ApiException(403, "CLIENT_CERT_MISMATCH", "客戶端憑證與本服務登記的不符"));
        if (cert.expiredAt(now)) throw attribute.apply(new ApiException(403, "CLIENT_CERT_EXPIRED", "客戶端憑證已過期，請洽服務窗口換發"));
        if (cert.notYetValidAt(now)) throw attribute.apply(new ApiException(403, "CLIENT_CERT_MISMATCH", "客戶端憑證與本服務登記的不符"));
        if (!ipAllowed(clientIp, store.allowlist(ins.id()))) {
            throw attribute.apply(new ApiException(403, "FORBIDDEN_IP", "來源 IP " + clientIp + " 不在本服務登記的白名單內"));
        }
    }

    private static ApiException fail(KeyRow key, int status, String code, String message) {
        return new ApiException(status, code, message).attributedTo(key.institutionId(), key.id(), key.hint());
    }

    static boolean ipAllowed(String ip, List<String> allowlist) {
        return allowlist.isEmpty() || allowlist.stream().anyMatch(c -> IpRange.parse(c).contains(ip));
    }

    /** 最多每 60 秒更新一次，盡力寫入（不影響認證結果），失敗只記日誌。 */
    private void touchLastUsed(KeyRow key, Instant now) {
        try {
            store.touchLastUsed(key.id(), now, now.minus(LAST_USED_INTERVAL));
        } catch (RuntimeException e) {
            LOG.warn("更新 last_used_at 失敗 key={}", key.id(), e);
        }
    }
}
