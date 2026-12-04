package tw.bsos.hsmsigning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * 閘道轉整張客戶端憑證時（custody.gateway.cert-source=certificate，部署用的設定），後端依憑證本身的效期判斷，
 * 不看後台登記的到期日；同一組檢查對每個資料庫各跑一遍。用 certs/client-a.pem，撥測試時鐘而不另發憑證。
 */
abstract class AbstractCertificateModeTest extends ClientApiTestBase {
    /** `openssl x509 -in certs/client-a.pem -noout -fingerprint -sha256 -dates` 的結果。 */
    static final String FINGERPRINT = "AF67C1B7520CE77B6C8C0E0FCC2CE133E70484925D353A97711E065116DE4052";
    static final Instant NOT_BEFORE = Instant.parse("2026-10-27T02:15:36Z"), NOT_AFTER = Instant.parse("2036-10-24T02:15:36Z");
    static final String CODE = "ACT-7K3M-9QWE-2XRT-5BNV";
    /** nginx 的 $ssl_client_escaped_cert：URL 編碼的 PEM，空白是 %20。 */
    static final String CLIENT_CERT = URLEncoder.encode(pem(), StandardCharsets.UTF_8).replace("+", "%20");

    static void certificateProperties(DynamicPropertyRegistry r) {
        gatewayProperties(r);
        r.add("custody.gateway.cert-source", () -> "certificate");
    }

    private static String pem() {
        try (InputStream in = AbstractCertificateModeTest.class.getResourceAsStream("/certs/client-a.pem")) {
            return new String(in.readAllBytes(), StandardCharsets.US_ASCII);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** 登記 client-a、還沒有 API Key 的客戶。同一張憑證只能登記在一家，先把之前案例的客戶換成別的指紋。 */
    Seeded registeredWithoutKey() {
        app().update("update custody.institution set cert_fingerprint = ? where cert_fingerprint = ?", hex(64).toUpperCase(), FINGERPRINT);
        return seedWithoutKey(FINGERPRINT);
    }

    Seeded registered() {
        Seeded s = registeredWithoutKey();
        return addKey(s, "active");
    }

    MockHttpServletRequestBuilder withCert(MockHttpServletRequestBuilder b, String apiKey) {
        return viaGateway(b, apiKey, null, CLIENT_IP).header("Client-Cert", CLIENT_CERT);
    }

    MockHttpServletRequestBuilder activate(Seeded s) {
        return withCert(post("/v1/activate").contentType(MediaType.APPLICATION_JSON).content("{\"activationCode\":\"" + CODE + "\",\"taxId\":\"" + s.taxId() + "\"}"), null);
    }

    void assertBlockedAndAttributed(MvcResult r, String code, Seeded s) throws Exception {
        assertError(r, 403, code);
        Map<String, Object> log = logOf(r);
        assertThat(log.get("institution_id")).as("API Key 對得上，記在那家客戶名下").isEqualTo(s.institutionId());
        assertThat(log.get("api_key_id")).isEqualTo(s.keyId());
    }

    @Test
    void thePastRegisteredExpiryDateDoesNotBlockAValidCertificate() throws Exception {
        Seeded s = registered();
        app().update("update custody.institution set cert_expires_at = ? where id = ?", at(clock.instant().minusSeconds(60)), s.institutionId());
        mvc.perform(withCert(get("/v1/ping"), s.secret())).andExpect(status().isOk());
    }

    @Test
    void theCertificateIsValidThroughNotAfterAndExpiredOneSecondLater() throws Exception {
        Seeded s = registered();
        clock.set(NOT_AFTER);
        mvc.perform(withCert(get("/v1/ping"), s.secret())).andExpect(status().isOk());

        clock.set(NOT_AFTER.plusSeconds(1));
        assertBlockedAndAttributed(mvc.perform(withCert(get("/v1/ping"), s.secret())).andReturn(), "CLIENT_CERT_EXPIRED", s);
    }

    @Test
    void aCertificateBeforeNotBeforeIsAMismatchLikeAtTheGateway() throws Exception {
        Seeded s = registered();
        clock.set(NOT_BEFORE.minusSeconds(1));
        assertBlockedAndAttributed(mvc.perform(withCert(get("/v1/ping"), s.secret())).andReturn(), "CLIENT_CERT_MISMATCH", s);

        clock.set(NOT_BEFORE);
        mvc.perform(withCert(get("/v1/ping"), s.secret())).andExpect(status().isOk());
    }

    @Test
    void activationIsBlockedTheSameWayBeforeTheSlowHash() throws Exception {
        Instant normal = clock.instant();
        Seeded s = registeredWithoutKey();
        addActivationCode(s.institutionId(), CODE, "pending", normal.minusSeconds(60));
        long before = hasher.verifications();

        clock.set(NOT_AFTER.plusSeconds(1));
        MvcResult expired = mvc.perform(activate(s)).andReturn();
        assertError(expired, 403, "CLIENT_CERT_EXPIRED");
        assertThat(logOf(expired).get("institution_id")).as("憑證對得上，記在那家客戶名下").isEqualTo(s.institutionId());

        clock.set(NOT_BEFORE.minusSeconds(1));
        MvcResult early = mvc.perform(activate(s)).andReturn();
        assertError(early, 403, "CLIENT_CERT_MISMATCH");
        assertThat(logOf(early).get("institution_id")).isEqualTo(s.institutionId());
        assertThat(hasher.verifications()).as("都在慢雜湊之前被擋下").isEqualTo(before);

        // 效期內、登記的到期日已過：啟用照常，啟用碼也沒有被前面的請求用掉
        clock.set(normal);
        app().update("update custody.institution set cert_expires_at = ? where id = ?", at(normal.minusSeconds(60)), s.institutionId());
        mvc.perform(activate(s)).andExpect(status().isOk());
    }
}
