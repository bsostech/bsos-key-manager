package tw.bsos.hsmsigning.health;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.CRLException;
import java.security.cert.CertificateException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import tw.bsos.hsmsigning.health.HealthCheck.Outcome;
import tw.bsos.hsmsigning.health.SystemHealth.Item;
import tw.bsos.hsmsigning.health.SystemHealth.Level;

class ExpiryCheckTest {
    static final Instant NOW = Instant.parse("2026-12-08T04:00:00Z");
    static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    static final Instant ISSUED = NOW.minus(Duration.ofDays(400));

    @TempDir Path dir;

    Path file(String name, String content) throws Exception {
        return Files.writeString(dir.resolve(name), content);
    }

    Outcome cert(Instant notAfter) throws Exception {
        return new CertificateExpiryCheck("server-ip", "伺服器憑證（用 IP 連）", file("c.crt", TestPki.cert(ISSUED, notAfter)), CLOCK).check();
    }

    static void assertExpiry(Outcome o, Level level, long daysLeft) {
        assertThat(o.level()).isEqualTo(level);
        assertThat(o.fields()).containsEntry("daysLeft", daysLeft);
    }

    @Test
    void daysLeftRoundDownAndAnExpiredCertificateIsCritical() throws Exception {
        assertExpiry(cert(NOW.plus(Duration.ofDays(400)).plusSeconds(3600)), Level.OK, 400);
        assertExpiry(cert(NOW.plus(Duration.ofDays(30))), Level.OK, 30);                       // 剛好 30 天
        assertExpiry(cert(NOW.plus(Duration.ofDays(30)).minusSeconds(1)), Level.WARNING, 29);  // 差一秒 30 天
        assertExpiry(cert(NOW.plus(Duration.ofHours(23))), Level.WARNING, 0);                  // 今天之內到期
        assertExpiry(cert(NOW), Level.CRITICAL, 0);                                            // 正好到期
        assertExpiry(cert(NOW.minus(Duration.ofHours(6))), Level.CRITICAL, -1);                // 過期不到一天
        assertExpiry(cert(NOW.minus(Duration.ofDays(100)).minusSeconds(1)), Level.CRITICAL, -101);
    }

    @Test
    void theExpiryIsInUtcAndTheDetailUsesTheTaipeiDate() throws Exception {
        Outcome o = cert(Instant.parse("2027-11-10T09:35:09Z"));
        assertThat(o.fields()).containsExactly(Map.entry("expiresAt", "2027-11-10T09:35:09Z"), Map.entry("daysLeft", 337L));
        assertThat(SystemHealth.detail(new Item("server-ip", "伺服器憑證（用 IP 連）", o.level(), o.fields()))).isEqualTo("將於 2027-11-10 到期，剩 337 天");
        Outcome expired = cert(NOW.minus(Duration.ofHours(6)));
        assertThat(SystemHealth.detail(new Item("server-ip", "伺服器憑證（用 IP 連）", expired.level(), expired.fields()))).isEqualTo("已於 2026-12-08 到期");
    }

    @Test
    void theCertificateThatExpiresFirstCountsWhenAFileHasSeveral() throws Exception {
        Path bundle = file("bundle.pem", TestPki.cert(ISSUED, NOW.plus(Duration.ofDays(400))) + TestPki.cert(ISSUED, NOW.plus(Duration.ofDays(20)).plusSeconds(60))
            + TestPki.cert(ISSUED, NOW.plus(Duration.ofDays(900))));
        Outcome o = new CertificateExpiryCheck("client-ca", "客戶端憑證的 CA 憑證", bundle, CLOCK).check();
        assertExpiry(o, Level.WARNING, 20);
        assertThat(o.fields()).containsEntry("expiresAt", NOW.plus(Duration.ofDays(20)).plusSeconds(60).toString());
    }

    @Test
    void theTextEasyRsaWritesBeforeTheCertificateIsSkipped() throws Exception {
        Path crt = file("server-ip.crt", "Certificate:\n    Data:\n        Version: 3 (0x2)\n        Serial Number: 1\n" + TestPki.cert(ISSUED, NOW.plus(Duration.ofDays(60))));
        assertExpiry(new CertificateExpiryCheck("server-ip", "伺服器憑證（用 IP 連）", crt, CLOCK).check(), Level.OK, 60);
    }

    @Test
    void theCrlUsesItsNextUpdateAndTheEarliestOneWhenThereAreSeveral() throws Exception {
        Path one = file("one.crl", TestPki.crl(NOW.minus(Duration.ofDays(1)), NOW.plus(Duration.ofDays(364))));
        assertExpiry(new CrlExpiryCheck("client-ca-crl", "撤銷清單", one, CLOCK).check(), Level.OK, 364);
        Path two = file("two.crl", TestPki.crl(NOW, NOW.plus(Duration.ofDays(364))) + TestPki.crl(NOW, NOW.minus(Duration.ofDays(2))));
        assertExpiry(new CrlExpiryCheck("client-ca-crl", "撤銷清單", two, CLOCK).check(), Level.CRITICAL, -2);
    }

    @Test
    void aMissingFileIsCriticalAndSaysSo() throws Exception {
        for (ExpiryCheck c : List.of(new CrlExpiryCheck("client-ca-crl", "撤銷清單", dir.resolve("client-ca.crl"), CLOCK),
                new CertificateExpiryCheck("server-domain", "伺服器憑證（用網域連）", dir.resolve("server-domain.crt"), CLOCK))) {
            Outcome o = c.check();
            assertThat(o.level()).isEqualTo(Level.CRITICAL);
            assertThat(o.fields()).containsExactly(Map.entry("message", "檔案不存在"));
        }
    }

    @Test
    void aFileThatIsNotACertificateOrIsEmptyOrACrlWithoutNextUpdateCannotBeRead() throws Exception {
        assertThatThrownBy(() -> new CertificateExpiryCheck("client-ca", "客戶端憑證的 CA 憑證", file("garbage.pem", "not a certificate\n"), CLOCK).check())
            .isInstanceOf(CertificateException.class);
        assertThatThrownBy(() -> new CertificateExpiryCheck("client-ca", "客戶端憑證的 CA 憑證", file("empty.pem", ""), CLOCK).check())
            .isInstanceOf(CertificateException.class);
        assertThatThrownBy(() -> new CrlExpiryCheck("client-ca-crl", "撤銷清單", file("garbage.crl", "not a crl\n"), CLOCK).check())
            .isInstanceOf(CRLException.class);
        assertThatThrownBy(() -> new CrlExpiryCheck("client-ca-crl", "撤銷清單", file("no-next.crl", TestPki.crl(NOW, null)), CLOCK).check())
            .isInstanceOf(CRLException.class).hasMessageContaining("nextUpdate");
        // 一個憑證檔放了撤銷清單，也是讀不出來
        assertThatThrownBy(() -> new CertificateExpiryCheck("client-ca", "客戶端憑證的 CA 憑證", file("crl-as-cert.pem", TestPki.crl(NOW, NOW.plus(Duration.ofDays(9)))), CLOCK).check())
            .isInstanceOf(CertificateException.class);
    }

    @Test
    void whatCannotBeReadIsCriticalWithTheSameMessageAsBefore() throws Exception {
        SystemHealth health = new SystemHealth(CLOCK);
        new SystemHealthChecker(health, List.of(
            new CrlExpiryCheck("client-ca-crl", "撤銷清單", file("no-next.crl", TestPki.crl(NOW, null)), CLOCK),
            new CertificateExpiryCheck("client-ca", "客戶端憑證的 CA 憑證", file("garbage.pem", "garbage"), CLOCK),
            new CertificateExpiryCheck("server-ip", "伺服器憑證（用 IP 連）", file("ok.crt", TestPki.cert(ISSUED, NOW.plus(Duration.ofDays(99)))), CLOCK)),
            CLOCK, false, Duration.ofHours(24), Duration.ofSeconds(1)).runOnce();
        List<Item> items = health.read().items();
        assertThat(items).extracting(Item::key).containsExactly("client-ca-crl", "client-ca", "server-ip");
        assertThat(items).extracting(Item::level).containsExactly(Level.CRITICAL, Level.CRITICAL, Level.OK);
        assertThat(items.get(0).fields()).containsExactly(Map.entry("message", "讀不出到期日"));
        assertThat(items.get(1).fields()).containsExactly(Map.entry("message", "讀不出到期日"));
        assertThat(items.get(2).fields()).containsEntry("daysLeft", 99L);
    }
}
