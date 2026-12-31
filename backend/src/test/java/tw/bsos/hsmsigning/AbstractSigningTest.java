package tw.bsos.hsmsigning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.bouncycastle.jcajce.provider.digest.Keccak;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import tw.bsos.hsmsigning.support.TestDb;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tw.bsos.hsmsigning.api.SigningService;
import tw.bsos.hsmsigning.hsm.FakeHsm;
import tw.bsos.hsmsigning.hsm.HsmService;
import tw.bsos.hsmsigning.hsm.Secp256k1;
import tw.bsos.hsmsigning.hsm.Signature;

abstract class AbstractSigningTest extends ClientApiTestBase {
    static final JsonMapper JSON = JsonMapper.builder().build();

    @Autowired FakeHsm hsm;
    @Autowired SigningService signing;
    @Autowired HsmService hsmService;

    @BeforeEach
    void resetHsm() {
        hsm.down = false;
        hsm.beforeSign = () -> {};
        hsm.signCalls.set(0);
    }

    record Signer(Seeded seeded, String address, String label) {}

    @Test
    void pingReportsTheHsmFromTheLastHealthCheck() throws Exception {
        hsmService.health();
        mvc.perform(ping(seed())).andExpect(status().isOk())
            .andExpect(jsonPath("$.keyStore.manufacturer").value(FakeHsm.INFO.manufacturer()))
            .andExpect(jsonPath("$.keyStore.model").value(FakeHsm.INFO.model()))
            .andExpect(jsonPath("$.keyStore.firmware").value(FakeHsm.INFO.firmware()));
    }

    Signer signer() {
        Seeded s = seed();
        return withAddress(s);
    }

    Signer withAddress(Seeded s) {
        String label = "KM-SIGN-" + hex(12);
        byte[] pub = hsm.generateKey(label);
        String address = Secp256k1.address(pub);
        app().update("insert into custody.signing_address (id, institution_id, seq, hsm_key_label, address, public_key) values (?, ?, 1, ?, ?, ?)",
            "addr_" + hex(12), s.institutionId(), label, address, Secp256k1.toHex(pub));
        return new Signer(s, address, label);
    }

    static String digest(String seed) {
        return Secp256k1.toHex(new Keccak.Digest256().digest(seed.getBytes()));
    }

    MockHttpServletRequestBuilder sign(Signer g, String address, String hash, String key, String reference) {
        StringBuilder body = new StringBuilder("{\"address\":\"" + address + "\",\"hash\":\"" + hash + "\"");
        if (reference != null) body.append(",\"reference\":\"").append(reference).append("\"");
        body.append("}");
        MockHttpServletRequestBuilder b = viaGateway(post("/v1/sign").contentType(MediaType.APPLICATION_JSON).content(body.toString()),
            g.seeded().secret(), g.seeded().fingerprint(), CLIENT_IP);
        if (key != null) b.header("Idempotency-Key", key);
        return b;
    }

    MockHttpServletRequestBuilder signOk(Signer g, String hash, String key) {
        return sign(g, g.address(), hash, key, null);
    }

    MockHttpServletRequestBuilder getAs(Signer g, String path) {
        return viaGateway(get(path), g.seeded().secret(), g.seeded().fingerprint(), CLIENT_IP);
    }

    JsonNode json(MvcResult r) throws Exception {
        return JSON.readTree(r.getResponse().getContentAsString());
    }

    JdbcTemplate owner() {
        return new JdbcTemplate(db().dataSource(TestDb.OWNER));
    }

    int count(String sql, Object... args) {
        return app().queryForObject(sql, Integer.class, args);
    }

    @Test
    void signatureRecoversToTheSigningAddressForPlainDigestAndEip712Digest() throws Exception {
        Signer g = signer();
        byte[] domain = new Keccak.Digest256().digest("EIP712Domain".getBytes());
        byte[] struct = new Keccak.Digest256().digest("Mail".getBytes());
        byte[] typed = new byte[2 + 64];
        typed[0] = 0x19;
        typed[1] = 0x01;
        System.arraycopy(domain, 0, typed, 2, 32);
        System.arraycopy(struct, 0, typed, 34, 32);
        for (String hash : List.of(digest("transfer 1"), Secp256k1.toHex(new Keccak.Digest256().digest(typed)))) {
            JsonNode out = json(mvc.perform(signOk(g, hash, null)).andExpect(status().isOk()).andReturn());
            JsonNode sig = out.get("signature");
            Signature signature = new Signature(sig.get("r").asString(), sig.get("s").asString(), sig.get("v").asInt(), sig.get("yParity").asInt(), sig.get("hex").asString());
            assertThat(Secp256k1.recoverAddress(Secp256k1.fromHex(hash), signature)).isEqualTo(g.address());
            assertThat(signature.v()).isIn(27, 28);
            assertThat(signature.yParity()).isEqualTo(signature.v() - 27);
            assertThat(signature.hex()).hasSize(132).isEqualTo(signature.r() + signature.s().substring(2) + String.format("%02x", signature.v()));
            assertThat(out.get("status").asString()).isEqualTo("signed");
            assertThat(out.get("id").asString()).startsWith("sr_");
        }
    }

    @Test
    void uppercaseAddressAndHashAreAcceptedAndStoredLowercase() throws Exception {
        Signer g = signer();
        String hash = digest("case");
        JsonNode out = json(mvc.perform(sign(g, "0x" + g.address().substring(2).toUpperCase(), "0x" + hash.substring(2).toUpperCase(), null, null))
            .andExpect(status().isOk()).andReturn());
        assertThat(out.get("address").asString()).isEqualTo(g.address());
        assertThat(out.get("hash").asString()).isEqualTo(hash);
    }

    @Test
    void successfulSignWritesSignRequestAndCallLogInOneGo() throws Exception {
        Signer g = signer();
        MvcResult r = mvc.perform(signOk(g, digest("log"), "k-log")).andExpect(status().isOk()).andReturn();
        Map<String, Object> log = logOf(r);
        assertThat(log.get("endpoint")).isEqualTo("POST /v1/sign");
        assertThat(((Number) log.get("http_status")).intValue()).isEqualTo(200);
        assertThat(app().queryForObject("select request_id from custody.sign_request where id = ?", String.class, json(r).get("id").asString()))
            .isEqualTo(r.getResponse().getHeader("X-Request-Id"));
    }

    @Test
    void theCallLogKeepsTheCustomerReferenceEvenWhenTheCallFails() throws Exception {
        Signer g = signer();
        MvcResult ok = mvc.perform(sign(g, g.address(), digest("ref"), null, "ORD-7")).andExpect(status().isOk()).andReturn();
        assertThat(logOf(ok).get("reference")).isEqualTo("ORD-7");
        MvcResult bad = mvc.perform(sign(g, "0x" + "0".repeat(40), digest("ref2"), null, "ORD-8")).andReturn();
        assertError(bad, 404, "ADDRESS_NOT_FOUND");
        assertThat(logOf(bad).get("reference")).as("失敗的呼叫也記，對帳查得到").isEqualTo("ORD-8");
        MvcResult none = mvc.perform(signOk(g, digest("ref3"), null)).andReturn();
        assertThat(logOf(none).get("reference")).isNull();
    }

    @Test
    void sameKeyAndSameContentReplaysTheOriginalWithoutCallingHsmAgain() throws Exception {
        Signer g = signer();
        String hash = digest("idem");
        JsonNode first = json(mvc.perform(signOk(g, hash, "k1")).andExpect(status().isOk()).andReturn());
        JsonNode second = json(mvc.perform(signOk(g, hash, "k1")).andExpect(status().isOk()).andReturn());
        assertThat(hsm.signCalls.get()).isEqualTo(1);
        assertThat(second.get("replayed").asBoolean()).isTrue();
        assertThat(first.has("replayed")).isFalse();
        assertThat(second.get("id").asString()).isEqualTo(first.get("id").asString());
        assertThat(second.get("signature").get("hex").asString()).isEqualTo(first.get("signature").get("hex").asString());
        assertThat(count("select count(*) from custody.sign_request where institution_id = ?", g.seeded().institutionId())).isEqualTo(1);
    }

    @Test
    void sameKeyWithDifferentContentIsRejectedAs409() throws Exception {
        Signer g = signer();
        mvc.perform(signOk(g, digest("a"), "k2")).andExpect(status().isOk());
        assertError(mvc.perform(signOk(g, digest("b"), "k2")).andReturn(), 409, "IDEMPOTENCY_CONFLICT");
        assertThat(hsm.signCalls.get()).isEqualTo(1);
    }

    @Test
    void sameKeyOfAnotherInstitutionIsIndependent() throws Exception {
        Signer a = signer(), b = signer();
        JsonNode x = json(mvc.perform(signOk(a, digest("same"), "shared")).andExpect(status().isOk()).andReturn());
        JsonNode y = json(mvc.perform(signOk(b, digest("same"), "shared")).andExpect(status().isOk()).andReturn());
        assertThat(y.has("replayed")).isFalse();
        assertThat(y.get("id").asString()).isNotEqualTo(x.get("id").asString());
    }

    @Test
    void theCallLogKeepsOnlyTheFieldsTheSignEndpointUses() throws Exception {
        Signer g = signer();
        String body = "{\"address\":\"" + g.address() + "\",\"hash\":\"" + digest("log") + "\",\"reference\":\"ORD-7\","
            + "\"internalNote\":\"客戶多送的欄位\",\"nested\":{\"token\":\"secret-token\"}}";
        MvcResult r = mvc.perform(viaGateway(post("/v1/sign").contentType(MediaType.APPLICATION_JSON).content(body),
            g.seeded().secret(), g.seeded().fingerprint(), CLIENT_IP).header("Idempotency-Key", "k-log")).andExpect(status().isOk()).andReturn();
        String logged = (String) logOf(r).get("request_body");
        assertThat(logged).contains("\"address\"").contains("\"hash\"").contains("ORD-7").contains("k-log");
        assertThat(logged).doesNotContain("internalNote").doesNotContain("客戶多送的欄位").doesNotContain("nested").doesNotContain("secret-token");
    }

    @Test
    void idempotencyKeyIsLoggedOnlyForSign() throws Exception {
        Signer g = signer();
        for (String path : List.of("/v1/addresses", "/v1/api-keys", "/v1/ping")) {
            MvcResult r = mvc.perform(getAs(g, path).header("Idempotency-Key", "k-other")).andExpect(status().isOk()).andReturn();
            assertThat((String) logOf(r).get("request_body")).as(path).doesNotContain("Idempotency-Key").doesNotContain("k-other");
        }
        MvcResult revoke = mvc.perform(viaGateway(post("/v1/api-keys/not-a-key/revoke"), g.seeded().secret(), g.seeded().fingerprint(), CLIENT_IP)
            .header("Idempotency-Key", "k-other")).andReturn();
        assertThat((String) logOf(revoke).get("request_body")).as("撤銷（失敗也一樣）").doesNotContain("Idempotency-Key").doesNotContain("k-other");
        MvcResult sign = mvc.perform(sign(g, g.address(), digest("idem-log"), "k-sign", null)).andExpect(status().isOk()).andReturn();
        assertThat((String) logOf(sign).get("request_body")).contains("Idempotency-Key").contains("k-sign");
    }

    @Test
    void hsmDownReturns503AndTheSameKeySignsAfterRecovery() throws Exception {
        Signer g = signer();
        String hash = digest("recover");
        hsm.down = true;
        MvcResult failed = mvc.perform(signOk(g, hash, "k3")).andReturn();
        assertError(failed, 503, "HSM_UNAVAILABLE");
        assertThat(failed.getResponse().getHeader("Retry-After")).as("HSM 暫時無法服務要告訴客戶等幾秒").isEqualTo("5");
        assertThat(count("select count(*) from custody.sign_idempotency where institution_id = ?", g.seeded().institutionId())).isZero();
        assertThat(app().queryForMap("select status, error_code, idempotency_key from custody.sign_request where institution_id = ?", g.seeded().institutionId()))
            .containsEntry("status", "rejected").containsEntry("error_code", "HSM_UNAVAILABLE").containsEntry("idempotency_key", "k3");
        assertThat(((Number) logOf(failed).get("http_status")).intValue()).isEqualTo(503);

        hsm.down = false;
        JsonNode ok = json(mvc.perform(signOk(g, hash, "k3")).andExpect(status().isOk()).andReturn());
        assertThat(ok.get("status").asString()).isEqualTo("signed");
        assertThat(ok.has("replayed")).isFalse();
        assertThat(count("select count(*) from custody.sign_request where institution_id = ?", g.seeded().institutionId())).isEqualTo(2);
    }

    @Test
    void keyOlderThanSevenDaysCanBeUsedAgain() throws Exception {
        Signer g = signer();
        mvc.perform(signOk(g, digest("old"), "k4")).andExpect(status().isOk());
        clock.set(clock.instant().plus(Duration.ofDays(7)).plusSeconds(1));
        owner().update("update custody.sign_idempotency set created_at = ? where idempotency_key = 'k4'", at(clock.instant().minus(Duration.ofDays(7)).minusSeconds(1)));
        JsonNode again = json(mvc.perform(signOk(g, digest("new"), "k4")).andExpect(status().isOk()).andReturn());
        assertThat(again.has("replayed")).isFalse();
        assertThat(hsm.signCalls.get()).isEqualTo(2);
        assertThat(count("select count(*) from custody.sign_idempotency where idempotency_key = 'k4'")).isEqualTo(1);
    }

    @Test
    void keyJustInsideSevenDaysStillReplays() throws Exception {
        Signer g = signer();
        String hash = digest("edge");
        mvc.perform(signOk(g, hash, "k5")).andExpect(status().isOk());
        owner().update("update custody.sign_idempotency set created_at = ? where idempotency_key = 'k5'", at(clock.instant().minus(Duration.ofDays(7)).plusSeconds(60)));
        JsonNode again = json(mvc.perform(signOk(g, hash, "k5")).andExpect(status().isOk()).andReturn());
        assertThat(again.get("replayed").asBoolean()).isTrue();
    }

    @Test
    void secondRequestWithTheSameKeyWhileFirstIsSigningGets503ThenReplaysAfterwards() throws Exception {
        Signer g = signer();
        String hash = digest("race");
        CountDownLatch inHsm = new CountDownLatch(1), release = new CountDownLatch(1);
        hsm.beforeSign = () -> {
            inHsm.countDown();
            try {
                release.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<MvcResult> first = pool.submit(() -> mvc.perform(signOk(g, hash, "k6")).andReturn());
            assertThat(inHsm.await(20, TimeUnit.SECONDS)).isTrue();
            hsm.beforeSign = () -> {};
            MvcResult second = mvc.perform(signOk(g, hash, "k6")).andReturn();
            assertError(second, 503, "CONCURRENT_OPERATION");
            assertThat(second.getResponse().getHeader("Retry-After")).isNotNull();
            release.countDown();
            assertThat(first.get(20, TimeUnit.SECONDS).getResponse().getStatus()).isEqualTo(200);
            JsonNode third = json(mvc.perform(signOk(g, hash, "k6")).andExpect(status().isOk()).andReturn());
            assertThat(third.get("replayed").asBoolean()).isTrue();
            assertThat(hsm.signCalls.get()).isEqualTo(1);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void addressOfAnotherInstitutionIsNotFound() throws Exception {
        Signer a = signer(), b = signer();
        assertError(mvc.perform(sign(a, b.address(), digest("x"), null, null)).andReturn(), 404, "ADDRESS_NOT_FOUND");
        assertError(mvc.perform(sign(a, "0x" + "0".repeat(40), digest("x"), null, null)).andReturn(), 404, "ADDRESS_NOT_FOUND");
        assertThat(hsm.signCalls.get()).isZero();
    }

    @Test
    void addressThatDoesNotMatchItsRegisteredPublicKeyIsNotSigned() throws Exception {
        Signer g = signer();
        byte[] other = hsm.generateKey("KM-SIGN-" + hex(12));
        owner().update("update custody.signing_address set public_key = ? where address = ?", Secp256k1.toHex(other), g.address());
        assertError(mvc.perform(signOk(g, digest("mismatch"), null)).andReturn(), 500, "INTERNAL_ERROR");
        assertThat(hsm.signCalls.get()).as("地址與公鑰對不上就不送 HSM").isZero();
        assertThat(app().queryForMap("select status, error_code from custody.sign_request where institution_id = ?", g.seeded().institutionId()))
            .containsEntry("status", "rejected").containsEntry("error_code", "INTERNAL_ERROR");
    }

    @Test
    void malformedRegisteredPublicKeyIsNotSignedAndIsRecordedAsRejected() throws Exception {
        Signer g = signer();
        owner().update("update custody.signing_address set public_key = ? where address = ?", "0x04zz", g.address());
        assertError(mvc.perform(signOk(g, digest("malformed"), null)).andReturn(), 500, "INTERNAL_ERROR");
        assertThat(hsm.signCalls.get()).isZero();
        assertThat(app().queryForMap("select status, error_code from custody.sign_request where institution_id = ?", g.seeded().institutionId()))
            .containsEntry("status", "rejected").containsEntry("error_code", "INTERNAL_ERROR");
    }

    @Test
    void whenAllSigningSlotsAreTakenSignAsksTheCallerToRetry() throws Exception {
        Signer g = signer();
        int taken = signing.permits().drainPermits();
        try {
            MvcResult r = mvc.perform(signOk(g, digest("busy"), null)).andReturn();
            assertError(r, 429, "RATE_LIMITED");
            assertThat(r.getResponse().getHeader("Retry-After")).isEqualTo("1");
            assertThat(hsm.signCalls.get()).isZero();
        } finally {
            signing.permits().release(taken);
        }
        mvc.perform(signOk(g, digest("busy"), null)).andExpect(status().isOk());
    }

    @Test
    void retiredAddressReturns410() throws Exception {
        Signer g = signer();
        app().update("update custody.signing_address set retired_at = ? where address = ?", at(clock.instant()), g.address());
        assertError(mvc.perform(signOk(g, digest("r"), null)).andReturn(), 410, "ADDRESS_RETIRED");
        assertThat(hsm.signCalls.get()).isZero();
    }

    @Test
    void invalidInputsAreRejectedWith400() throws Exception {
        Signer g = signer();
        String ok = digest("v");
        for (MockHttpServletRequestBuilder b : List.of(
            sign(g, "0x123", ok, null, null),
            sign(g, g.address(), "0x1234", null, null),
            sign(g, g.address(), "0x" + "g".repeat(64), null, null),
            sign(g, g.address(), ok, null, "r".repeat(65)),
            signOk(g, ok, "k".repeat(129)))) {
            assertError(mvc.perform(b).andReturn(), 400, "INVALID_REQUEST");
        }
        MvcResult missing = mvc.perform(viaGateway(post("/v1/sign").contentType(MediaType.APPLICATION_JSON).content("{}"),
            g.seeded().secret(), g.seeded().fingerprint(), CLIENT_IP)).andReturn();
        assertError(missing, 400, "INVALID_REQUEST");
        assertThat(hsm.signCalls.get()).isZero();
    }

    @Test
    void aReferenceWithANulCharacterIsRejectedBeforeSigningAndStillLogged() throws Exception {
        Signer g = signer();
        String code = "ACT-7K3M-9QWE-2XRT-5BNV";
        for (String[] c : new String[][] {
            {"ORD\\u0000-7", "ORD␀-7"},
            {"\\u0000", "␀"},
            {"\\u0000" + code, "␀ACT-…"},
            {"r".repeat(50) + "\\u0000" + code, "r".repeat(50) + "␀ACT-…"}}) {   // 超過 64 字：先遮再截短，不會留下半組啟用碼
            MvcResult r = mvc.perform(sign(g, g.address(), digest("nul"), "k-nul", c[0])).andReturn();
            assertError(r, 400, "INVALID_REQUEST");
            assertThat(json(r).get("error").get("message").asString()).startsWith("reference ");
            Map<String, Object> log = logOf(r);
            assertThat(((Number) log.get("http_status")).intValue()).isEqualTo(400);
            assertThat(log.get("institution_id")).isEqualTo(g.seeded().institutionId());
            assertThat(log.get("reference")).isEqualTo(c[1]);
            assertThat((String) log.get("request_body")).contains("\"reference\":\"" + c[1] + "\"").doesNotContain("7K3M");
        }
        MvcResult r = mvc.perform(sign(g, g.address(), digest("nul"), "k-nul", "ORD\\u0000-7")).andReturn();
        assertThat(json(r).get("error").get("message").asString()).isEqualTo("reference 不可含 NUL 字元");
        assertThat(hsm.signCalls.get()).as("沒有進到簽名").isZero();
        assertThat(count("select count(*) from custody.sign_request where institution_id = ?", g.seeded().institutionId())).isZero();
        mvc.perform(sign(g, g.address(), digest("nul"), "k-nul", "ORD-7")).andExpect(status().isOk());   // 冪等代號沒有被占住
    }

    @Test
    void anIdempotencyKeyWithANulCharacterIsRejectedAndStillLogged() throws Exception {
        Signer g = signer();
        MvcResult r = mvc.perform(signOk(g, digest("nul-key"), "k\0-1")).andReturn();
        assertError(r, 400, "INVALID_REQUEST");
        assertThat(json(r).get("error").get("message").asString()).isEqualTo("Idempotency-Key 不可含 NUL 字元");
        assertThat((String) logOf(r).get("request_body")).contains("\"Idempotency-Key\":\"k␀-1\"");
        assertThat(hsm.signCalls.get()).isZero();
    }

    @Test
    void listFiltersWithANulCharacterAreRejectedAndStillLogged() throws Exception {
        Signer g = signer();
        for (String field : List.of("reference", "address")) {
            MvcResult r = mvc.perform(getAs(g, "/v1/sign-requests").param(field, "a\0b")).andReturn();
            assertError(r, 400, "INVALID_REQUEST");
            assertThat(json(r).get("error").get("message").asString()).isEqualTo(field + " 不可含 NUL 字元");
            assertThat(((Number) logOf(r).get("http_status")).intValue()).isEqualTo(400);
        }
    }

    @Test
    void listFiltersPagesAndOnlyShowsOwnRecords() throws Exception {
        Signer g = signer(), other = signer();
        mvc.perform(sign(g, g.address(), digest("1"), null, "ORD-1")).andExpect(status().isOk());
        mvc.perform(sign(g, g.address(), digest("2"), null, "ORD-2")).andExpect(status().isOk());
        hsm.down = true;
        mvc.perform(sign(g, g.address(), digest("3"), null, "ORD-3")).andExpect(status().isServiceUnavailable());
        hsm.down = false;
        mvc.perform(signOk(other, digest("o"), null)).andExpect(status().isOk());

        JsonNode all = json(mvc.perform(getAs(g, "/v1/sign-requests")).andExpect(status().isOk()).andReturn());
        assertThat(all.get("data")).hasSize(3);
        assertThat(all.get("page").get("total").asInt()).isEqualTo(3);
        assertThat(all.get("data").get(0).get("reference").asString()).isEqualTo("ORD-3");   // 新到舊
        assertThat(json(mvc.perform(getAs(g, "/v1/sign-requests?status=rejected")).andReturn()).get("data")).hasSize(1);
        assertThat(json(mvc.perform(getAs(g, "/v1/sign-requests?reference=ORD-2")).andReturn()).get("data")).hasSize(1);
        assertThat(json(mvc.perform(getAs(g, "/v1/sign-requests?address=" + g.address().toUpperCase().replace("0X", "0x"))).andReturn()).get("data")).hasSize(3);
        JsonNode paged = json(mvc.perform(getAs(g, "/v1/sign-requests?pageSize=2&page=2")).andReturn());
        assertThat(paged.get("data")).hasSize(1);
        assertThat(paged.get("page").get("total").asInt()).isEqualTo(3);
        assertThat(json(mvc.perform(getAs(g, "/v1/sign-requests?from=2099-01-01")).andReturn()).get("data")).isEmpty();
        assertThat(json(mvc.perform(getAs(g, "/v1/sign-requests?to=2000-01-01")).andReturn()).get("data")).isEmpty();
        // 簽名紀錄的時間是資料庫的真實時間，不受測試時鐘影響：用相對今天（台北）的日期，不要寫死
        java.time.LocalDate today = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Taipei"));
        assertThat(json(mvc.perform(getAs(g, "/v1/sign-requests?from=" + today.minusDays(1) + "&to=" + today.plusDays(1))).andReturn()).get("data")).hasSize(3);
        assertError(mvc.perform(getAs(g, "/v1/sign-requests?status=bogus")).andReturn(), 400, "INVALID_REQUEST");
        assertError(mvc.perform(getAs(g, "/v1/sign-requests?from=yesterday")).andReturn(), 400, "INVALID_REQUEST");
    }

    @Test
    void getReturnsOwnRecordAndTreatsOthersAsNotFound() throws Exception {
        Signer g = signer(), other = signer();
        JsonNode made = json(mvc.perform(sign(g, g.address(), digest("get"), "k7", "ORD-9")).andExpect(status().isOk()).andReturn());
        JsonNode got = json(mvc.perform(getAs(g, "/v1/sign-requests/" + made.get("id").asString())).andExpect(status().isOk()).andReturn());
        assertThat(got.get("signature").get("hex").asString()).isEqualTo(made.get("signature").get("hex").asString());
        assertThat(got.get("reference").asString()).isEqualTo("ORD-9");
        assertThat(got.get("idempotencyKey").asString()).isEqualTo("k7");
        assertError(mvc.perform(getAs(other, "/v1/sign-requests/" + made.get("id").asString())).andReturn(), 404, "SIGN_REQUEST_NOT_FOUND");
        assertError(mvc.perform(getAs(g, "/v1/sign-requests/sr_nope")).andReturn(), 404, "SIGN_REQUEST_NOT_FOUND");
    }
}
