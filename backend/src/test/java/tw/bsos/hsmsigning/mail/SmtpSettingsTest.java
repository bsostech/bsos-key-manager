package tw.bsos.hsmsigning.mail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SmtpSettingsTest {

    static SmtpSettings of(String host, String port, String security, String user, String password, String from, boolean skipVerify, String caFile) {
        return new SmtpSettings(true, host, port, security, user, password, from, skipVerify, caFile);
    }

    static SmtpSettings ok(String security, String user, String password) {
        return of("smtp.bank.example", "", security, user, password, "noreply@bank.example", false, "");
    }

    @Test
    void offIgnoresEveryOtherSetting() {
        SmtpSettings s = new SmtpSettings(false, "", "abc", "nonsense", "user", "", "not-an-address", true, "/no/such/file");
        assertThat(s.enabled()).isFalse();
    }

    @Test
    void portDefaultsFollowTheSecurityMode() {
        assertThat(ok("starttls", "", "").port()).isEqualTo(587);
        assertThat(ok("tls", "", "").port()).isEqualTo(465);
        assertThat(ok("none", "", "").port()).isEqualTo(25);
        assertThat(ok("", "", "").security()).isEqualTo(SmtpSettings.Security.STARTTLS);
        assertThat(of("smtp.bank.example", "2525", "STARTTLS", "", "", "noreply@bank.example", false, "").port()).isEqualTo(2525);
    }

    @Test
    void hostAndSenderAreRequired() {
        assertThatThrownBy(() -> of(" ", "", "starttls", "", "", "noreply@bank.example", false, "")).hasMessageContaining("CUSTODY_MAIL_SMTP_HOST");
        assertThatThrownBy(() -> of("smtp.bank.example", "", "starttls", "", "", "", false, "")).hasMessageContaining("CUSTODY_MAIL_SMTP_FROM");
    }

    @Test
    void malformedValuesStopTheService() {
        assertThatThrownBy(() -> of("smtp.bank.example", "", "ssl", "", "", "noreply@bank.example", false, "")).hasMessageContaining("CUSTODY_MAIL_SMTP_SECURITY");
        assertThatThrownBy(() -> of("smtp.bank.example", "70000", "starttls", "", "", "noreply@bank.example", false, "")).hasMessageContaining("CUSTODY_MAIL_SMTP_PORT");
        assertThatThrownBy(() -> of("smtp.bank.example", "", "starttls", "", "", "not an address", false, "")).hasMessageContaining("CUSTODY_MAIL_SMTP_FROM");
        assertThatThrownBy(() -> of("smtp.bank.example", "", "starttls", "", "", "a@bank.example, b@bank.example", false, "")).hasMessageContaining("CUSTODY_MAIL_SMTP_FROM");
    }

    @Test
    void senderMayCarryADisplayName() {
        SmtpSettings s = of("smtp.bank.example", "", "starttls", "", "", "簽名服務 <noreply@bank.example>", false, "");
        assertThat(s.from().getAddress()).isEqualTo("noreply@bank.example");
        assertThat(s.from().getPersonal()).isEqualTo("簽名服務");
        assertThat(s.from().toString()).as("顯示名稱照 RFC 2047 編碼").startsWith("=?UTF-8?").endsWith(" <noreply@bank.example>");
        assertThat(of("smtp.bank.example", "", "starttls", "", "", "Signing Service <noreply@bank.example>", false, "").from().toString())
            .as("ASCII 的顯示名稱不編碼").isEqualTo("Signing Service <noreply@bank.example>");
    }

    @Test
    void usernameAndPasswordComeTogether() {
        assertThat(ok("starttls", "", "").username()).isNull();
        assertThat(ok("starttls", "mailer", "secret").username()).isEqualTo("mailer");
        assertThatThrownBy(() -> ok("starttls", "mailer", "")).hasMessageContaining("CUSTODY_MAIL_SMTP_PASSWORD");
        assertThatThrownBy(() -> ok("starttls", "", "secret")).hasMessageContaining("CUSTODY_MAIL_SMTP_USERNAME");
    }

    @Test
    void plainTextConnectionsCannotCarryCredentialsOrCertificateOptions(@TempDir Path dir) throws Exception {
        assertThatThrownBy(() -> ok("none", "mailer", "secret")).hasMessageContaining("none");
        assertThatThrownBy(() -> of("smtp.bank.example", "", "none", "", "", "noreply@bank.example", true, "")).hasMessageContaining("TLS_SKIP_VERIFY");
        Path ca = writeCa(dir);
        assertThatThrownBy(() -> of("smtp.bank.example", "", "none", "", "", "noreply@bank.example", false, ca.toString())).hasMessageContaining("CA_FILE");
    }

    @Test
    void caFileIsLoadedAndCannotBeCombinedWithSkipVerify(@TempDir Path dir) throws Exception {
        Path ca = writeCa(dir);
        assertThat(of("smtp.bank.example", "", "tls", "", "", "noreply@bank.example", false, ca.toString()).caCerts()).hasSize(1);
        assertThatThrownBy(() -> of("smtp.bank.example", "", "tls", "", "", "noreply@bank.example", true, ca.toString())).hasMessageContaining("擇一");
        assertThatThrownBy(() -> of("smtp.bank.example", "", "tls", "", "", "noreply@bank.example", false, dir.resolve("missing.pem").toString())).hasMessageContaining("讀不到");
        Path junk = Files.writeString(dir.resolve("junk.pem"), "not a certificate");
        assertThatThrownBy(() -> of("smtp.bank.example", "", "tls", "", "", "noreply@bank.example", false, junk.toString())).hasMessageContaining("CA_FILE");
    }

    @Test
    void theAdminViewShowsTheSettingsButNeverThePassword(@TempDir Path dir) throws Exception {
        assertThat(new SmtpSettings(false, "", "", "", "", "", "", false, "").view()).isNull();
        var v = of("smtp.bank.example", "", "starttls", "mailer", "s3cret-password", "簽名服務 <noreply@bank.example>", false, "").view();
        assertThat(v).containsEntry("host", "smtp.bank.example").containsEntry("port", 587).containsEntry("security", "starttls")
            .containsEntry("username", "mailer").containsEntry("from", "簽名服務 <noreply@bank.example>").containsEntry("certificate", "system");
        assertThat(v.toString()).doesNotContain("s3cret-password");
        assertThat(ok("none", "", "").view()).containsEntry("certificate", "none").containsEntry("username", null);
        assertThat(of("smtp.bank.example", "", "tls", "", "", "noreply@bank.example", true, "").view()).containsEntry("certificate", "skip-verify");
        assertThat(of("smtp.bank.example", "", "tls", "", "", "noreply@bank.example", false, writeCa(dir).toString()).view()).containsEntry("certificate", "ca-file");
    }

    @Test
    void skipVerifyIsAllowedWithEncryption() {
        assertThat(of("smtp.bank.example", "", "starttls", "", "", "noreply@bank.example", true, "").skipVerify()).isTrue();
    }

    /** 任何一張自簽憑證都可以當 CA 檔的內容；用 JDK 內建的測試金鑰庫產生太麻煩，這裡放一張固定的。 */
    static Path writeCa(Path dir) throws Exception {
        return Files.writeString(dir.resolve("ca.pem"), TestCerts.SELF_SIGNED_PEM);
    }
}
