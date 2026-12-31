package tw.bsos.hsmsigning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

abstract class AbstractAccountTest extends ClientApiTestBase {
    static final JsonMapper JSON = JsonMapper.builder().build();

    JsonNode json(MvcResult r) throws Exception {
        return JSON.readTree(r.getResponse().getContentAsString());
    }

    MockHttpServletRequestBuilder as(Seeded s, MockHttpServletRequestBuilder b) {
        return viaGateway(b, s.secret(), s.fingerprint(), CLIENT_IP);
    }

    MockHttpServletRequestBuilder suspend(Seeded s, String body) {
        MockHttpServletRequestBuilder b = post("/v1/suspend");
        if (body != null) b.contentType(MediaType.APPLICATION_JSON).content(body);
        return as(s, b);
    }

    void addAddress(String institutionId, int seq, Instant createdAt, Instant retiredAt) {
        app().update("""
            insert into custody.signing_address (id, institution_id, seq, hsm_key_label, address, public_key, created_at, retired_at)
            values (?, ?, ?, ?, ?, ?, ?, ?)""",
            "adr_" + hex(12), institutionId, seq, "KM-SIGN-" + hex(12), "0x" + hex(40), "0x04" + hex(128), at(createdAt), retiredAt == null ? null : at(retiredAt));
    }

    Map<String, Object> institution(String id) {
        return app().queryForMap("select status, suspended_by, suspended_at, suspend_reason from custody.institution where id = ?", id);
    }

    @Test
    void addressesListsActiveFirstThenRetiredWithTheirStatus() throws Exception {
        Seeded s = seed();
        Instant t0 = clock.instant();
        // 舊地址比較新建立：單純依時間排會讓它排前面，要靠「使用中在前」才會對
        addAddress(s.institutionId(), 1, t0.minusSeconds(3600), t0.minusSeconds(60));
        addAddress(s.institutionId(), 2, t0.minusSeconds(7200), null);
        JsonNode data = json(mvc.perform(as(s, get("/v1/addresses"))).andExpect(status().isOk()).andReturn()).get("data");
        assertThat(data).hasSize(2);
        assertThat(data.get(0).get("status").asString()).isEqualTo("active");
        assertThat(data.get(0).get("retiredAt").isNull()).isTrue();
        assertThat(data.get(1).get("status").asString()).isEqualTo("retired");
        assertThat(data.get(1).get("retiredAt").asString()).isNotEmpty();
        assertThat(data.get(0).get("address").asString()).startsWith("0x").hasSize(42);
        assertThat(data.get(0).get("id").asString()).startsWith("adr_");
        assertThat(data.get(0).get("publicKey").asString()).startsWith("0x04");
        assertThat(data.get(0).get("createdAt").asString()).isNotEmpty();
    }

    @Test
    void endpointsWithoutABodyLeaveNoRequestBodyInTheCallLog() throws Exception {
        Seeded s = seed();
        for (MockHttpServletRequestBuilder b : List.of(get("/v1/addresses"), get("/v1/api-keys"), get("/v1/sign-requests"))) {
            MvcResult r = mvc.perform(as(s, b)).andExpect(status().isOk()).andReturn();
            assertThat((String) logOf(r).get("request_body")).doesNotContain("\"body\"");
        }
    }

    @Test
    void addressesOnlyShowsOwnAddressesAndIsEmptyWhenNone() throws Exception {
        Seeded a = seed(), b = seed();
        addAddress(b.institutionId(), 1, clock.instant(), null);
        assertThat(json(mvc.perform(as(a, get("/v1/addresses"))).andExpect(status().isOk()).andReturn()).get("data")).isEmpty();
        assertThat(json(mvc.perform(as(b, get("/v1/addresses"))).andExpect(status().isOk()).andReturn()).get("data")).hasSize(1);
    }

    @Test
    void suspendBlocksEveryApiAndTheDatabaseShowsItWasSelfSuspended() throws Exception {
        Seeded s = seed();
        MvcResult r = mvc.perform(suspend(s, "{\"reason\":\"API Key 疑似外洩\"}")).andExpect(status().isOk()).andReturn();
        JsonNode out = json(r);
        assertThat(out.get("status").asString()).isEqualTo("suspended");
        assertThat(out.get("customerCode").asString()).isEqualTo(s.code());
        assertThat(out.get("suspendedAt").asString()).isNotEmpty();

        Map<String, Object> row = institution(s.institutionId());
        assertThat(row.get("status")).isEqualTo("suspended");
        assertThat(row.get("suspended_by")).isEqualTo("institution");
        assertThat(app().queryForObject("select suspended_at from custody.institution where id = ?", java.time.OffsetDateTime.class, s.institutionId()).toInstant())
            .isEqualTo(clock.instant());
        assertThat(row.get("suspend_reason")).isEqualTo("客戶自助凍結：API Key 疑似外洩");
        assertThat(logOf(r).get("endpoint")).isEqualTo("POST /v1/suspend");

        for (MockHttpServletRequestBuilder b : List.of(get("/v1/ping"), get("/v1/addresses"), get("/v1/api-keys"), get("/v1/sign-requests"),
            post("/v1/sign").contentType(MediaType.APPLICATION_JSON).content("{}"), post("/v1/suspend"))) {
            assertError(mvc.perform(as(s, b)).andReturn(), 403, "INSTITUTION_SUSPENDED");
        }
    }

    @Test
    void suspendWithoutReasonStoresTheDefaultReason() throws Exception {
        Seeded s = seed();
        mvc.perform(suspend(s, null)).andExpect(status().isOk());
        assertThat(institution(s.institutionId()).get("suspend_reason")).isEqualTo("客戶自助凍結");
        Seeded t = seed();
        mvc.perform(suspend(t, "{\"reason\":\"  \"}")).andExpect(status().isOk());
        assertThat(institution(t.institutionId()).get("suspend_reason")).isEqualTo("客戶自助凍結");
    }

    @Test
    void invalidReasonIsRejectedAndNothingIsSuspended() throws Exception {
        Seeded s = seed();
        assertError(mvc.perform(suspend(s, "{\"reason\":\"" + "x".repeat(201) + "\"}")).andReturn(), 400, "INVALID_REQUEST");
        assertError(mvc.perform(suspend(s, "{\"reason\":123}")).andReturn(), 400, "INVALID_REQUEST");
        assertThat(institution(s.institutionId()).get("status")).isEqualTo("active");
        mvc.perform(as(s, get("/v1/ping"))).andExpect(status().isOk());
    }

    @Test
    void aReasonWithANulCharacterIsRejectedAndStillLogged() throws Exception {
        Seeded s = seed();
        MvcResult r = mvc.perform(suspend(s, "{\"reason\":\"外洩\\u0000\"}")).andReturn();
        assertError(r, 400, "INVALID_REQUEST");
        assertThat(json(r).get("error").get("message").asString()).isEqualTo("reason 不可含 NUL 字元");
        assertThat((String) logOf(r).get("request_body")).contains("\"reason\":\"（已遮罩）\"");
        assertThat(institution(s.institutionId()).get("status")).isEqualTo("active");
    }

    @Test
    void suspendingOneInstitutionDoesNotAffectAnother() throws Exception {
        Seeded a = seed(), b = seed();
        mvc.perform(suspend(a, null)).andExpect(status().isOk());
        mvc.perform(as(b, get("/v1/ping"))).andExpect(status().isOk());
        assertThat(institution(b.institutionId()).get("status")).isEqualTo("active");
    }

    @Test
    void ifTheCallLogCannotBeWrittenTheSuspendIsRolledBack() throws Exception {
        Seeded s = seed();
        withoutCallLog(() -> assertThat(mvc.perform(suspend(s, null)).andReturn().getResponse().getStatus()).isEqualTo(500));
        assertThat(institution(s.institutionId()).get("status")).isEqualTo("active");
        mvc.perform(as(s, get("/v1/ping"))).andExpect(status().isOk());
    }

    @Test
    void twoSuspendsAtTheSameTimeLeaveOneSuccessAndOneAlreadySuspended() throws Exception {
        Seeded s = seed();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<MvcResult> x = pool.submit(() -> mvc.perform(suspend(s, null)).andReturn());
            Future<MvcResult> y = pool.submit(() -> mvc.perform(suspend(s, null)).andReturn());
            List<Integer> codes = List.of(x.get(30, TimeUnit.SECONDS).getResponse().getStatus(), y.get(30, TimeUnit.SECONDS).getResponse().getStatus());
            assertThat(codes).containsExactlyInAnyOrder(200, 403);
        } finally {
            pool.shutdownNow();
        }
        assertThat(institution(s.institutionId()).get("suspended_by")).isEqualTo("institution");
    }

    @Test
    void suspendStillWorksWhenTheMinuteIsAlreadyOverTheRateLimit() throws Exception {
        Seeded s = seed();
        Instant window = clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MINUTES);
        app().update("insert into custody.rate_limit_counter (institution_id, window_start, hits) values (?, ?, 600)", s.institutionId(), at(window));
        assertError(mvc.perform(as(s, get("/v1/ping"))).andReturn(), 429, "RATE_LIMITED");
        mvc.perform(suspend(s, null)).andExpect(status().isOk());
        assertThat(institution(s.institutionId()).get("status")).isEqualTo("suspended");
        assertThat(app().queryForObject("select hits from custody.rate_limit_counter where institution_id = ? and window_start = ?", Integer.class, s.institutionId(), at(window)))
            .as("凍結不計次").isEqualTo(601);   // 只有前面那次被擋下的 ping 累加
    }

    @Test
    void aKeyInItsGracePeriodCanStillSuspend() throws Exception {
        Seeded s = seed();
        setKeyStatus(s.keyId(), "grace");
        mvc.perform(suspend(s, null)).andExpect(status().isOk());
        assertThat(institution(s.institutionId()).get("suspended_by")).isEqualTo("institution");
    }

    @Test
    void activationIsRefusedAfterSelfSuspend() throws Exception {
        Seeded s = seed();
        mvc.perform(suspend(s, null)).andExpect(status().isOk());
        assertError(mvc.perform(viaGateway(post("/v1/activate").contentType(MediaType.APPLICATION_JSON)
            .content("{\"activationCode\":\"ACT-7K3M-9QWE-2XRT-5BNV\",\"taxId\":\"" + s.taxId() + "\"}"), null, s.fingerprint(), CLIENT_IP)).andReturn(), 403, "INSTITUTION_SUSPENDED");
    }

    @Test
    void aValidSuspendCarriesNoRateLimitHeadersAndItsCallLogHidesTheReason() throws Exception {
        Seeded s = seed();
        MvcResult r = mvc.perform(suspend(s, "{\"reason\":\"請聯絡王小明 0912-345-678\",\"extra\":\"客戶多送的欄位\"}")).andExpect(status().isOk()).andReturn();
        assertThat(r.getResponse().getHeader("X-RateLimit-Limit")).isNull();
        assertThat(r.getResponse().getHeader("X-RateLimit-Remaining")).isNull();
        String logged = (String) logOf(r).get("request_body");
        assertThat(logged).contains("\"reason\":\"（已遮罩）\"").doesNotContain("extra").doesNotContain("客戶多送的欄位");
        assertThat(logOf(r).get("summary")).isEqualTo("自助凍結（有填原因）");
        assertThat(logOf(r).toString()).as("整筆紀錄都沒有原因的內容").doesNotContain("王小明").doesNotContain("0912");
        assertThat(institution(s.institutionId()).get("suspend_reason")).as("客戶資料照樣留原文").isEqualTo("客戶自助凍結：請聯絡王小明 0912-345-678");

        Seeded blank = seed();
        MvcResult unfilled = mvc.perform(suspend(blank, "{\"reason\":\"  \"}")).andExpect(status().isOk()).andReturn();
        assertThat((String) logOf(unfilled).get("request_body")).as("只有空白算沒填，本文與說明一致").contains("\"reason\":\"\"");
        assertThat(logOf(unfilled).get("summary")).isEqualTo("自助凍結");

        Seeded t = seed();
        MvcResult rejected = mvc.perform(suspend(t, "{\"reason\":[\"王小明\"]}")).andReturn();
        assertError(rejected, 400, "INVALID_REQUEST");
        assertThat(logOf(rejected).toString()).as("被拒絕的也一樣").contains("（已遮罩）").doesNotContain("王小明");
    }

    @Test
    void invalidSuspendRequestsCountTowardTheRateLimitButValidOnesStillGetThrough() throws Exception {
        Seeded s = seed();
        Instant window = clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MINUTES);
        app().update("insert into custody.rate_limit_counter (institution_id, window_start, hits) values (?, ?, 598)", s.institutionId(), at(window));
        assertError(mvc.perform(suspend(s, "{\"reason\":123}")).andReturn(), 400, "INVALID_REQUEST");   // 第 599 次
        assertError(mvc.perform(suspend(s, "{\"reason\":123}")).andReturn(), 400, "INVALID_REQUEST");   // 第 600 次
        assertError(mvc.perform(suspend(s, "{\"reason\":123}")).andReturn(), 429, "RATE_LIMITED");      // 第 601 次
        mvc.perform(suspend(s, "{\"reason\":\"真的外洩\"}")).andExpect(status().isOk());
        assertThat(institution(s.institutionId()).get("status")).isEqualTo("suspended");
    }

    @Test
    void aBrokenSuspendBodyAlsoCountsAndGetsRateLimitedWithRetryAfter() throws Exception {
        Seeded s = seed();
        Instant window = clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MINUTES);
        app().update("insert into custody.rate_limit_counter (institution_id, window_start, hits) values (?, ?, 599)", s.institutionId(), at(window));
        assertError(mvc.perform(suspend(s, "{壞掉的 JSON")).andReturn(), 400, "INVALID_JSON");   // 第 600 次
        MvcResult limited = mvc.perform(suspend(s, "{壞掉的 JSON")).andReturn();
        assertError(limited, 429, "RATE_LIMITED");
        assertThat(limited.getResponse().getHeader("Retry-After")).isEqualTo("30");
        assertThat(institution(s.institutionId()).get("status")).isEqualTo("active");
        mvc.perform(suspend(s, null)).andExpect(status().isOk());
    }

    @Test
    void aSelfSuspensionMakesAStatusMailToTheTechnicalContact() throws Exception {
        Seeded s = seed();
        mvc.perform(suspend(s, "{\"reason\":\"金鑰疑似外洩\"}")).andExpect(status().isOk());
        List<Map<String, Object>> mails = mails(s.institutionId(), "institution-status");
        assertThat(mails).hasSize(1);
        assertThat(mailTo(mails.get(0).get("id"))).containsExactly("tech@client.example");
        assertThat((String) mails.get(0).get("subject")).contains("停用", "測試客戶");
        assertThat((String) mails.get(0).get("body")).contains("金鑰疑似外洩").doesNotContain("{{");

        mvc.perform(suspend(s, null)).andReturn();   // 已經凍結，再送被擋下，不會再多一封
        assertThat(mails(s.institutionId(), "institution-status")).hasSize(1);
    }
}
