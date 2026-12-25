package tw.bsos.hsmsigning.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class ApiUnitTest {
    static final String HEX = "AB".repeat(32);

    @Test
    void ipRangeMatchesAddressesAndCidrs() {
        assertThat(IpRange.parse("203.0.113.7").contains("203.0.113.7")).isTrue();
        assertThat(IpRange.parse("203.0.113.7").contains("203.0.113.8")).isFalse();
        assertThat(IpRange.parse("198.51.100.0/24").contains("198.51.100.255")).isTrue();
        assertThat(IpRange.parse("198.51.100.0/24").contains("198.51.101.1")).isFalse();
        assertThat(IpRange.parse("2001:db8::/32").contains("2001:db8:1::5")).isTrue();
        assertThat(IpRange.parse("2001:db8::/32").contains("2001:db9::1")).isFalse();
        assertThat(IpRange.parse("10.0.0.1").contains("::ffff:10.0.0.1")).as("IPv4-mapped IPv6 還原成 IPv4").isTrue();
        assertThat(IpRange.parse("::1/128").contains("::1")).as("冒號開頭的 IPv6").isTrue();
    }

    @Test
    void ipRangeComparesOnlyThePrefixBitsWhenThePrefixIsNotAWholeByte() {
        assertThat(IpRange.parse("192.0.2.0/25").contains("192.0.2.127")).isTrue();
        assertThat(IpRange.parse("192.0.2.0/25").contains("192.0.2.128")).isFalse();
        assertThat(IpRange.parse("192.0.2.128/25").contains("192.0.2.128")).isTrue();
        assertThat(IpRange.parse("192.0.2.128/25").contains("192.0.2.127")).isFalse();
        assertThat(IpRange.parse("192.0.2.200/25").contains("192.0.2.130")).as("基準位址的主機位元不影響比對").isTrue();
        assertThat(IpRange.parse("10.16.0.0/20").contains("10.16.15.255")).isTrue();
        assertThat(IpRange.parse("10.16.0.0/20").contains("10.16.16.0")).isFalse();
        assertThat(IpRange.parse("10.16.0.0/20").contains("10.17.0.1")).isFalse();
        assertThat(IpRange.parse("203.0.113.6/31").contains("203.0.113.7")).isTrue();
        assertThat(IpRange.parse("203.0.113.6/31").contains("203.0.113.8")).isFalse();
        assertThat(IpRange.parse("0.0.0.0/0").contains("198.51.100.9")).isTrue();
        assertThat(IpRange.parse("2001:db8:0:80::/57").contains("2001:db8:0:ff::1")).isTrue();
        assertThat(IpRange.parse("2001:db8:0:80::/57").contains("2001:db8:0:7f::1")).isFalse();
        assertThat(IpRange.parse("10.0.0.0/8").contains("2001:db8::1")).as("IPv4 的範圍不含 IPv6").isFalse();
    }

    @Test
    void ipRangeRejectsAnythingThatIsNotALiteral() {
        for (String bad : List.of("127.1", "0x7f.1", "abc", "example.com", "10.0.0.256", "10.0.0.0/33", "10.0.0.0/x", ".1:2:3", ".::1")) {
            assertThatThrownBy(() -> IpRange.parse(bad)).as(bad).isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(IpRange.parse("10.0.0.1").contains("not-an-ip")).isFalse();
    }

    @Test
    void fingerprintAcceptsHexAndBase64OfThe32ByteDigest() {
        assertThat(CertFingerprint.normalize(HEX.toLowerCase())).isEqualTo(HEX);
        assertThat(CertFingerprint.normalize("AB:".repeat(31) + "AB")).isEqualTo(HEX);
        String base64 = Base64.getEncoder().encodeToString(HexFormat.of().parseHex(HEX));
        assertThat(CertFingerprint.normalize(base64)).isEqualTo(HEX);
        for (String bad : new String[] {null, "", "abc", "AB".repeat(31), "ZZ".repeat(32)}) {
            assertThat(CertFingerprint.normalize(bad)).as(String.valueOf(bad)).isNull();
        }
    }

    GatewayTrust trust(String secret) {
        GatewayProperties p = new GatewayProperties();
        p.setTrustedSources(List.of("10.0.0.0/8"));
        p.setSharedSecret(secret);
        return new GatewayTrust(p);
    }

    MockHttpServletRequest request(String remote) {
        MockHttpServletRequest r = new MockHttpServletRequest();
        r.setRemoteAddr(remote);
        return r;
    }

    @Test
    void headersFromAnUntrustedSourceAreIgnored() {
        MockHttpServletRequest r = request("198.51.100.5");
        r.addHeader("client_cert_sha256_fingerprint", HEX);
        r.addHeader("X-Forwarded-For", "1.2.3.4");
        GatewayTrust.Resolved got = trust("s3cret").resolve(r);
        assertThat(got.cert()).isNull();
        assertThat(got.clientIp()).isEqualTo("198.51.100.5");
    }

    @Test
    void trustedSourceNeedsTheSharedSecretToo() {
        MockHttpServletRequest withoutSecret = request("10.1.2.3");
        withoutSecret.addHeader("client_cert_sha256_fingerprint", HEX);
        assertThat(trust("s3cret").resolve(withoutSecret).cert()).isNull();

        MockHttpServletRequest ok = request("10.1.2.3");
        ok.addHeader("client_cert_sha256_fingerprint", HEX);
        ok.addHeader("X-Gateway-Secret", "s3cret");
        ok.addHeader("X-Forwarded-For", "203.0.113.7");
        GatewayTrust.Resolved got = trust("s3cret").resolve(ok);
        assertThat(got.cert()).as("只轉指紋時沒有效期，效期由閘道負責").isEqualTo(new PresentedCert(HEX, null));
        assertThat(got.clientIp()).isEqualTo("203.0.113.7");
    }

    @Test
    void clientCannotForgeTheLeftmostForwardedAddress() {
        MockHttpServletRequest r = request("10.1.2.3");
        r.addHeader("X-Gateway-Secret", "s3cret");
        r.addHeader("X-Forwarded-For", "9.9.9.9, 203.0.113.7");
        assertThat(trust("s3cret").resolve(r).clientIp()).isEqualTo("203.0.113.7");
    }

    @Test
    void duplicatedFingerprintHeaderCountsAsNoCertificate() {
        MockHttpServletRequest r = request("10.1.2.3");
        r.addHeader("X-Gateway-Secret", "s3cret");
        r.addHeader("client_cert_sha256_fingerprint", HEX);
        r.addHeader("client_cert_sha256_fingerprint", HEX);
        assertThat(trust("s3cret").resolve(r).cert()).isNull();
    }

    /** openssl 產生的測試憑證；指紋與效期為 `openssl x509 -noout -fingerprint -sha256 -dates` 的結果。 */
    static final String PEM = """
        -----BEGIN CERTIFICATE-----
        MIIBgzCCASmgAwIBAgIUPh0Brb04eROWkgkkrL5GUbtr16EwCgYIKoZIzj0EAwIw
        FjEUMBIGA1UEAwwLdGVzdC1jbGllbnQwIBcNMjYxMTEwMDkxMTQyWhgPMjEyNjEw
        MTcwOTExNDJaMBYxFDASBgNVBAMMC3Rlc3QtY2xpZW50MFkwEwYHKoZIzj0CAQYI
        KoZIzj0DAQcDQgAEiexqeYx9ISa3etUEwhyPWtOw9yFEP0u4dCdBqRWUSZU43e9d
        IQi/8Edhvzb/gJX0MAs383GUMDnHXfnGd4FrMaNTMFEwHQYDVR0OBBYEFBUoBg0L
        8/9AcEy9e6GaW0H9Tb/tMB8GA1UdIwQYMBaAFBUoBg0L8/9AcEy9e6GaW0H9Tb/t
        MA8GA1UdEwEB/wQFMAMBAf8wCgYIKoZIzj0EAwIDSAAwRQIgXuI6lzis9n0pjkn/
        7phZIUl2eNKnRX6eXij9FWYnLb0CIQC3Kbp95lqZMOS1fA5cmRnrYSCpYv3Vh0GJ
        hZgXWJUZmA==
        -----END CERTIFICATE-----
        """;
    static final PresentedCert PEM_CERT = new PresentedCert("01EC9FCA80E44D3BF6832B808CD4A67E5929AA8E03884B8168CBAE5055FC49F7",
        new PresentedCert.Validity(Instant.parse("2026-11-10T09:11:42Z"), Instant.parse("2126-10-17T09:11:42Z")));

    /** nginx 的 $ssl_client_escaped_cert：URL 編碼，空白是 %20。 */
    static String nginxEscaped(String pem) {
        return URLEncoder.encode(pem, StandardCharsets.UTF_8).replace("+", "%20");
    }

    @Test
    void wholeCertificateGivesItsFingerprintAndValidityFromNginxOrRfc9440Form() {
        assertThat(CertFingerprint.parseCertificate(nginxEscaped(PEM))).isEqualTo(PEM_CERT);
        String body = PEM.replace("-----BEGIN CERTIFICATE-----", "").replace("-----END CERTIFICATE-----", "").replaceAll("\\s", "");
        assertThat(CertFingerprint.parseCertificate(":" + body + ":")).isEqualTo(PEM_CERT);

        byte[] der = Base64.getDecoder().decode(body);
        String trailing = Base64.getEncoder().encodeToString(Arrays.copyOf(der, der.length + 4));
        for (String bad : new String[] {null, "", "::", "not-a-cert", ":" + body.substring(10) + ":", ":" + trailing + ":", nginxEscaped(PEM.replace("MIIB", "MIIC"))}) {
            assertThat(CertFingerprint.parseCertificate(bad)).as(String.valueOf(bad)).isNull();
        }
    }

    GatewayTrust certificateTrust() {
        GatewayProperties p = new GatewayProperties();
        p.setTrustedSources(List.of("10.0.0.0/8"));
        p.setSharedSecret("s3cret");
        p.setCertSource(GatewayProperties.CertSource.CERTIFICATE);
        return new GatewayTrust(p);
    }

    @Test
    void certificateSourceReadsOnlyTheCertificateHeader() {
        MockHttpServletRequest r = request("10.1.2.3");
        r.addHeader("X-Gateway-Secret", "s3cret");
        r.addHeader("client_cert_sha256_fingerprint", HEX);
        assertThat(certificateTrust().resolve(r).cert()).isNull();

        r.addHeader("Client-Cert", nginxEscaped(PEM));
        assertThat(certificateTrust().resolve(r).cert()).isEqualTo(PEM_CERT);

        r.addHeader("Client-Cert", nginxEscaped(PEM));
        assertThat(certificateTrust().resolve(r).cert()).as("重複的憑證標頭").isNull();

        MockHttpServletRequest untrusted = request("198.51.100.5");
        untrusted.addHeader("X-Gateway-Secret", "s3cret");
        untrusted.addHeader("Client-Cert", nginxEscaped(PEM));
        assertThat(certificateTrust().resolve(untrusted).cert()).isNull();
    }

    @Test
    void trustedSourcesWithoutASecretFailAtStartup() {
        GatewayProperties p = new GatewayProperties();
        p.setTrustedSources(List.of("10.0.0.0/8"));
        assertThatThrownBy(() -> new GatewayTrust(p)).isInstanceOf(IllegalStateException.class);
    }
}
