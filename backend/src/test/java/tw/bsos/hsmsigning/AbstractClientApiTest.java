package tw.bsos.hsmsigning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;

abstract class AbstractClientApiTest extends ClientApiTestBase {

    @Test
    void pingSucceedsAndLeavesACallLog() throws Exception {
        Seeded s = seed();
        MvcResult r = mvc.perform(ping(s)).andExpect(status().isOk())
            .andExpect(jsonPath("$.ok").value(true))
            .andExpect(jsonPath("$.customerCode").value(s.code()))
            .andExpect(jsonPath("$.apiKeyId").value(s.keyId()))
            .andExpect(jsonPath("$.serverTime").value(clock.instant().toString()))
            .andExpect(jsonPath("$.version").value(Files.readAllLines(Path.of("../VERSION")).getFirst()))
            .andExpect(jsonPath("$.keyStore").doesNotExist())   // 這組測試沒有設定 HSM
            .andExpect(header().string("X-RateLimit-Limit", "600"))
            .andExpect(header().string("X-RateLimit-Remaining", "599"))
            .andReturn();

        Map<String, Object> log = logOf(r);
        assertThat(log.get("institution_id")).isEqualTo(s.institutionId());
        assertThat(log.get("api_key_id")).isEqualTo(s.keyId());
        assertThat(((Number) log.get("http_status")).intValue()).isEqualTo(200);
        assertThat(log.get("endpoint")).isEqualTo("GET /v1/ping");
        assertThat(log.get("ip")).isEqualTo(CLIENT_IP);
        assertThat((String) log.get("request_body")).contains(s.hint()).doesNotContain(s.secret())
            .as("沒有本文的端點不留請求內容").doesNotContain("\"body\"");
        assertThat((String) log.get("response_body")).contains(s.code());
        assertThat(app().queryForObject("select last_used_at from custody.api_key where id = ?", OffsetDateTime.class, s.keyId())).isNotNull();
    }

    @Test
    void whenTheCallLogCannotBeWrittenTheCallIsRefusedInsteadOfLeftUntraced() throws Exception {
        Seeded s = seed();
        withoutCallLog(() -> {
            MvcResult r = mvc.perform(ping(s)).andReturn();
            assertThat(r.getResponse().getStatus()).isEqualTo(500);
            assertThat(r.getResponse().getContentAsString()).contains("INTERNAL_ERROR").doesNotContain(s.code());
            assertThat(r.getResponse().getHeader("X-Request-Id")).startsWith("req_");
        });
        mvc.perform(ping(s)).andExpect(status().isOk());
    }

    @Test
    void anUnusualHttpMethodIsNotFoundAndStillLeavesACallLog() throws Exception {
        Seeded s = seed();
        MvcResult r = mvc.perform(viaGateway(request(HttpMethod.valueOf("PROPPATCH"), "/v1/ping"), s.secret(), s.fingerprint(), CLIENT_IP)).andReturn();
        assertError(r, 404, "NOT_FOUND");
        Map<String, Object> log = logOf(r);
        assertThat(log.get("institution_id")).isEqualTo(s.institutionId());
        assertThat(log.get("endpoint")).isEqualTo("PROPPATCH /v1/ping");
    }

    @Test
    void anActivationCodeOfMostlySpacesIsRejectedAsABadRequest() throws Exception {
        Seeded s = seed();
        MvcResult r = mvc.perform(viaGateway(post("/v1/activate").contentType(MediaType.APPLICATION_JSON)
            .content("{\"activationCode\":\"a   \",\"taxId\":\"" + s.taxId() + "\"}"), null, s.fingerprint(), CLIENT_IP)).andReturn();
        assertError(r, 400, "INVALID_ACTIVATION_CODE");
        assertThat((String) logOf(r).get("request_body")).as("不到 4 碼的啟用碼整個遮掉").contains("\"activationCode\":\"…\"");
    }

    @Test
    void aTaxIdThatIsNotEightDigitsIsNotKeptInTheCallLog() throws Exception {
        Seeded s = seed();
        MvcResult r = mvc.perform(viaGateway(post("/v1/activate").contentType(MediaType.APPLICATION_JSON)
            .content("{\"activationCode\":\"ACT-7K3M-9QWE-2XRT-5BNV\",\"taxId\":\"A123456789\"}"), null, s.fingerprint(), CLIENT_IP)).andReturn();
        assertError(r, 400, "INVALID_REQUEST");
        assertThat((String) logOf(r).get("request_body")).contains("\"taxId\":\"…\"", "ACT-…5BNV");
        assertThat(logOf(r).toString()).doesNotContain("A123456789").doesNotContain("7K3M");
    }

    @Test
    void aKeyOrActivationCodeInTheWrongPlaceIsMaskedInEveryColumnOfTheCallLog() throws Exception {
        Seeded s = seed();
        String code = "ACT-7K3M-9QWE-2XRT-5BNV", maskedKey = s.secret().substring(0, 12) + "…";
        // 網址填了 API Key 明文（應該填 API Key 的編號）；沒有這條路由的錯誤訊息還會重複一次網址
        MvcResult revoke = mvc.perform(viaGateway(post("/v1/api-keys/" + s.secret() + "/revoke"), s.secret(), s.fingerprint(), CLIENT_IP)).andReturn();
        assertError(revoke, 404, "KEY_NOT_FOUND");
        assertThat(logOf(revoke).get("path")).isEqualTo("/v1/api-keys/" + maskedKey + "/revoke");
        MvcResult unknown = mvc.perform(viaGateway(get("/v1/" + s.secret() + "/" + code), s.secret(), s.fingerprint(), CLIENT_IP)).andReturn();
        assertError(unknown, 404, "NOT_FOUND");
        assertThat(unknown.getResponse().getContentAsString()).as("回給客戶的不變").contains(s.secret());
        MvcResult sign = mvc.perform(viaGateway(post("/v1/sign").contentType(MediaType.APPLICATION_JSON), s.secret(), s.fingerprint(), CLIENT_IP)
            .header("Idempotency-Key", s.secret()).content("{\"address\":\"" + s.secret() + "\",\"hash\":\"x\",\"reference\":\"" + code + "\"}")).andReturn();
        assertThat(logOf(sign).get("reference")).isEqualTo("ACT-…");
        for (MvcResult r : java.util.List.of(revoke, unknown, sign)) {
            assertThat(logOf(r).toString()).contains(maskedKey).doesNotContain(s.secret()).doesNotContain(code);
        }
    }

    @Test
    void anActivationCodeAcrossTheLengthLimitIsMaskedBeforeItIsCut() throws Exception {
        Seeded s = seed();
        String code = "ACT-7K3M-9QWE-2XRT-5BNV";
        // 啟用碼的最後 1 碼落在上限之外（客戶單號 64 字、Idempotency-Key 128 字、每個簽核鎖簽名 132 字）
        String reference = "x".repeat(41) + " " + code, key = "k".repeat(105) + " " + code, approval = "y".repeat(109) + " " + code;
        MvcResult r = mvc.perform(viaGateway(post("/v1/sign").contentType(MediaType.APPLICATION_JSON), s.secret(), s.fingerprint(), CLIENT_IP)
            .header("Idempotency-Key", key).content("{\"reference\":\"" + reference + "\",\"approvals\":[\"" + approval + "\"]}")).andReturn();
        assertError(r, 400, "INVALID_REQUEST");
        assertThat(logOf(r).get("reference")).isEqualTo("x".repeat(41) + " ACT-…");
        assertThat(logOf(r).toString()).contains("k".repeat(105) + " ACT-…").doesNotContain("7K3M");
    }

    @Test
    void aSecretAfterAnEncodedCharacterInTheUrlIsMasked() throws Exception {
        Seeded s = seed();
        MvcResult r = mvc.perform(viaGateway(get(java.net.URI.create("/v1/x%20ACT-7K3M-9QWE-2XRT-5BNV/" + s.secret().replace("_", "%5F"))), s.secret(), s.fingerprint(), CLIENT_IP)).andReturn();
        assertError(r, 404, "NOT_FOUND");
        assertThat((String) logOf(r).get("path")).startsWith("/v1/x%20ACT-…/ak%5Flive%5F").endsWith("…");
        assertThat(logOf(r).toString()).doesNotContain("7K3M").doesNotContain(s.secret().substring(8));
    }

    @Test
    void malformedFieldsAreNotKeptInTheCallLog() throws Exception {
        Seeded s = seed();
        MvcResult sign = mvc.perform(viaGateway(post("/v1/sign").contentType(MediaType.APPLICATION_JSON), s.secret(), s.fingerprint(), CLIENT_IP)
            .content("{\"address\":\"王小明 0912-345-678\",\"hash\":\"A123456789\",\"reference\":[\"王小明\"],\"approvals\":[\"王小明\",912345678,null]}")).andReturn();
        assertThat(sign.getResponse().getStatus()).isEqualTo(400);
        assertThat((String) logOf(sign).get("request_body"))
            .contains("\"body\":{\"address\":\"…\",\"hash\":\"…\",\"reference\":\"…\",\"approvals\":[\"…\",\"…\",\"…\"]}");
        for (String bad : java.util.List.of("\"王小明 0912\"", "912345678", "{\"a\":\"王小明\"}")) {
            MvcResult rotate = mvc.perform(viaGateway(post("/v1/api-keys/rotate").contentType(MediaType.APPLICATION_JSON), s.secret(), s.fingerprint(), CLIENT_IP)
                .content("{\"graceHours\":" + bad + "}")).andReturn();
            assertError(rotate, 400, "INVALID_REQUEST");
            assertThat((String) logOf(rotate).get("request_body")).contains("\"body\":{\"graceHours\":\"…\"}");
        }
    }

    @Test
    void endpointsThatTakeNoBodyDoNotParseOne() throws Exception {
        Seeded s = seed();
        mvc.perform(ping(s).content("{not json").contentType(MediaType.APPLICATION_JSON)).andExpect(status().isOk());
    }

    @Test
    void missingApiKeyIsUnauthorizedAndUnattributed() throws Exception {
        Seeded s = seed();
        MvcResult r = mvc.perform(viaGateway(get("/v1/ping"), null, s.fingerprint(), CLIENT_IP)).andReturn();
        assertError(r, 401, "UNAUTHORIZED");
        Map<String, Object> log = logOf(r);
        assertThat(log.get("institution_id")).isNull();
        assertThat((String) log.get("request_body")).contains("（未提供）");
    }

    @Test
    void unknownApiKeyIsUnauthorizedAndUnattributed() throws Exception {
        Seeded s = seed();
        MvcResult r = mvc.perform(viaGateway(get("/v1/ping"), "ak_live_" + hex(32), s.fingerprint(), CLIENT_IP)).andReturn();
        assertError(r, 401, "UNAUTHORIZED");
        Map<String, Object> log = logOf(r);
        assertThat(log.get("institution_id")).isNull();
        assertThat((String) log.get("request_body")).contains("（無效的 API Key）");
    }

    @Test
    void revokedKeyIsRejectedAndAttributedToItsInstitution() throws Exception {
        Seeded s = seed();
        setKeyStatus(s.keyId(), "revoked");
        MvcResult r = mvc.perform(ping(s)).andReturn();
        assertError(r, 401, "KEY_REVOKED");
        Map<String, Object> log = logOf(r);
        assertThat(log.get("institution_id")).isEqualTo(s.institutionId());
        assertThat(log.get("api_key_id")).isEqualTo(s.keyId());
    }

    @Test
    void graceKeyWorksUntilItsGracePeriodEnds() throws Exception {
        Seeded s = seed();
        setKeyStatus(s.keyId(), "grace");
        mvc.perform(ping(s)).andExpect(status().isOk());

        Seeded expired = seed();
        setKeyStatus(expired.keyId(), "grace-expired");
        MvcResult r = mvc.perform(ping(expired)).andReturn();
        assertError(r, 401, "KEY_EXPIRED");
        assertThat(logOf(r).get("institution_id")).isEqualTo(expired.institutionId());
    }

    @Test
    void suspendedInstitutionIsRejectedAndAttributed() throws Exception {
        Seeded s = seed();
        app().update("update custody.institution set status = 'suspended', suspended_at = ?, suspended_by = 'admin' where id = ?",
            at(clock.instant()), s.institutionId());
        MvcResult r = mvc.perform(ping(s)).andReturn();
        assertError(r, 403, "INSTITUTION_SUSPENDED");
        assertThat(logOf(r).get("institution_id")).isEqualTo(s.institutionId());
    }

    @Test
    void certificateIsRequiredAndMustMatchButThePastRegisteredExpiryDateDoesNotBlock() throws Exception {
        Seeded s = seed();
        MvcResult none = mvc.perform(viaGateway(get("/v1/ping"), s.secret(), null, CLIENT_IP)).andReturn();
        assertError(none, 403, "CLIENT_CERT_REQUIRED");
        assertThat(logOf(none).get("institution_id")).isEqualTo(s.institutionId());

        MvcResult wrong = mvc.perform(viaGateway(get("/v1/ping"), s.secret(), hex(64).toUpperCase(), CLIENT_IP)).andReturn();
        assertError(wrong, 403, "CLIENT_CERT_MISMATCH");

        // 閘道只轉指紋：效期由閘道負責，後台登記的到期日只管到期標示與提醒信
        app().update("update custody.institution set cert_expires_at = ? where id = ?", at(clock.instant().minusSeconds(60)), s.institutionId());
        mvc.perform(ping(s)).andExpect(status().isOk());
    }

    @Test
    void ipAllowlistIsCheckedOnlyWhenItIsNotEmpty() throws Exception {
        Seeded s = seed();
        mvc.perform(ping(s)).andExpect(status().isOk());

        app().update("insert into custody.institution_ip_allowlist (institution_id, cidr) values (?, '198.51.100.0/24')", s.institutionId());
        MvcResult blocked = mvc.perform(ping(s)).andReturn();
        assertError(blocked, 403, "FORBIDDEN_IP");
        Map<String, Object> log = logOf(blocked);
        assertThat(log.get("institution_id")).as("被白名單擋下的呼叫記在客戶名下，不是未識別").isEqualTo(s.institutionId());
        assertThat(log.get("api_key_id")).isEqualTo(s.keyId());

        mvc.perform(viaGateway(get("/v1/ping"), s.secret(), s.fingerprint(), "198.51.100.9")).andExpect(status().isOk());
    }

    @Test
    void checksRunInTheDocumentedOrder() throws Exception {
        Seeded s = seed();
        app().update("insert into custody.institution_ip_allowlist (institution_id, cidr) values (?, '198.51.100.0/24')", s.institutionId());
        // 憑證不符＋IP 不在名單：憑證先於 IP
        assertError(mvc.perform(viaGateway(get("/v1/ping"), s.secret(), hex(64).toUpperCase(), CLIENT_IP)).andReturn(), 403, "CLIENT_CERT_MISMATCH");
        // 客戶停用＋憑證不符：客戶狀態先於憑證
        app().update("update custody.institution set status = 'suspended', suspended_at = ?, suspended_by = 'admin' where id = ?",
            at(clock.instant()), s.institutionId());
        assertError(mvc.perform(viaGateway(get("/v1/ping"), s.secret(), hex(64).toUpperCase(), CLIENT_IP)).andReturn(), 403, "INSTITUTION_SUSPENDED");
    }

    @Test
    void certificateHeaderFromAnythingButTheGatewayIsIgnored() throws Exception {
        Seeded s = seed();
        // 沒帶共用祕密：標頭不可信，視為沒有憑證
        MvcResult noSecret = mvc.perform(get("/v1/ping").header("X-API-Key", s.secret()).header("client_cert_sha256_fingerprint", s.fingerprint())).andReturn();
        assertError(noSecret, 403, "CLIENT_CERT_REQUIRED");
        MvcResult wrongSecret = mvc.perform(ping(s).header("X-Gateway-Secret", "wrong")).andReturn();
        assertThat(wrongSecret.getResponse().getStatus()).isIn(403);
        // 直連的來源不在受信任網段
        MvcResult untrusted = mvc.perform(ping(s).with(req -> {
            req.setRemoteAddr("198.51.100.99");
            return req;
        })).andReturn();
        assertError(untrusted, 403, "CLIENT_CERT_REQUIRED");
        assertThat(logOf(untrusted).get("ip")).as("不可信時客戶端 IP 用連線本身的來源").isEqualTo("198.51.100.99");
    }

    @Test
    void unknownPathIsNotFoundOnlyAfterAuthentication() throws Exception {
        Seeded s = seed();
        MvcResult found = mvc.perform(viaGateway(get("/v1/nothing"), s.secret(), s.fingerprint(), CLIENT_IP)).andReturn();
        assertError(found, 404, "NOT_FOUND");
        assertThat(logOf(found).get("institution_id")).isEqualTo(s.institutionId());

        MvcResult wrongMethod = mvc.perform(viaGateway(post("/v1/ping"), s.secret(), s.fingerprint(), CLIENT_IP)).andReturn();
        assertError(wrongMethod, 404, "NOT_FOUND");

        MvcResult anonymous = mvc.perform(viaGateway(get("/v1/nothing"), null, null, CLIENT_IP)).andReturn();
        assertError(anonymous, 401, "UNAUTHORIZED");
    }

    @Test
    void remainingCountsDownWithEachCall() throws Exception {
        Seeded s = seed();
        for (int expected = 599; expected >= 596; expected--) {
            mvc.perform(ping(s)).andExpect(status().isOk()).andExpect(header().string("X-RateLimit-Remaining", String.valueOf(expected)));
        }
    }

    @Test
    void the601stCallInAMinuteIsRateLimitedAndTheNextMinuteStartsOver() throws Exception {
        Seeded s = seed();
        Instant window = clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MINUTES);
        // 先放進 599 次，第 600 次還能過，第 601 次被擋
        app().update("insert into custody.rate_limit_counter (institution_id, window_start, hits) values (?, ?, 599)", s.institutionId(), at(window));

        mvc.perform(ping(s)).andExpect(status().isOk()).andExpect(header().string("X-RateLimit-Remaining", "0"));
        MvcResult limited = mvc.perform(ping(s)).andReturn();
        assertError(limited, 429, "RATE_LIMITED");
        assertThat(limited.getResponse().getHeader("Retry-After")).isEqualTo("30");   // 時鐘在 10:00:30，距離下一分鐘 30 秒
        assertThat(limited.getResponse().getHeader("X-RateLimit-Remaining")).isEqualTo("0");
        Map<String, Object> log = logOf(limited);
        assertThat(log.get("institution_id")).isEqualTo(s.institutionId());
        assertThat(((Number) log.get("http_status")).intValue()).isEqualTo(429);

        // 另一家客戶不受影響
        mvc.perform(ping(seed())).andExpect(status().isOk());

        clock.set(window.plusSeconds(60));
        mvc.perform(ping(s)).andExpect(status().isOk()).andExpect(header().string("X-RateLimit-Remaining", "599"));
    }

    @Test
    void twoKeysOfTheSameInstitutionShareOneCounter() throws Exception {
        Seeded a = seed();
        Seeded b = addKey(a, "active");
        Instant window = clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MINUTES);
        app().update("insert into custody.rate_limit_counter (institution_id, window_start, hits) values (?, ?, 597)", a.institutionId(), at(window));

        // 兩把 Key 輪流打：第 598、599、600 次都過，Remaining 連續遞減；第 601 次不論用哪把都被擋
        mvc.perform(ping(a)).andExpect(status().isOk()).andExpect(header().string("X-RateLimit-Remaining", "2"));
        mvc.perform(viaGateway(get("/v1/ping"), b.secret(), b.fingerprint(), CLIENT_IP)).andExpect(status().isOk()).andExpect(header().string("X-RateLimit-Remaining", "1"));
        mvc.perform(ping(a)).andExpect(status().isOk()).andExpect(header().string("X-RateLimit-Remaining", "0"));
        assertError(mvc.perform(viaGateway(get("/v1/ping"), b.secret(), b.fingerprint(), CLIENT_IP)).andReturn(), 429, "RATE_LIMITED");
        assertError(mvc.perform(ping(a)).andReturn(), 429, "RATE_LIMITED");
        assertThat(app().queryForObject("select count(*) from custody.rate_limit_counter where institution_id = ?", Integer.class, a.institutionId())).as("只有一列計數").isEqualTo(1);
    }

    @Test
    void oldCountersOfTheSameInstitutionAreCleanedUp() throws Exception {
        Seeded s = seed();
        Instant window = clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MINUTES);
        app().update("insert into custody.rate_limit_counter (institution_id, window_start, hits) values (?, ?, 5)", s.institutionId(), at(window.minusSeconds(3600)));
        mvc.perform(ping(s)).andExpect(status().isOk());
        assertThat(app().queryForObject("select count(*) from custody.rate_limit_counter where institution_id = ?", Integer.class, s.institutionId())).isEqualTo(1);
    }
}
