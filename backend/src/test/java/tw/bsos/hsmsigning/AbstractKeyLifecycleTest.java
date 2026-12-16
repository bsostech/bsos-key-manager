package tw.bsos.hsmsigning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tw.bsos.hsmsigning.api.ActivationService;
import tw.bsos.hsmsigning.api.KeyHash;
import tw.bsos.hsmsigning.security.ActivationCodes;
import tw.bsos.hsmsigning.support.TestDb;

import org.springframework.beans.factory.annotation.Autowired;

@ExtendWith(OutputCaptureExtension.class)
abstract class AbstractKeyLifecycleTest extends ClientApiTestBase {
    static final JsonMapper JSON = JsonMapper.builder().build();
    static final String CODE = "ACT-7K3M-9QWE-2XRT-5BNV";

    @Autowired ActivationService activation;

    MockHttpServletRequestBuilder activate(Seeded s, String json) {
        return viaGateway(post("/v1/activate").contentType(MediaType.APPLICATION_JSON).content(json), null, s == null ? null : s.fingerprint(), CLIENT_IP);
    }

    static String body(String code, String taxId) {
        return "{\"activationCode\":\"" + code + "\",\"taxId\":\"" + taxId + "\"}";
    }

    JsonNode json(MvcResult r) throws Exception {
        return JSON.readTree(r.getResponse().getContentAsString());
    }

    Seeded pending() {
        Seeded s = seedWithoutKey();
        addActivationCode(s.institutionId(), CODE, "pending", clock.instant().minusSeconds(60));
        return s;
    }

    MockHttpServletRequestBuilder withKey(MockHttpServletRequestBuilder b, String secret, Seeded s) {
        return viaGateway(b, secret, s.fingerprint(), CLIENT_IP);
    }

    @Test
    void activationExchangesTheCodeForTheFirstKeyAndNeverStoresPlaintext() throws Exception {
        Seeded s = pending();
        MvcResult r = mvc.perform(activate(s, body(CODE, s.taxId()))).andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", "no-store")).andReturn();
        JsonNode out = json(r);
        String secret = out.get("secret").asString();
        assertThat(secret).startsWith("ak_live_");
        assertThat(out.get("customerCode").asString()).isEqualTo(s.code());
        assertThat(out.get("apiKey").get("status").asString()).isEqualTo("active");
        assertThat(out.get("apiKey").get("createdBy").asString()).isEqualTo("activation");

        Map<String, Object> key = app().queryForMap("select * from custody.api_key where institution_id = ?", s.institutionId());
        assertThat(key.get("key_hash")).isEqualTo(KeyHash.of(secret));
        key.values().forEach(v -> assertThat(String.valueOf(v)).as("API Key 明文不在資料庫").doesNotContain(secret));
        Map<String, Object> act = app().queryForMap("select * from custody.activation_code where institution_id = ?", s.institutionId());
        assertThat(act.get("status")).isEqualTo("activated");
        assertThat(act.get("api_key_id")).isEqualTo(key.get("id"));
        assertThat(act.get("activated_ip")).isEqualTo(CLIENT_IP);
        act.values().forEach(v -> assertThat(String.valueOf(v)).as("啟用碼明文不在資料庫").doesNotContain(CODE));

        Map<String, Object> log = logOf(r);
        assertThat(log.get("institution_id")).isEqualTo(s.institutionId());
        assertThat(log.get("api_key_id")).isEqualTo(key.get("id"));
        assertThat(log.get("endpoint")).isEqualTo("POST /v1/activate");
        assertThat((String) log.get("request_body")).contains(ActivationCodes.hint(CODE), s.taxId()).doesNotContain(CODE);
        assertThat((String) log.get("response_body")).doesNotContain(secret).contains("不留存");
        assertThat(app().queryForObject("select count(*) from custody.call_log where request_body like ? or response_body like ?", Integer.class,
            "%" + secret + "%", "%" + secret + "%")).isZero();

        mvc.perform(viaGateway(get("/v1/ping"), secret, s.fingerprint(), CLIENT_IP)).andExpect(status().isOk());
    }

    @Test
    void wrongCodeWrongTaxIdAndOtherCustomersCodeLookIdentical() throws Exception {
        Seeded s = pending();
        Seeded other = pending();
        addActivationCode(other.institutionId(), "ACT-ZZZZ-YYYY-XXXX-WWWW", "pending", clock.instant().minusSeconds(60));

        MvcResult unknown = mvc.perform(activate(s, body("ACT-AAAA-AAAA-AAAA-AAAA", s.taxId()))).andReturn();
        MvcResult wrongTax = mvc.perform(activate(s, body(CODE, newTaxId()))).andReturn();
        MvcResult othersCode = mvc.perform(activate(s, body("ACT-ZZZZ-YYYY-XXXX-WWWW", s.taxId()))).andReturn();
        for (MvcResult r : List.of(unknown, wrongTax, othersCode)) {
            assertError(r, 400, "INVALID_ACTIVATION_CODE");
            assertThat(logOf(r).get("institution_id")).as("憑證對得上就記在這家客戶名下").isEqualTo(s.institutionId());
        }
        assertThat(json(unknown).get("error").get("message")).isEqualTo(json(wrongTax).get("error").get("message"));
        assertThat(json(unknown).get("error").get("message")).isEqualTo(json(othersCode).get("error").get("message"));
        assertThat(app().queryForObject("select count(*) from custody.api_key where institution_id = ?", Integer.class, s.institutionId())).isZero();
    }

    @Test
    void usedExpiredAndSupersededCodesAreRejectedWithTheirOwnErrors() throws Exception {
        Seeded s = seedWithoutKey();
        addActivationCode(s.institutionId(), "ACT-USED-USED-USED-USED", "activated", clock.instant().minusSeconds(3600));
        assertError(mvc.perform(activate(s, body("ACT-USED-USED-USED-USED", s.taxId()))).andReturn(), 409, "ACTIVATION_CODE_USED");

        Seeded e = seedWithoutKey();
        addActivationCode(e.institutionId(), CODE, "pending", clock.instant().minusSeconds(73 * 3600L));
        assertError(mvc.perform(activate(e, body(CODE, e.taxId()))).andReturn(), 409, "ACTIVATION_CODE_EXPIRED");

        Seeded old = seedWithoutKey();
        addActivationCode(old.institutionId(), "ACT-OLD0-OLD0-OLD0-OLD0", "superseded", clock.instant().minusSeconds(3600));
        assertError(mvc.perform(activate(old, body("ACT-OLD0-OLD0-OLD0-OLD0", old.taxId()))).andReturn(), 400, "INVALID_ACTIVATION_CODE");

        // 72 小時整以內還能用
        Seeded edge = seedWithoutKey();
        addActivationCode(edge.institutionId(), CODE, "pending", clock.instant().minusSeconds(72 * 3600L - 5));
        mvc.perform(activate(edge, body(CODE, edge.taxId()))).andExpect(status().isOk());
    }

    @Test
    void activationNeedsTheRegisteredCertificateAndChecksAreDoneBeforeTheSlowHash() throws Exception {
        Seeded s = pending();
        long before = hasher.verifications();

        MvcResult none = mvc.perform(activate(null, body(CODE, s.taxId()))).andReturn();
        assertError(none, 403, "CLIENT_CERT_REQUIRED");
        assertThat(logOf(none).get("institution_id")).isNull();

        MvcResult unknown = mvc.perform(viaGateway(post("/v1/activate").contentType(MediaType.APPLICATION_JSON).content(body(CODE, s.taxId())), null, hex(64).toUpperCase(), CLIENT_IP)).andReturn();
        assertError(unknown, 403, "CLIENT_CERT_MISMATCH");
        assertThat(logOf(unknown).get("institution_id")).isNull();

        // 沒帶共用祕密的直連：憑證標頭不可信，視為沒有憑證
        MvcResult direct = mvc.perform(post("/v1/activate").contentType(MediaType.APPLICATION_JSON).content(body(CODE, s.taxId()))
            .header("client_cert_sha256_fingerprint", s.fingerprint())).andReturn();
        assertError(direct, 403, "CLIENT_CERT_REQUIRED");

        app().update("insert into custody.institution_ip_allowlist (institution_id, cidr) values (?, '198.51.100.0/24')", s.institutionId());
        MvcResult ip = mvc.perform(activate(s, body(CODE, s.taxId()))).andReturn();
        assertError(ip, 403, "FORBIDDEN_IP");
        assertThat(logOf(ip).get("institution_id")).isEqualTo(s.institutionId());
        app().update("delete from custody.institution_ip_allowlist where institution_id = ?", s.institutionId());

        app().update("update custody.institution set status = 'suspended', suspended_at = ?, suspended_by = 'admin' where id = ?", at(clock.instant()), s.institutionId());
        assertError(mvc.perform(activate(s, body(CODE, s.taxId()))).andReturn(), 403, "INSTITUTION_SUSPENDED");

        assertThat(hasher.verifications()).as("這些都在慢雜湊之前被擋下").isEqualTo(before);
        Seeded taxMismatch = pending();
        assertError(mvc.perform(activate(taxMismatch, body(CODE, newTaxId()))).andReturn(), 400, "INVALID_ACTIVATION_CODE");
        assertThat(hasher.verifications()).as("統一編號不符也在慢雜湊之前").isEqualTo(before);
    }

    @Test
    void aPastRegisteredExpiryDateStillActivates() throws Exception {
        Seeded s = pending();
        // 閘道只轉指紋：效期由閘道負責，後台登記的到期日只管到期標示與提醒信
        app().update("update custody.institution set cert_expires_at = ? where id = ?", at(clock.instant().minusSeconds(60)), s.institutionId());
        String secret = json(mvc.perform(activate(s, body(CODE, s.taxId()))).andExpect(status().isOk()).andReturn()).get("secret").asString();
        mvc.perform(viaGateway(get("/v1/ping"), secret, s.fingerprint(), CLIENT_IP)).andExpect(status().isOk());
    }

    @Test
    void malformedRequestsAreBadRequests() throws Exception {
        Seeded s = pending();
        assertError(mvc.perform(activate(s, "{")).andReturn(), 400, "INVALID_JSON");
        assertError(mvc.perform(activate(s, "[]")).andReturn(), 400, "INVALID_REQUEST");
        assertError(mvc.perform(activate(s, "{\"taxId\":\"" + s.taxId() + "\"}")).andReturn(), 400, "INVALID_REQUEST");
        assertError(mvc.perform(activate(s, "{\"activationCode\":123,\"taxId\":\"" + s.taxId() + "\"}")).andReturn(), 400, "INVALID_REQUEST");
        assertError(mvc.perform(activate(s, body("A".repeat(41), s.taxId()))).andReturn(), 400, "INVALID_REQUEST");
        assertError(mvc.perform(viaGateway(post("/v1/activate"), null, s.fingerprint(), CLIENT_IP)).andReturn(), 400, "INVALID_REQUEST");
    }

    @Test
    void whenAllSlowHashSlotsAreTakenActivationAsksTheCallerToRetry() throws Exception {
        Seeded s = pending();
        int taken = activation.permits().drainPermits();
        try {
            MvcResult r = mvc.perform(activate(s, body(CODE, s.taxId()))).andReturn();
            assertError(r, 429, "RATE_LIMITED");
            assertThat(r.getResponse().getHeader("Retry-After")).isEqualTo("2");
            assertThat(r.getResponse().getHeader("X-RateLimit-Remaining")).isNull();
        } finally {
            activation.permits().release(taken);
        }
        mvc.perform(activate(s, body(CODE, s.taxId()))).andExpect(status().isOk());   // 名額還回去之後同一個碼可以重試
    }

    @Test
    void theSameCodeUsedTwiceAtTheSameTimeProducesExactlyOneKey() throws Exception {
        Seeded s = pending();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Integer>> results = List.of(
            pool.submit(() -> { go.await(); return mvc.perform(activate(s, body(CODE, s.taxId()))).andReturn().getResponse().getStatus(); }),
            pool.submit(() -> { go.await(); return mvc.perform(activate(s, body(CODE, s.taxId()))).andReturn().getResponse().getStatus(); }));
        go.countDown();
        List<Integer> statuses = List.of(results.get(0).get(), results.get(1).get());
        pool.shutdown();
        assertThat(statuses).containsExactlyInAnyOrder(200, 409);
        assertThat(app().queryForObject("select count(*) from custody.api_key where institution_id = ?", Integer.class, s.institutionId())).isEqualTo(1);
    }

    @Test
    void whenTheInstitutionRowIsLockedActivationAnswersBusyAndCanBeRetried() throws Exception {
        Seeded s = pending();
        try (Connection c = db().dataSource(TestDb.APP).getConnection()) {
            holdInstitutionLock(c, s.institutionId());
            MvcResult r = mvc.perform(activate(s, body(CODE, s.taxId()))).andReturn();
            assertError(r, 503, "CONCURRENT_OPERATION");
            assertThat(r.getResponse().getHeader("Retry-After")).isEqualTo("5");
            assertThat(logOf(r).get("institution_id")).isEqualTo(s.institutionId());
            c.rollback();
        }
        mvc.perform(activate(s, body(CODE, s.taxId()))).andExpect(status().isOk());
    }

    void holdInstitutionLock(Connection c, String institutionId) throws Exception {
        c.setAutoCommit(false);
        try (Statement st = c.createStatement()) {
            st.execute(db().isSqlServer()
                ? "select id from custody.institution with (updlock, holdlock, rowlock) where id = '" + institutionId + "'"
                : "select id from custody.institution where id = '" + institutionId + "' for update");
        }
    }

    MockHttpServletRequestBuilder rotate(Seeded s, String secret, String json) {
        MockHttpServletRequestBuilder b = post("/v1/api-keys/rotate").contentType(MediaType.APPLICATION_JSON);
        if (json != null) b.content(json);
        return withKey(b, secret, s);
    }

    MockHttpServletRequestBuilder revoke(Seeded s, String secret, String keyId) {
        return withKey(post("/v1/api-keys/" + keyId + "/revoke"), secret, s);
    }

    @Test
    void activationRollsBackWhenTheCallLogCannotBeWritten() throws Exception {
        Seeded s = pending();
        withoutCallLog(() -> {
            MvcResult r = mvc.perform(activate(s, body(CODE, s.taxId()))).andReturn();
            assertThat(r.getResponse().getStatus()).isEqualTo(500);
            assertThat(r.getResponse().getContentAsString()).doesNotContain("ak_live_");
        });
        assertThat(app().queryForObject("select count(*) from custody.api_key where institution_id = ?", Integer.class, s.institutionId())).isZero();
        assertThat(app().queryForObject("select status from custody.activation_code where institution_id = ?", String.class, s.institutionId())).isEqualTo("pending");
        mvc.perform(activate(s, body(CODE, s.taxId()))).andExpect(status().isOk());   // 同一個啟用碼可以重試
    }

    @Test
    void rotationRollsBackWhenTheCallLogCannotBeWritten() throws Exception {
        Seeded s = seed();
        withoutCallLog(() -> assertThat(mvc.perform(rotate(s, s.secret(), "{\"graceHours\":0}")).andReturn().getResponse().getStatus()).isEqualTo(500));
        assertThat(app().queryForObject("select count(*) from custody.api_key where institution_id = ?", Integer.class, s.institutionId())).isEqualTo(1);
        assertThat(app().queryForObject("select status from custody.api_key where id = ?", String.class, s.keyId())).as("舊 Key 沒有被撤銷").isEqualTo("active");
        mvc.perform(rotate(s, s.secret(), "{\"graceHours\":0}")).andExpect(status().isOk());
    }

    @Test
    void revocationRollsBackWhenTheCallLogCannotBeWritten() throws Exception {
        Seeded a = seed();
        Seeded b = addKey(a, "active");
        withoutCallLog(() -> assertThat(mvc.perform(revoke(a, a.secret(), b.keyId())).andReturn().getResponse().getStatus()).isEqualTo(500));
        assertThat(app().queryForObject("select status from custody.api_key where id = ?", String.class, b.keyId())).isEqualTo("active");
        mvc.perform(revoke(a, a.secret(), b.keyId())).andExpect(status().isOk());
    }

    @Test
    void successfulStateChangesLeaveExactlyOneCallLog() throws Exception {
        Seeded s = pending();
        MvcResult activated = mvc.perform(activate(s, body(CODE, s.taxId()))).andExpect(status().isOk()).andReturn();
        String secret = json(activated).get("secret").asString();
        MvcResult rotated = mvc.perform(rotate(s, secret, null)).andExpect(status().isOk()).andReturn();
        for (MvcResult r : List.of(activated, rotated)) {
            assertThat(app().queryForObject("select count(*) from custody.call_log where request_id = ?", Integer.class, r.getResponse().getHeader("X-Request-Id"))).isEqualTo(1);
        }
        assertThat(app().queryForObject("select count(*) from custody.call_log where institution_id = ?", Integer.class, s.institutionId())).isEqualTo(2);
    }

    @Test
    void theRotateCallLogKeepsOnlyGraceHours() throws Exception {
        Seeded s = pending();
        String secret = json(mvc.perform(activate(s, body(CODE, s.taxId()))).andExpect(status().isOk()).andReturn()).get("secret").asString();
        MvcResult rotated = mvc.perform(rotate(s, secret, "{\"graceHours\":12,\"extra\":\"客戶多送的欄位\"}")).andExpect(status().isOk()).andReturn();
        String logged = (String) logOf(rotated).get("request_body");
        assertThat(logged).contains("\"graceHours\"").contains("12").doesNotContain("extra").doesNotContain("客戶多送的欄位");
    }

    @Test
    void applicationLogsNeverContainKeysOrActivationCodes(CapturedOutput output) throws Exception {
        String wrongCode = "ACT-AAAA-AAAA-AAAA-AAAA";
        Seeded s = pending();

        mvc.perform(activate(s, body(wrongCode, s.taxId()))).andExpect(status().isBadRequest());
        String first = json(mvc.perform(activate(s, body(CODE, s.taxId()))).andExpect(status().isOk()).andReturn()).get("secret").asString();
        mvc.perform(activate(s, body(CODE, s.taxId()))).andExpect(status().isConflict());   // 已用過

        String second = json(mvc.perform(rotate(s, first, null)).andExpect(status().isOk()).andReturn()).get("secret").asString();
        mvc.perform(rotate(s, first, null)).andExpect(status().isConflict());
        mvc.perform(rotate(s, second, "{\"graceHours\":-1}")).andExpect(status().isBadRequest());

        mvc.perform(revoke(s, second, app().queryForObject("select id from custody.api_key where institution_id = ? and status = 'grace'", String.class, s.institutionId())))
            .andExpect(status().isOk());
        mvc.perform(revoke(s, second, "key_nothere")).andExpect(status().isNotFound());

        // 紀錄寫不進去的路徑會把例外寫進日誌：例外訊息也不能帶出祕密
        withoutCallLog(() -> {
            mvc.perform(rotate(s, second, null)).andExpect(status().isInternalServerError());
            mvc.perform(activate(s, body(wrongCode, s.taxId()))).andExpect(status().isInternalServerError());
        });

        // 確認真的有攔到日誌，下面「沒有出現」才有意義
        assertThat(output.getAll()).contains("呼叫紀錄寫入失敗");
        for (String secret : List.of(first, second, CODE, wrongCode, KeyHash.of(first), KeyHash.of(second))) {
            assertThat(output.getAll()).as("日誌不含 " + secret.substring(0, 8) + "…").doesNotContain(secret);
        }
    }

    @Test
    void revokeAndListIgnoreAnyBodyTheyAreSent() throws Exception {
        Seeded s = seed();
        assertError(mvc.perform(revoke(s, s.secret(), s.keyId()).content("{not json").contentType(MediaType.APPLICATION_JSON)).andReturn(), 409, "LAST_KEY_CANNOT_REVOKE");
        mvc.perform(withKey(get("/v1/api-keys"), s.secret(), s).content("{not json").contentType(MediaType.APPLICATION_JSON)).andExpect(status().isOk());
    }

    @Test
    void listShowsTheCustomersKeysAndMarksTheOneInUse() throws Exception {
        Seeded s = seed();
        JsonNode data = json(mvc.perform(withKey(get("/v1/api-keys"), s.secret(), s)).andExpect(status().isOk()).andReturn()).get("data");
        assertThat(data).hasSize(1);
        assertThat(data.get(0).get("id").asString()).isEqualTo(s.keyId());
        assertThat(data.get(0).get("current").asBoolean()).isTrue();
        assertThat(data.get(0).get("hint").asString()).isEqualTo(s.hint());
        assertThat(data.get(0).toString()).as("列表不含雜湊或明文").doesNotContain(s.secret()).doesNotContain(KeyHash.of(s.secret()));

        Seeded other = seed();   // 別的客戶的 Key 不會出現
        assertThat(json(mvc.perform(withKey(get("/v1/api-keys"), other.secret(), other)).andReturn()).get("data")).hasSize(1);
    }

    @Test
    void rotationGivesANewKeyAndTheOldOneKeepsWorkingDuringGrace() throws Exception {
        Seeded s = seed();
        MvcResult r = mvc.perform(rotate(s, s.secret(), "{\"graceHours\":24}")).andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", "no-store")).andReturn();
        JsonNode out = json(r);
        String newSecret = out.get("secret").asString();
        assertThat(newSecret).startsWith("ak_live_").isNotEqualTo(s.secret());
        assertThat(out.get("apiKey").get("status").asString()).isEqualTo("active");
        assertThat(out.get("previous").get("id").asString()).isEqualTo(s.keyId());
        assertThat(out.get("previous").get("status").asString()).isEqualTo("grace");
        assertThat(out.get("previous").get("graceUntil").asString()).isEqualTo(clock.instant().plusSeconds(24 * 3600L).toString());

        mvc.perform(viaGateway(get("/v1/ping"), s.secret(), s.fingerprint(), CLIENT_IP)).andExpect(status().isOk());
        mvc.perform(viaGateway(get("/v1/ping"), newSecret, s.fingerprint(), CLIENT_IP)).andExpect(status().isOk());

        assertThat(app().queryForObject("select count(*) from custody.api_key where key_hash = ?", Integer.class, KeyHash.of(newSecret))).isEqualTo(1);
        assertThat(app().queryForObject("select count(*) from custody.call_log where request_body like ? or response_body like ?", Integer.class,
            "%" + newSecret + "%", "%" + newSecret + "%")).isZero();
        assertThat((String) logOf(r).get("response_body")).contains("不留存");
        assertThat(app().queryForObject("select count(*) from custody.api_key where hint = ?", Integer.class, out.get("apiKey").get("hint").asString())).isEqualTo(1);
    }

    @Test
    void rotatingTwiceRevokesTheEarlierGraceKeyAtOnce() throws Exception {
        Seeded s = seed();
        String second = json(mvc.perform(rotate(s, s.secret(), null)).andExpect(status().isOk()).andReturn()).get("secret").asString();
        String third = json(mvc.perform(rotate(s, second, "{\"graceHours\":6}")).andExpect(status().isOk()).andReturn()).get("secret").asString();

        assertError(mvc.perform(viaGateway(get("/v1/ping"), s.secret(), s.fingerprint(), CLIENT_IP)).andReturn(), 401, "KEY_REVOKED");
        assertThat(app().queryForObject("select revoked_by from custody.api_key where id = ?", String.class, s.keyId())).isEqualTo("system");
        mvc.perform(viaGateway(get("/v1/ping"), second, s.fingerprint(), CLIENT_IP)).andExpect(status().isOk());
        mvc.perform(viaGateway(get("/v1/ping"), third, s.fingerprint(), CLIENT_IP)).andExpect(status().isOk());
        assertThat(app().queryForObject("select count(*) from custody.api_key where institution_id = ? and status <> 'revoked'", Integer.class, s.institutionId())).isEqualTo(2);
    }

    @Test
    void rotationWithZeroGraceRevokesTheOldKeyImmediately() throws Exception {
        Seeded s = seed();
        JsonNode out = json(mvc.perform(rotate(s, s.secret(), "{\"graceHours\":0}")).andExpect(status().isOk()).andReturn());
        assertThat(out.get("previous").get("status").asString()).isEqualTo("revoked");
        assertError(mvc.perform(viaGateway(get("/v1/ping"), s.secret(), s.fingerprint(), CLIENT_IP)).andReturn(), 401, "KEY_REVOKED");
    }

    @Test
    void graceHoursMustBeAnIntegerFromZeroTo168() throws Exception {
        Seeded s = seed();
        for (String bad : List.of("-1", "169", "\"x\"", "1.5", "true")) {
            assertError(mvc.perform(rotate(s, s.secret(), "{\"graceHours\":" + bad + "}")).andReturn(), 400, "INVALID_REQUEST");
        }
        assertError(mvc.perform(rotate(s, s.secret(), "{")).andReturn(), 400, "INVALID_JSON");
        mvc.perform(rotate(s, s.secret(), "{\"graceHours\":168}")).andExpect(status().isOk());
        assertThat(app().queryForObject("select count(*) from custody.api_key where institution_id = ?", Integer.class, s.institutionId())).as("錯誤的請求沒有產生新的 Key").isEqualTo(2);
    }

    @Test
    void aKeyInGraceCannotRotate() throws Exception {
        Seeded s = seed();
        mvc.perform(rotate(s, s.secret(), null)).andExpect(status().isOk());
        assertError(mvc.perform(rotate(s, s.secret(), null)).andReturn(), 409, "KEY_NOT_ACTIVE");
    }

    @Test
    void theGraceKeyStopsWorkingWhenItsGracePeriodEnds() throws Exception {
        Seeded s = seed();
        String fresh = json(mvc.perform(rotate(s, s.secret(), "{\"graceHours\":2}")).andReturn()).get("secret").asString();
        mvc.perform(viaGateway(get("/v1/ping"), s.secret(), s.fingerprint(), CLIENT_IP)).andExpect(status().isOk());

        clock.set(clock.instant().plusSeconds(2 * 3600L + 1));
        assertError(mvc.perform(viaGateway(get("/v1/ping"), s.secret(), s.fingerprint(), CLIENT_IP)).andReturn(), 401, "KEY_EXPIRED");
        JsonNode data = json(mvc.perform(withKey(get("/v1/api-keys"), fresh, s)).andReturn()).get("data");
        for (JsonNode k : data) {
            if (k.get("id").asString().equals(s.keyId())) assertThat(k.get("status").asString()).as("寬限期過了顯示為已撤銷").isEqualTo("revoked");
        }
    }

    @Test
    void theOnlyUsableKeyCannotBeRevokedAndOtherRevokesFollowTheRules() throws Exception {
        Seeded s = seed();
        assertError(mvc.perform(revoke(s, s.secret(), s.keyId())).andReturn(), 409, "LAST_KEY_CANNOT_REVOKE");
        assertError(mvc.perform(revoke(s, s.secret(), "key_nothere")).andReturn(), 404, "KEY_NOT_FOUND");
        Seeded other = seed();
        assertError(mvc.perform(revoke(s, s.secret(), other.keyId())).andReturn(), 404, "KEY_NOT_FOUND");   // 別的客戶的 Key 看不到
        assertThat(app().queryForObject("select status from custody.api_key where id = ?", String.class, other.keyId())).isEqualTo("active");

        String fresh = json(mvc.perform(rotate(s, s.secret(), null)).andReturn()).get("secret").asString();
        JsonNode revoked = json(mvc.perform(revoke(s, fresh, s.keyId())).andExpect(status().isOk()).andReturn());   // 撤銷寬限中的舊 Key
        assertThat(revoked.get("status").asString()).isEqualTo("revoked");
        assertThat(revoked.get("id").asString()).isEqualTo(s.keyId());
        assertError(mvc.perform(revoke(s, fresh, s.keyId())).andReturn(), 409, "KEY_ALREADY_REVOKED");
        String freshId = app().queryForObject("select id from custody.api_key where institution_id = ? and status = 'active'", String.class, s.institutionId());
        assertError(mvc.perform(revoke(s, fresh, freshId)).andReturn(), 409, "LAST_KEY_CANNOT_REVOKE");
    }

    @Test
    void rotatingLeavesAKeyWhoseGraceAlreadyEndedAsItWas() throws Exception {
        Seeded s = seed();
        Seeded old = addKey(s, "grace-expired");
        mvc.perform(rotate(s, s.secret(), null)).andExpect(status().isOk());
        assertThat(app().queryForObject("select status from custody.api_key where id = ?", String.class, old.keyId())).as("資料列不動").isEqualTo("grace");
        assertThat(app().queryForObject("select revoked_at from custody.api_key where id = ?", java.sql.Timestamp.class, old.keyId())).as("撤銷時間維持寬限到期那一刻，不改成輪替的時間").isNull();
    }

    @Test
    void aKeyWhoseGracePeriodEndedIsAlreadyRevoked() throws Exception {
        Seeded s = seed();
        Seeded old = addKey(s, "grace-expired");
        assertError(mvc.perform(revoke(s, s.secret(), old.keyId())).andReturn(), 409, "KEY_ALREADY_REVOKED");
        assertThat(app().queryForObject("select revoked_at from custody.api_key where id = ?", java.sql.Timestamp.class, old.keyId())).as("撤銷時間不被改掉").isNull();
    }

    @Test
    void refusingToRevokeTheOnlyActiveKeySaysWhyWhenAnotherIsStillInGrace() throws Exception {
        String withGrace = "不能撤銷唯一使用中的 API Key；寬限中的不算，請先輪替再撤銷";
        String plain = "不能撤銷唯一可用的 API Key";

        Seeded s = seed();
        assertThat(revokeRefusal(s, s.secret(), s.keyId())).as("只有一把").isEqualTo(plain);

        String fresh = json(mvc.perform(rotate(s, s.secret(), "{\"graceHours\":2}")).andReturn()).get("secret").asString();
        String freshId = app().queryForObject("select id from custody.api_key where institution_id = ? and status = 'active'", String.class, s.institutionId());
        assertThat(revokeRefusal(s, fresh, freshId)).as("另一把還在寬限期內").isEqualTo(withGrace);
        assertThat(revokeRefusal(s, s.secret(), freshId)).as("用寬限中的那把來撤銷使用中的也一樣").isEqualTo(withGrace);

        clock.set(clock.instant().plusSeconds(2 * 3600L + 1));
        assertThat(revokeRefusal(s, fresh, freshId)).as("寬限期過了，清單上那把已是撤銷").isEqualTo(plain);

        // 管理員撤銷了使用中的那把，客戶只剩寬限中的一把：撤銷的不是使用中的，也沒辦法輪替
        Seeded t = seed();
        mvc.perform(rotate(t, t.secret(), null)).andExpect(status().isOk());
        app().update("update custody.api_key set status = 'revoked', revoked_at = ?, revoked_by = 'admin' where institution_id = ? and status = 'active'", at(clock.instant()), t.institutionId());
        assertThat(revokeRefusal(t, t.secret(), t.keyId())).as("只剩寬限中的一把").isEqualTo(plain);
    }

    private String revokeRefusal(Seeded s, String secret, String keyId) throws Exception {
        MvcResult r = mvc.perform(revoke(s, secret, keyId)).andReturn();
        assertError(r, 409, "LAST_KEY_CANNOT_REVOKE");
        return json(r).get("error").get("message").asString();
    }

    @Test
    void twoKeysRevokingEachOtherAtTheSameTimeLeaveOneUsable() throws Exception {
        Seeded a = seed();
        Seeded b = addKey(a, "active");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch go = new CountDownLatch(1);
        Future<Integer> aRevokesB = pool.submit(() -> { go.await(); return mvc.perform(revoke(a, a.secret(), b.keyId())).andReturn().getResponse().getStatus(); });
        Future<Integer> bRevokesA = pool.submit(() -> { go.await(); return mvc.perform(revoke(b, b.secret(), a.keyId())).andReturn().getResponse().getStatus(); });
        go.countDown();
        List<Integer> statuses = List.of(aRevokesB.get(), bRevokesA.get());
        pool.shutdown();
        assertThat(statuses.stream().filter(x -> x == 200).count()).as(statuses.toString()).isEqualTo(1);
        assertThat(statuses.stream().filter(x -> x != 200)).allMatch(x -> x == 409 || x == 401);
        assertThat(app().queryForObject("select count(*) from custody.api_key where institution_id = ? and status = 'active'", Integer.class, a.institutionId())).isEqualTo(1);
    }

    @Test
    void whenTheInstitutionRowIsLockedRotationAnswersBusy() throws Exception {
        Seeded s = seed();
        try (Connection c = db().dataSource(TestDb.APP).getConnection()) {
            holdInstitutionLock(c, s.institutionId());
            MvcResult r = mvc.perform(rotate(s, s.secret(), null)).andReturn();
            assertError(r, 503, "CONCURRENT_OPERATION");
            assertThat(r.getResponse().getHeader("Retry-After")).isEqualTo("5");
            c.rollback();
        }
        assertThat(app().queryForObject("select count(*) from custody.api_key where institution_id = ?", Integer.class, s.institutionId())).as("逾時沒有留下半套結果").isEqualTo(1);
        mvc.perform(rotate(s, s.secret(), null)).andExpect(status().isOk());
    }

    @Test
    void aRotationThatPassedAuthenticationBeforeTheFreezeIssuesNoKey() throws Exception {
        Seeded s = seed();
        MvcResult r = suspendedWhileWaitingForTheLock(s, "institution", () -> mvc.perform(rotate(s, s.secret(), "{\"graceHours\":0}")).andReturn());
        assertError(r, 403, "INSTITUTION_SUSPENDED");
        assertThat(logOf(r).get("institution_id")).isEqualTo(s.institutionId());
        assertThat(app().queryForList("select status from custody.api_key where institution_id = ?", String.class, s.institutionId()))
            .as("沒有新的 Key，舊 Key 沒被撤銷").containsExactly("active");
    }

    /** 管理員停用的恢復預設保留 Key：停用之後才發出的 Key 會直接留下來，所以這邊也要擋。 */
    @Test
    void aRotationThatPassedAuthenticationBeforeAnAdminSuspendIssuesNoKey() throws Exception {
        Seeded s = seed();
        MvcResult r = suspendedWhileWaitingForTheLock(s, "admin", () -> mvc.perform(rotate(s, s.secret(), "{\"graceHours\":0}")).andReturn());
        assertError(r, 403, "INSTITUTION_SUSPENDED");
        assertThat(app().queryForList("select status from custody.api_key where institution_id = ?", String.class, s.institutionId()))
            .as("沒有新的 Key，舊 Key 沒被撤銷").containsExactly("active");
    }

    @Test
    void aRevocationThatPassedAuthenticationBeforeTheFreezeChangesNoKey() throws Exception {
        Seeded s = seed();
        String fresh = json(mvc.perform(rotate(s, s.secret(), "{\"graceHours\":2}")).andExpect(status().isOk()).andReturn()).get("secret").asString();
        MvcResult r = suspendedWhileWaitingForTheLock(s, "institution", () -> mvc.perform(revoke(s, fresh, s.keyId())).andReturn());
        assertError(r, 403, "INSTITUTION_SUSPENDED");
        assertThat(logOf(r).get("institution_id")).isEqualTo(s.institutionId());
        assertThat(app().queryForObject("select status from custody.api_key where id = ?", String.class, s.keyId())).isEqualTo("grace");
    }

    /**
     * 請求通過認證之後、拿到客戶列鎖之前，客戶被凍結：先占住客戶列鎖，等請求確實在等這把鎖，
     * 再把客戶改成凍結並提交、放開鎖（客戶自助凍結與管理員停用都拿同一把鎖）。suspendedBy 是 institution 或 admin。
     */
    MvcResult suspendedWhileWaitingForTheLock(Seeded s, String suspendedBy, Callable<MvcResult> request) throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        SingleConnectionDataSource admin = db().adminDataSource();
        try (Connection c = db().dataSource(TestDb.APP).getConnection()) {
            holdInstitutionLock(c, s.institutionId());
            Future<MvcResult> pending = pool.submit(request);
            while (db().appSessionsWaitingForLock(admin) == 0) {
                assertThat(pending.isDone()).as("請求沒有等鎖就結束了").isFalse();
                Thread.sleep(5);
            }
            try (PreparedStatement ps = c.prepareStatement(
                "update custody.institution set status = 'suspended', suspended_at = current_timestamp, suspended_by = ?, suspend_reason = ? where id = ?")) {
                ps.setString(1, suspendedBy);
                ps.setString(2, suspendedBy.equals("institution") ? "客戶自助凍結" : "合約暫停");
                ps.setString(3, s.institutionId());
                ps.executeUpdate();
            }
            c.commit();
            return pending.get();
        } finally {
            admin.destroy();
            pool.shutdown();
        }
    }

    @Test
    void activationMakesAMailWithTheSourceIpAndTheKeyHintAndAFailedActivationMakesNone() throws Exception {
        Seeded s = pending();
        mvc.perform(activate(s, body(CODE, newTaxId()))).andReturn();
        assertThat(mails(s.institutionId(), "activation-done")).as("統一編號不符，沒有啟用").isEmpty();

        mvc.perform(activate(s, body(CODE, s.taxId()))).andExpect(status().isOk());
        List<Map<String, Object>> mails = mails(s.institutionId(), "activation-done");
        assertThat(mails).hasSize(1);
        String hint = app().queryForObject("select hint from custody.api_key where institution_id = ?", String.class, s.institutionId());
        assertThat((String) mails.get(0).get("body")).contains(CLIENT_IP, hint).doesNotContain("{{");
        assertThat(mailTo(mails.get(0).get("id"))).containsExactly("tech@client.example");
    }
}
