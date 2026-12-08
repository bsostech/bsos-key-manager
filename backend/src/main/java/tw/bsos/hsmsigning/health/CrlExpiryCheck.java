package tw.bsos.hsmsigning.health;

import java.io.InputStream;
import java.nio.file.Path;
import java.security.cert.CRL;
import java.security.cert.CRLException;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509CRL;
import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.Date;

/** 撤銷清單的到期日（nextUpdate）：過了這天閘道會拒絕這個 CA 發的所有憑證。沒有 nextUpdate 的算讀不出到期日。 */
final class CrlExpiryCheck extends ExpiryCheck {
    CrlExpiryCheck(String key, String name, Path file, Clock clock) {
        super(key, name, file, clock);
    }

    @Override
    Instant earliestExpiry(InputStream in) throws CertificateException, CRLException {
        Collection<? extends CRL> crls = CertificateFactory.getInstance("X.509").generateCRLs(in);
        Instant earliest = null;
        for (CRL crl : crls) {
            Date next = ((X509CRL) crl).getNextUpdate();
            if (next == null) throw new CRLException("撤銷清單沒有下次更新日（nextUpdate）");
            if (earliest == null || next.toInstant().isBefore(earliest)) earliest = next.toInstant();
        }
        if (earliest == null) throw new CRLException("檔案裡沒有撤銷清單");
        return earliest;
    }
}
