package tw.bsos.hsmsigning.mail;

import java.io.IOException;
import java.io.InputStream;
import java.io.UnsupportedEncodingException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;

/**
 * 內建寄送通知信的設定（{@code CUSTODY_MAIL_SMTP_*}），預設關閉。開啟時啟動就檢查，設定不對服務不啟動：
 * 主機與寄件人必填；有帳號就要有密碼（祕密檔），有密碼就要有帳號；不加密（none）時不能設帳號密碼、不驗證憑證或 CA 檔；
 * 不驗證憑證與 CA 檔不能同時設。不加密與不驗證憑證印警告。關閉時其他設定一律不看。
 * 所有服務實例的設定必須一致（文件要求，程式無法檢查）。
 */
@Component
public class SmtpSettings {
    private static final Logger LOG = LoggerFactory.getLogger(SmtpSettings.class);

    public enum Security {
        STARTTLS(587), TLS(465), NONE(25);

        final int defaultPort;

        Security(int defaultPort) {
            this.defaultPort = defaultPort;
        }
    }

    private final boolean enabled;
    private final String host;
    private final int port;
    private final Security security;
    private final String username;
    private final String password;
    private final InternetAddress from;
    private final boolean skipVerify;
    private final List<X509Certificate> caCerts;

    SmtpSettings(@Value("${custody.mail.smtp.enabled:false}") boolean enabled,
                 @Value("${custody.mail.smtp.host:}") String host,
                 @Value("${custody.mail.smtp.port:}") String port,
                 @Value("${custody.mail.smtp.security:starttls}") String security,
                 @Value("${custody.mail.smtp.username:}") String username,
                 @Value("${custody.mail.smtp.password:}") String password,
                 @Value("${custody.mail.smtp.from:}") String from,
                 @Value("${custody.mail.smtp.tls-skip-verify:false}") boolean skipVerify,
                 @Value("${custody.mail.smtp.ca-file:}") String caFile) {
        this.enabled = enabled;
        if (!enabled) {
            this.host = null;
            this.port = 0;
            this.security = null;
            this.username = null;
            this.password = null;
            this.from = null;
            this.skipVerify = false;
            this.caCerts = List.of();
            LOG.info("內建寄送通知信：關閉（信只產生、不寄出）");
            return;
        }
        this.host = required(host, "CUSTODY_MAIL_SMTP_HOST（SMTP 主機）");
        this.security = security(security);
        this.port = port(port, this.security);
        this.username = blank(username);
        this.password = password == null || password.isEmpty() ? null : password;
        if (this.username != null && this.password == null) {
            throw fail("有設定 CUSTODY_MAIL_SMTP_USERNAME 就必須提供密碼（祕密檔 CUSTODY_MAIL_SMTP_PASSWORD）");
        }
        if (this.username == null && this.password != null) {
            throw fail("有 SMTP 密碼（CUSTODY_MAIL_SMTP_PASSWORD）就必須設定帳號 CUSTODY_MAIL_SMTP_USERNAME；不需要認證時把密碼檔清空");
        }
        this.from = from(required(from, "CUSTODY_MAIL_SMTP_FROM（寄件人）"));
        this.skipVerify = skipVerify;
        this.caCerts = caFile == null || caFile.isBlank() ? List.of() : loadCa(Path.of(caFile.strip()));
        if (this.security == Security.NONE) {
            if (this.username != null) throw fail("加密方式為 none 時不能設定帳號密碼（密碼會以明碼傳送）；請改用 starttls 或 tls");
            if (skipVerify) throw fail("加密方式為 none 時沒有憑證可驗證，不能設定 CUSTODY_MAIL_SMTP_TLS_SKIP_VERIFY");
            if (!caCerts.isEmpty()) throw fail("加密方式為 none 時沒有憑證可驗證，不能設定 CUSTODY_MAIL_SMTP_CA_FILE");
        }
        if (skipVerify && !caCerts.isEmpty()) throw fail("CUSTODY_MAIL_SMTP_TLS_SKIP_VERIFY 與 CUSTODY_MAIL_SMTP_CA_FILE 只能擇一");

        LOG.info("內建寄送通知信：開啟，SMTP {}:{}，加密 {}，{}，寄件人 {}", this.host, this.port, this.security.name().toLowerCase(),
            this.username == null ? "不認證" : "帳號 " + this.username, this.from.getAddress());
        if (this.security == Security.NONE) LOG.warn("內建寄送通知信不加密（CUSTODY_MAIL_SMTP_SECURITY=none）：信件內容以明碼在網路上傳送");
        if (skipVerify) LOG.warn("內建寄送通知信不驗證 SMTP 伺服器憑證（CUSTODY_MAIL_SMTP_TLS_SKIP_VERIFY=true）：可能被中間人攔截，建議改用 CUSTODY_MAIL_SMTP_CA_FILE");
    }

    public boolean enabled() {
        return enabled;
    }

    /**
     * 給後台看的設定摘要（唯讀）：主機、埠、加密方式、帳號、寄件人與憑證驗證方式，不含密碼。寄信功能關閉時是 null。
     * certificate：system＝只信任系統內建的 CA；ca-file＝另外信任 CA 檔；skip-verify＝不驗證；none＝不加密。
     */
    public Map<String, Object> view() {
        if (!enabled) return null;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("host", host);
        m.put("port", port);
        m.put("security", security.name().toLowerCase());
        m.put("username", username);
        m.put("from", from.getPersonal() == null ? from.getAddress() : from.getPersonal() + " <" + from.getAddress() + ">");
        m.put("certificate", security == Security.NONE ? "none" : skipVerify ? "skip-verify" : caCerts.isEmpty() ? "system" : "ca-file");
        return m;
    }

    String host() {
        return host;
    }

    int port() {
        return port;
    }

    Security security() {
        return security;
    }

    String username() {
        return username;
    }

    String password() {
        return password;
    }

    InternetAddress from() {
        return from;
    }

    boolean skipVerify() {
        return skipVerify;
    }

    List<X509Certificate> caCerts() {
        return caCerts;
    }

    private static Security security(String v) {
        String s = v == null || v.isBlank() ? "starttls" : v.strip().toLowerCase();
        return switch (s) {
            case "starttls" -> Security.STARTTLS;
            case "tls" -> Security.TLS;
            case "none" -> Security.NONE;
            default -> throw fail("CUSTODY_MAIL_SMTP_SECURITY 只能是 starttls、tls 或 none：" + v);
        };
    }

    private static int port(String v, Security security) {
        if (v == null || v.isBlank()) return security.defaultPort;
        try {
            int p = Integer.parseInt(v.strip());
            if (p >= 1 && p <= 65535) return p;
        } catch (NumberFormatException e) {
            // 落到下面
        }
        throw fail("CUSTODY_MAIL_SMTP_PORT 需為 1 到 65535：" + v);
    }

    /** 寄件人：一個信箱，可以帶顯示名稱（例如 {@code 簽名服務 <noreply@bank.example>}）。 */
    private static InternetAddress from(String v) {
        try {
            InternetAddress[] parsed = InternetAddress.parseHeader(v, true);
            if (parsed.length != 1) throw fail("CUSTODY_MAIL_SMTP_FROM 只能是一個信箱：" + v);
            InternetAddress a = parsed[0];
            a.validate();
            if (a.getAddress().indexOf('@') < 1) throw fail("CUSTODY_MAIL_SMTP_FROM 格式不正確：" + v);
            // parseHeader 把顯示名稱當成已編碼原樣保留，中文會以未編碼的 UTF-8 寫進 From 標頭；重建一次，非 ASCII 才照 RFC 2047 編碼
            return a.getPersonal() == null ? a : new InternetAddress(a.getAddress(), a.getPersonal(), "UTF-8");
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        } catch (AddressException e) {
            throw fail("CUSTODY_MAIL_SMTP_FROM 格式不正確：" + v);
        }
    }

    private static List<X509Certificate> loadCa(Path file) {
        try (InputStream in = Files.newInputStream(file)) {
            List<X509Certificate> certs = CertificateFactory.getInstance("X.509").generateCertificates(in).stream()
                .map(c -> (X509Certificate) c).toList();
            if (certs.isEmpty()) throw fail("CUSTODY_MAIL_SMTP_CA_FILE 裡沒有憑證：" + file);
            return certs;
        } catch (IOException e) {
            throw fail("讀不到 CUSTODY_MAIL_SMTP_CA_FILE：" + file);
        } catch (CertificateException e) {
            throw fail("CUSTODY_MAIL_SMTP_CA_FILE 不是 PEM 格式的憑證：" + file);
        }
    }

    private static String required(String v, String name) {
        String s = blank(v);
        if (s == null) throw fail("開啟寄信（CUSTODY_MAIL_SMTP_ENABLED=true）時必須設定 " + name);
        return s;
    }

    private static String blank(String v) {
        return v == null || v.isBlank() ? null : v.strip();
    }

    private static IllegalStateException fail(String message) {
        return new IllegalStateException("內建寄送通知信的設定不正確：" + message);
    }
}
