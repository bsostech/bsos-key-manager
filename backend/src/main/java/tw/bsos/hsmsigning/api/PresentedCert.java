package tw.bsos.hsmsigning.api;

import java.time.Instant;

/** 閘道交來的客戶端憑證。validity 為 null 表示閘道只轉指紋，後端看不到效期。 */
public record PresentedCert(String fingerprint, Validity validity) {
    /** 憑證本身的效期，兩端都算有效（RFC 5280）。 */
    public record Validity(Instant notBefore, Instant notAfter) {}

    /** 過了憑證的效期。看不到效期（閘道只轉指紋）時一律不算，由閘道負責。 */
    public boolean expiredAt(Instant now) {
        return validity != null && now.isAfter(validity.notAfter());
    }

    /** 還沒到憑證的生效時間。看不到效期時一律不算。 */
    public boolean notYetValidAt(Instant now) {
        return validity != null && now.isBefore(validity.notBefore());
    }
}
