package tw.bsos.hsmsigning.api;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.springframework.stereotype.Component;

import jakarta.servlet.http.HttpServletRequest;

/**
 * 決定閘道轉交的標頭能不能信。只有直接連線的來源在 trusted-sources 內，客戶端憑證與客戶端 IP 標頭才採用；
 * 否則當作沒有憑證，客戶端 IP 用連線本身的來源（避免有人繞過閘道直連後端冒充）。
 */
@Component
public class GatewayTrust {
    /** cert 為閘道交來的客戶端憑證（指紋已正規化），沒有或不可信為 null。 */
    public record Resolved(String clientIp, PresentedCert cert) {}

    private final GatewayProperties props;
    private final List<IpRange> trusted;

    public GatewayTrust(GatewayProperties props) {
        this.props = props;
        this.trusted = props.getTrustedSources().stream().filter(s -> !s.isBlank()).map(IpRange::parse).toList();
        // 只憑來源網段信任不夠：同一網段上的其他機器（或共用網段的雲端代理）也能送自填的標頭
        if (!trusted.isEmpty() && (props.getSharedSecret() == null || props.getSharedSecret().isEmpty()) && !props.isAllowTrustWithoutSecret()) {
            throw new IllegalStateException("custody.gateway.trusted-sources 有設定時必須同時設定 custody.gateway.shared-secret（本機開發可用 custody.gateway.allow-trust-without-secret=true）");
        }
    }

    public Resolved resolve(HttpServletRequest req) {
        String remote = req.getRemoteAddr();
        if (!fromGateway(req)) return new Resolved(remote, null);
        return new Resolved(clientIp(joined(req, props.getClientIpHeader()), remote), cert(req));
    }

    /** 只讀 cert-source 選定的標頭；出現多次一律當作沒有憑證：閘道應該覆寫而不是追加，重複代表有人想塞自己的值。 */
    private PresentedCert cert(HttpServletRequest req) {
        return switch (props.getCertSource()) {
            case FINGERPRINT -> {
                String fingerprint = CertFingerprint.normalize(single(req, props.getCertFingerprintHeader()));
                yield fingerprint == null ? null : new PresentedCert(fingerprint, null);
            }
            case CERTIFICATE -> CertFingerprint.parseCertificate(single(req, props.getCertHeader()));
        };
    }

    private static String single(HttpServletRequest req, String name) {
        List<String> values = Collections.list(req.getHeaders(name));
        return values.size() == 1 ? values.get(0) : null;
    }

    /** 同名標頭可能分成多行，全部接起來再由右往左走，避免只看到第一行。 */
    private static String joined(HttpServletRequest req, String name) {
        return String.join(",", Collections.list(req.getHeaders(name)));
    }

    /**
     * 來源網段之外，有設定共用祕密時還要帶對的祕密。光憑來源 IP，同一網段上的其他機器
     * （或共用網段的雲端代理）也能把自填的憑證標頭送進來。
     */
    private boolean fromGateway(HttpServletRequest req) {
        if (!isTrusted(req.getRemoteAddr())) return false;
        String expected = props.getSharedSecret();
        if (expected == null || expected.isEmpty()) return true;
        List<String> given = Collections.list(req.getHeaders(props.getSharedSecretHeader()));
        return given.size() == 1 && MessageDigest.isEqual(given.get(0).getBytes(StandardCharsets.UTF_8), expected.getBytes(StandardCharsets.UTF_8));
    }

    private boolean isTrusted(String ip) {
        return trusted.stream().anyMatch(r -> r.contains(ip));
    }

    /** 轉發標頭由右往左，跳過受信任的代理，第一個不受信任的位址就是客戶端；客戶端自己塞在最左邊的值不採用。 */
    private String clientIp(String forwarded, String remote) {
        if (forwarded == null || forwarded.isBlank()) return remote;
        List<String> hops = new ArrayList<>(List.of(forwarded.split(",")));
        for (int i = hops.size() - 1; i >= 0; i--) {
            String hop = hops.get(i).trim();
            if (!isTrusted(hop)) return IpRange.literal(hop) != null ? hop : remote;
        }
        return remote;
    }
}
