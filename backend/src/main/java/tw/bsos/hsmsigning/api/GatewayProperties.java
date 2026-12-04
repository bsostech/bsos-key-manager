package tw.bsos.hsmsigning.api;

import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties("custody.gateway")
public class GatewayProperties {
    /** 閘道轉交客戶端憑證的方式；設定值寫 fingerprint 或 certificate，其他值啟動時綁定失敗。 */
    public enum CertSource { FINGERPRINT, CERTIFICATE }

    private CertSource certSource = CertSource.FINGERPRINT;
    private String certFingerprintHeader = "client_cert_sha256_fingerprint";
    private String certHeader = "Client-Cert";
    private String clientIpHeader = "X-Forwarded-For";
    private List<String> trustedSources = List.of();
    private String sharedSecretHeader = "X-Gateway-Secret";
    private String sharedSecret = "";
    private boolean allowTrustWithoutSecret = false;

    /** 僅限本機開發：不設共用祕密、只憑來源網段信任。正式與測試環境不要開。 */
    public boolean isAllowTrustWithoutSecret() {
        return allowTrustWithoutSecret;
    }

    public void setAllowTrustWithoutSecret(boolean v) {
        this.allowTrustWithoutSecret = v;
    }

    public String getSharedSecretHeader() {
        return sharedSecretHeader;
    }

    public void setSharedSecretHeader(String v) {
        this.sharedSecretHeader = v;
    }

    /** 閘道在每個請求加上的共用祕密（來自環境變數，不進版控）；空字串＝不檢查，只憑來源網段。 */
    public String getSharedSecret() {
        return sharedSecret;
    }

    public void setSharedSecret(String v) {
        this.sharedSecret = v;
    }

    /** 閘道轉交哪一種：fingerprint＝算好的 SHA-256 指紋；certificate＝整張憑證，由後端計算（nginx 只算得出 SHA-1）。只讀選定的那個標頭。 */
    public CertSource getCertSource() {
        return certSource;
    }

    public void setCertSource(CertSource v) {
        this.certSource = v;
    }

    public String getCertHeader() {
        return certHeader;
    }

    public void setCertHeader(String v) {
        this.certHeader = v;
    }

    public String getCertFingerprintHeader() {
        return certFingerprintHeader;
    }

    public void setCertFingerprintHeader(String v) {
        this.certFingerprintHeader = v;
    }

    public String getClientIpHeader() {
        return clientIpHeader;
    }

    public void setClientIpHeader(String v) {
        this.clientIpHeader = v;
    }

    public List<String> getTrustedSources() {
        return trustedSources;
    }

    public void setTrustedSources(List<String> v) {
        this.trustedSources = v;
    }
}
