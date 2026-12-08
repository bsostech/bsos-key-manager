package tw.bsos.hsmsigning.health;

import java.io.InputStream;
import java.nio.file.Path;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.Comparator;

/** 憑證的到期日（notAfter）：客戶端憑證的 CA 憑證、兩張伺服器憑證。PEM（前面可以有 easy-rsa 印的文字說明）或 DER 都讀得懂。 */
final class CertificateExpiryCheck extends ExpiryCheck {
    CertificateExpiryCheck(String key, String name, Path file, Clock clock) {
        super(key, name, file, clock);
    }

    @Override
    Instant earliestExpiry(InputStream in) throws CertificateException {
        Collection<? extends Certificate> certs = CertificateFactory.getInstance("X.509").generateCertificates(in);
        return certs.stream().map(c -> ((X509Certificate) c).getNotAfter().toInstant()).min(Comparator.naturalOrder())
            .orElseThrow(() -> new CertificateException("檔案裡沒有憑證"));
    }
}
