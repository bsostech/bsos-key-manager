package tw.bsos.hsmsigning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import tools.jackson.databind.JsonNode;
import tw.bsos.hsmsigning.db.Housekeeping;
import tw.bsos.hsmsigning.hsm.FakeHsm;
import tw.bsos.hsmsigning.hsm.Secp256k1;
import tw.bsos.hsmsigning.support.TestDb;

/** 後台查呼叫紀錄、操作紀錄與匯出 CSV；同一組檢查對每個資料庫各跑一遍。 */
abstract class AbstractLogQueryTest extends AdminTestBase {
    jakarta.servlet.http.Cookie in;
    @Autowired Housekeeping housekeeping;
    @Autowired FakeHsm hsm;

    @BeforeEach
    void loginAdmin() throws Exception {
        seedBound();
        in = loginFully(PASSWORD);
    }

    String callLog(String institutionId, String endpoint, int status, String errorCode, String summary, String ip, String reference) {
        String id = "req_" + hex(14);   // 與正式的請求編號一樣長，完整編號才會走完全相同比對
        app().update("""
            insert into custody.call_log (request_id, institution_id, method, path, endpoint, http_status, error_code, latency_ms, ip, reference, summary, request_body, response_body)
            values (?, ?, 'POST', '/v1/x', ?, ?, ?, 12, ?, ?, ?, '{"q":1}', '{"a":2}')""", id, institutionId, endpoint, status, errorCode, ip, reference, summary);
        return id;
    }

    void adminLog(String action, String targetId, String targetName, String detail, String admin) {
        app().update("insert into custody.admin_log (admin, admin_name, action, target_id, target_name, detail, ip, result) values (?, '系統管理員', ?, ?, ?, ?, '10.0.0.1', 'ok')",
            admin, action, targetId, targetName, detail);
    }

    /** 查詢字串裡的值一律是原始字串，編碼交給 MockMvc（自己編碼會被再編一次）。 */
    MvcResult fetch(String pathAndQuery) throws Exception {
        String[] parts = pathAndQuery.split("\\?", 2);
        MockHttpServletRequestBuilder b = get(parts[0]);
        if (parts.length == 2) {
            for (String pair : parts[1].split("&")) {
                String[] kv = pair.split("=", 2);
                b.param(kv[0], kv.length == 2 ? kv[1] : "");
            }
        }
        return mvc.perform(admin(b, in)).andReturn();
    }

    MockHttpServletRequestBuilder export(String path, String json) {
        return admin(post(path).contentType(MediaType.APPLICATION_JSON).content(json), in);
    }

    List<String> ids(JsonNode data, String field) {
        List<String> out = new ArrayList<>();
        for (JsonNode n : data) out.add(n.get(field).asString());
        return out;
    }

    String csv(MvcResult r) {
        return new String(r.getResponse().getContentAsByteArray(), StandardCharsets.UTF_8);
    }

    int records(String csv) {
        int n = 0, i = 0;
        while ((i = csv.indexOf("\r\n", i)) >= 0) {
            n++;
            i += 2;
        }
        return n;
    }

    @Test
    void callLogsFilterByCustomerApiResultKeywordAndComeNewestFirst() throws Exception {
        Seeded a = seed(), b = seed();
        String first = callLog(a.institutionId(), "POST /v1/sign", 200, null, "簽名 0xabc", "203.0.113.7", "ORD-1");
        String second = callLog(a.institutionId(), "POST /v1/sign", 404, "ADDRESS_NOT_FOUND", "POST /v1/sign 失敗：地址不存在", "203.0.113.8", "ORD-2");
        String third = callLog(b.institutionId(), "GET /v1/ping", 200, null, "確認連線", "198.51.100.9", null);
        callLog(null, "GET /v1/ping", 401, "UNAUTHORIZED", "GET /v1/ping 失敗：缺少 X-API-Key", "198.51.100.10", null);

        JsonNode mine = body(fetch("/admin/call-logs?institutionId=" + a.institutionId())).get("data");
        assertThat(ids(mine, "requestId")).as("新的在前，只有這家客戶").containsExactly(second, first);
        assertThat(mine.get(0).get("institutionName").asString()).isEqualTo("測試客戶");
        assertThat(ids(body(fetch("/admin/call-logs?institutionId=" + a.institutionId() + "&result=failed")).get("data"), "requestId")).containsExactly(second);
        assertThat(ids(body(fetch("/admin/call-logs?institutionId=" + a.institutionId() + "&result=ok")).get("data"), "requestId")).containsExactly(first);
        assertThat(ids(body(fetch("/admin/call-logs?institutionId=" + b.institutionId() + "&endpoint=GET /v1/ping")).get("data"), "requestId")).containsExactly(third);
        for (String kw : List.of("ORD-2", "address_not_found", "203.0.113.8", second.substring(4, 10).toUpperCase(), "地址不存在")) {
            assertThat(ids(body(fetch("/admin/call-logs?institutionId=" + a.institutionId() + "&keyword=" + kw)).get("data"), "requestId"))
                .as(kw).containsExactly(second);
        }
        JsonNode paged = body(fetch("/admin/call-logs?institutionId=" + a.institutionId() + "&pageSize=1&page=2"));
        assertThat(ids(paged.get("data"), "requestId")).containsExactly(first);
        assertThat(paged.get("page").get("total").asInt()).isEqualTo(2);
        assertThat(status(fetch("/admin/call-logs?result=weird"))).isEqualTo(400);
        assertThat(status(fetch("/admin/call-logs?from=昨天"))).isEqualTo(400);
    }

    @Test
    void keywordWildcardsAreMatchedLiterally() throws Exception {
        Seeded a = seed();
        String underscore = callLog(a.institutionId(), "GET /v1/ping", 200, null, "A_B 對帳", "10.0.0.1", null);
        callLog(a.institutionId(), "GET /v1/ping", 200, null, "AXB 對帳", "10.0.0.1", null);
        String percent = callLog(a.institutionId(), "GET /v1/ping", 200, null, "100% 完成", "10.0.0.1", null);
        callLog(a.institutionId(), "GET /v1/ping", 200, null, "1000 完成", "10.0.0.1", null);
        String bracket = callLog(a.institutionId(), "GET /v1/ping", 200, null, "清單[1]", "10.0.0.1", null);
        String base = "/admin/call-logs?institutionId=" + a.institutionId() + "&keyword=";
        assertThat(ids(body(fetch(base + "A_B")).get("data"), "requestId")).containsExactly(underscore);
        assertThat(ids(body(fetch(base + "100%")).get("data"), "requestId")).containsExactly(percent);
        assertThat(ids(body(fetch(base + "[1]")).get("data"), "requestId")).containsExactly(bracket);
        assertThat(status(fetch(base + "\\"))).as("反斜線不會讓查詢出錯").isEqualTo(200);
    }

    @Test
    void aFullRequestIdIsFoundWithoutOtherFiltersAndErrorCodesMatchExactly() throws Exception {
        Seeded a = seed();
        String target = callLog(a.institutionId(), "POST /v1/sign", 404, "ADDRESS_NOT_FOUND", "地址不存在", "10.0.0.1", null);
        callLog(a.institutionId(), "POST /v1/sign", 410, "ADDRESS_RETIRED", "地址已停用", "10.0.0.1", null);
        // 完整的請求編號走唯一索引，不需要日期或客戶；大小寫都可以
        assertThat(ids(body(fetch("/admin/call-logs?keyword=" + target.toUpperCase())).get("data"), "requestId")).containsExactly(target);
        // 錯誤碼是完全相同比對，不需要日期；這裡帶客戶只是為了不受其他測試的資料影響
        assertThat(status(fetch("/admin/call-logs?errorCode=ADDRESS_NOT_FOUND"))).as("不帶日期與客戶也可以").isEqualTo(200);
        assertThat(ids(body(fetch("/admin/call-logs?errorCode=ADDRESS_NOT_FOUND&institutionId=" + a.institutionId())).get("data"), "requestId")).containsExactly(target);
        assertThat(body(fetch("/admin/call-logs?errorCode=ADDRESS&institutionId=" + a.institutionId())).get("data")).as("不是包含比對").isEmpty();
        assertThat(status(fetch("/admin/call-logs?errorCode=bad code"))).isEqualTo(400);
        assertThat(body(fetch("/admin/call-logs/error-codes")).get("data").toString()).as("下拉選單的清單由後端提供").contains("ADDRESS_NOT_FOUND", "INTERNAL_ERROR");
        MvcResult exported = mvc.perform(export("/admin/call-logs/export", "{\"errorCode\":\"ADDRESS_RETIRED\",\"institutionId\":\"" + a.institutionId() + "\"}")).andReturn();
        assertThat(records(csv(exported))).as("標題加一筆").isEqualTo(2);
    }

    @Test
    void aKeywordNeedsACustomerOrAtMost31Days() throws Exception {
        Seeded a = seed();
        String id = callLog(a.institutionId(), "POST /v1/sign", 200, null, "簽名 範圍測試", "10.0.0.1", null);
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Taipei"));
        String kw = "/admin/call-logs?keyword=範圍測試";
        MvcResult noRange = fetch(kw);
        assertThat(status(noRange)).isEqualTo(400);
        assertThat(errorCode(noRange)).isEqualTo("KEYWORD_RANGE_TOO_WIDE");
        assertThat(errorCode(fetch(kw + "&from=" + today.minusDays(31) + "&to=" + today))).as("32 天").isEqualTo("KEYWORD_RANGE_TOO_WIDE");
        assertThat(ids(body(fetch(kw + "&from=" + today.minusDays(30) + "&to=" + today)).get("data"), "requestId")).as("剛好 31 天").containsExactly(id);
        assertThat(ids(body(fetch(kw + "&institutionId=" + a.institutionId())).get("data"), "requestId")).as("指定客戶就不限日期").containsExactly(id);
        assertThat(errorCode(mvc.perform(export("/admin/call-logs/export", "{\"keyword\":\"範圍測試\"}")).andReturn())).as("匯出也一樣").isEqualTo("KEYWORD_RANGE_TOO_WIDE");
    }

    @Test
    void theTotalStopsAtTheCapAndPagesBeyondItAreNotServed() throws Exception {
        Seeded a = seed();
        for (int i = 0; i < 51; i++) callLog(a.institutionId(), "GET /v1/ping", 200, null, "第 " + i + " 筆", "10.0.0.1", null);
        JsonNode over = body(fetch("/admin/call-logs?institutionId=" + a.institutionId())).get("page");
        assertThat(over.get("total").asInt()).as("上限 50（測試設定）").isEqualTo(50);
        assertThat(over.get("more").asBoolean()).isTrue();
        assertThat(body(fetch("/admin/call-logs?institutionId=" + a.institutionId() + "&page=99")).get("page").get("page").asInt()).as("50 筆每頁 20 筆，最多第 3 頁").isEqualTo(3);
        JsonNode exact = body(fetch("/admin/call-logs?institutionId=" + a.institutionId() + "&keyword=第 1")).get("page");
        assertThat(exact.get("more").asBoolean()).isFalse();
        assertThat(exact.get("total").asInt()).as("第 1、第 10～19 筆").isEqualTo(11);
    }

    @Test
    void housekeepingDeletesExpiredScratchRowsAndNeverTouchesTheLogs() throws Exception {
        Seeded a = seed();
        callLog(a.institutionId(), "GET /v1/ping", 200, null, "清理前後都在", "10.0.0.1", null);
        JdbcTemplate owner = new JdbcTemplate(db().dataSource(TestDb.OWNER));   // 應用程式帳號不能指定建立時間
        OffsetDateTime now = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC), old = now.minusDays(30);
        owner.update("insert into custody.sign_idempotency (institution_id, idempotency_key, sign_request_id, created_at) values (?, 'old', 'sr_old', ?)", a.institutionId(), old);
        owner.update("insert into custody.sign_idempotency (institution_id, idempotency_key, sign_request_id, created_at) values (?, 'new', 'sr_new', ?)", a.institutionId(), now);
        owner.update("insert into custody.admin_session (token_hash, username, state, ip, created_at, last_seen_at) values (?, 'admin', 'active', '10.0.0.1', ?, ?)", "0".repeat(64), old, old);
        owner.update("insert into custody.rate_limit_counter (institution_id, window_start, hits) values (?, ?, 1)", a.institutionId(), now.minusHours(2));
        owner.update("insert into custody.rate_limit_counter (institution_id, window_start, hits) values (?, ?, 1)", a.institutionId(), now.withSecond(0).withNano(0));
        long logs = app().queryForObject("select count(*) from custody.call_log", Long.class);

        assertThat(housekeeping.run()).isEqualTo(new Housekeeping.Deleted(1, 1, 1));
        assertThat(app().queryForList("select idempotency_key from custody.sign_idempotency where institution_id = ?", String.class, a.institutionId())).containsExactly("new");
        assertThat(sessionStatus(in)).as("目前的登入狀態還在").isEqualTo(200);
        assertThat(app().queryForObject("select count(*) from custody.rate_limit_counter where institution_id = ?", Integer.class, a.institutionId())).isEqualTo(1);
        assertThat(app().queryForObject("select count(*) from custody.call_log", Long.class)).as("紀錄表不動").isEqualTo(logs);
    }

    @Test
    void aCallLogDetailShowsTheBodiesAndAnUnknownIdIsNotFound() throws Exception {
        Seeded a = seed();
        String id = callLog(a.institutionId(), "POST /v1/sign", 200, null, "簽名", "10.0.0.1", "ORD-9");
        JsonNode d = body(fetch("/admin/call-logs/" + id));
        assertThat(d.get("requestBody").asString()).isEqualTo("{\"q\":1}");
        assertThat(d.get("responseBody").asString()).isEqualTo("{\"a\":2}");
        assertThat(d.get("reference").asString()).isEqualTo("ORD-9");
        assertThat(status(fetch("/admin/call-logs/req_nope"))).isEqualTo(404);
        JsonNode list = body(fetch("/admin/call-logs?institutionId=" + a.institutionId())).get("data");
        assertThat(list.get(0).has("requestBody")).as("列表不帶本文").isFalse();
    }

    @Test
    void theListAndTheExportShowOnlyTheMaskedContent() throws Exception {
        Seeded a = seed();
        mvc.perform(viaGateway(get("/v1/" + a.secret()), a.secret(), a.fingerprint(), CLIENT_IP)).andReturn();
        String list = fetch("/admin/call-logs?institutionId=" + a.institutionId()).getResponse().getContentAsString();
        String exported = csv(mvc.perform(export("/admin/call-logs/export", "{\"institutionId\":\"" + a.institutionId() + "\"}")).andReturn());
        for (String shown : List.of(list, exported)) assertThat(shown).contains(a.secret().substring(0, 12)).doesNotContain(a.secret());
    }

    @Test
    void theDayFilterUsesTaipeiDays() throws Exception {
        Seeded a = seed();
        String id = callLog(a.institutionId(), "GET /v1/ping", 200, null, "今天", "10.0.0.1", null);
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Taipei"));
        String base = "/admin/call-logs?institutionId=" + a.institutionId();
        assertThat(ids(body(fetch(base + "&from=" + today + "&to=" + today)).get("data"), "requestId")).containsExactly(id);
        assertThat(body(fetch(base + "&from=" + today.plusDays(1))).get("data")).isEmpty();
        assertThat(body(fetch(base + "&to=" + today.minusDays(1))).get("data")).isEmpty();
    }

    @Test
    void adminLogsFilterByCustomerActionKeywordAndShowTheChineseLabel() throws Exception {
        Seeded a = seed(), b = seed();
        adminLog("CUSTOMER_SUSPEND", a.institutionId(), "甲公司", "原因：對帳異常", "admin");
        adminLog("CUSTOMER_RESUME", a.institutionId(), "甲公司", "恢復 API 服務", "admin");
        adminLog("CUSTOMER_SUSPEND", b.institutionId(), "乙公司", "原因：其他", "admin");
        adminLog("ACTION_FROM_A_NEWER_VERSION", b.institutionId(), "乙公司", "新版的操作", "admin");

        JsonNode mine = body(fetch("/admin/admin-logs?institutionId=" + a.institutionId())).get("data");
        assertThat(mine).hasSize(2);
        assertThat(mine.get(0).get("action").get("code").asString()).as("新的在前").isEqualTo("CUSTOMER_RESUME");
        assertThat(mine.get(0).get("action").get("label").asString()).isEqualTo("恢復客戶");
        assertThat(mine.get(1).get("action").get("label").asString()).isEqualTo("停用客戶");
        assertThat(body(fetch("/admin/admin-logs?institutionId=" + b.institutionId() + "&action=CUSTOMER_SUSPEND")).get("data")).hasSize(1);
        assertThat(body(fetch("/admin/admin-logs?institutionId=" + a.institutionId() + "&keyword=對帳")).get("data")).as("說明裡的關鍵字").hasSize(1);
        JsonNode unknown = body(fetch("/admin/admin-logs?institutionId=" + b.institutionId() + "&keyword=新版的操作")).get("data");
        assertThat(unknown.get(0).get("action").get("label").asString()).as("對不上的代碼退回原本的代碼").isEqualTo("ACTION_FROM_A_NEWER_VERSION");
        assertThat(status(fetch("/admin/admin-logs?action=NOT_AN_ACTION"))).isEqualTo(400);
        assertThat(status(mvc.perform(get("/admin/admin-logs")).andReturn())).as("沒登入").isEqualTo(401);
    }

    @Test
    void theCsvIsSpreadsheetSafeQuotedUtf8WithBomAndOneExportRowIsLogged() throws Exception {
        Seeded a = seed();
        callLog(a.institutionId(), "POST /v1/sign", 200, null, "=HYPERLINK(\"http://x\")", "10.0.0.1", "-1");
        callLog(a.institutionId(), "POST /v1/sign", 200, null, "+cmd", "10.0.0.1", "@SUM(A1)");
        callLog(a.institutionId(), "POST /v1/sign", 200, null, "\tTab開頭", "10.0.0.1", null);
        callLog(a.institutionId(), "POST /v1/sign", 200, null, "  =1+1 前面有空白", "10.0.0.1", null);
        callLog(a.institutionId(), "POST /v1/sign", 200, null, "\n換行開頭", "10.0.0.1", null);
        callLog(a.institutionId(), "POST /v1/sign", 404, "ADDRESS_NOT_FOUND", "含逗號,和\"引號\"和\n換行", "10.0.0.1", "ORD-1");
        callLog(a.institutionId(), "GET /v1/ping", 200, null, "正常", "10.0.0.1", null);

        MvcResult r = mvc.perform(export("/admin/call-logs/export", "{\"institutionId\":\"" + a.institutionId() + "\"}")).andReturn();
        assertThat(status(r)).isEqualTo(200);
        assertThat(r.getResponse().getContentType()).startsWith("text/csv").containsIgnoringCase("UTF-8");
        assertThat(r.getResponse().getHeader("Content-Disposition")).contains("attachment").contains("call-logs-all-all.csv");
        byte[] raw = r.getResponse().getContentAsByteArray();
        assertThat(raw[0] & 0xff).isEqualTo(0xEF);
        assertThat(raw[1] & 0xff).isEqualTo(0xBB);
        assertThat(raw[2] & 0xff).isEqualTo(0xBF);
        String text = csv(r);
        assertThat(text).contains("\"'=HYPERLINK(\"\"http://x\"\")\"");   // 說明欄
        assertThat(text).contains("\"'-1\"").contains("\"'@SUM(A1)\"").contains("\"'+cmd\"");   // 客戶單號欄與說明欄
        assertThat(text).contains("\"'\tTab開頭\"").contains("\"'\n換行開頭\"").contains("\"'  =1+1 前面有空白\"");
        assertThat(text).contains("\"含逗號,和\"\"引號\"\"和\n換行\"").contains("\"正常\"");
        assertThat(text).doesNotContain(",=HYPERLINK").doesNotContain("\"=HYPERLINK");
        assertThat(records(text)).as("標題加 7 筆").isEqualTo(8);
        assertThat(text).startsWith("﻿\"時間\",\"客戶\",\"API\",\"說明\",\"結果\",\"HTTP 狀態\",\"錯誤碼\",\"耗時(ms)\",\"來源 IP\",\"請求編號\",\"簽名紀錄編號\",\"客戶單號\"\r\n");
        assertThat(text).contains("\"失敗\",\"404\",\"ADDRESS_NOT_FOUND\"");

        assertThat(logRows("CALL_LOG_EXPORT", "ok")).as("每次匯出多一筆").isEqualTo(1);
        assertThat(app().queryForObject("select detail from custody.admin_log where seq > ? and action = 'CALL_LOG_EXPORT'", String.class, logBase))
            .contains("共 7 筆").contains("測試客戶").contains("全部期間").endsWith("CSV");
    }

    @Test
    void onlyTheCallThatWroteASignRecordCarriesItsIdAndAReplayStaysEmpty() throws Exception {
        Seeded a = seed();
        String label = "KM-SIGN-" + hex(12);
        byte[] pub = hsm.generateKey(label);
        String address = Secp256k1.address(pub);
        app().update("insert into custody.signing_address (id, institution_id, seq, hsm_key_label, address, public_key) values (?, ?, 1, ?, ?, ?)",
            "addr_" + hex(12), a.institutionId(), label, address, Secp256k1.toHex(pub));

        MvcResult signed = mvc.perform(sign(a, address, "0x" + "11".repeat(32), "k-1")).andReturn();
        assertThat(status(signed)).as(signed.getResponse().getContentAsString()).isEqualTo(200);
        MvcResult replay = mvc.perform(sign(a, address, "0x" + "11".repeat(32), "k-1")).andReturn();
        assertThat(body(replay).get("replayed").asBoolean()).isTrue();
        MvcResult rejected;
        hsm.down = true;
        try {
            rejected = mvc.perform(sign(a, address, "0x" + "22".repeat(32), null)).andReturn();
        } finally {
            hsm.down = false;
        }
        assertThat(status(rejected)).isEqualTo(503);
        MvcResult ping = mvc.perform(viaGateway(get("/v1/ping"), a.secret(), a.fingerprint(), CLIENT_IP)).andReturn();
        assertThat(status(ping)).isEqualTo(200);

        String signedSr = body(signed).get("id").asString();
        String rejectedSr = app().queryForObject("select id from custody.sign_request where request_id = ? and status = 'rejected'", String.class, requestId(rejected));
        assertThat(signedSr).startsWith("sr_");
        assertThat(rejectedSr).startsWith("sr_");
        // 冪等重送回的是第一次的簽名紀錄，但那筆紀錄只記第一次的請求編號，所以重送這一列是空的
        Map<String, String> expected = Map.of(requestId(signed), signedSr, requestId(rejected), rejectedSr, requestId(replay), "", requestId(ping), "");

        JsonNode list = body(fetch("/admin/call-logs?institutionId=" + a.institutionId())).get("data");
        assertThat(list).hasSize(4);
        for (JsonNode n : list) assertThat(signRequestId(n)).as(n.get("summary").asString()).isEqualTo(expected.get(n.get("requestId").asString()));
        assertThat(signRequestId(body(fetch("/admin/call-logs/" + requestId(rejected))))).as("單筆也有").isEqualTo(rejectedSr);

        String text = csv(mvc.perform(export("/admin/call-logs/export", "{\"institutionId\":\"" + a.institutionId() + "\"}")).andReturn());
        assertThat(records(text)).as("標題加 4 筆").isEqualTo(5);
        expected.forEach((requestId, sr) -> assertThat(text).as(requestId).contains("\"" + requestId + "\",\"" + sr + "\""));
    }

    MockHttpServletRequestBuilder sign(Seeded s, String address, String hash, String idempotencyKey) {
        MockHttpServletRequestBuilder b = viaGateway(post("/v1/sign").contentType(MediaType.APPLICATION_JSON)
            .content("{\"address\":\"" + address + "\",\"hash\":\"" + hash + "\"}"), s.secret(), s.fingerprint(), CLIENT_IP);
        if (idempotencyKey != null) b.header("Idempotency-Key", idempotencyKey);
        return b;
    }

    static String requestId(MvcResult r) {
        return r.getResponse().getHeader("X-Request-Id");
    }

    static String signRequestId(JsonNode callLog) {
        JsonNode v = callLog.get("signRequestId");
        return v == null || v.isNull() ? "" : v.asString();
    }

    @Test
    void exportingTheAdminLogsKeepsItsOwnRowOutOfTheFileAndTheCountMatches() throws Exception {
        Seeded a = seed();
        adminLog("CUSTOMER_CREATE", a.institutionId(), "甲公司", "=cmd|' /C calc'!A0", "admin");
        adminLog("CUSTOMER_UPDATE", a.institutionId(), "甲公司", "編輯", "admin");
        MvcResult r = mvc.perform(export("/admin/admin-logs/export", "{\"institutionId\":\"" + a.institutionId() + "\"}")).andReturn();
        assertThat(status(r)).isEqualTo(200);
        String text = csv(r);
        assertThat(records(text)).as("標題加 2 筆").isEqualTo(3);
        assertThat(text).contains("\"'=cmd|' /C calc'!A0\"").contains("\"新增客戶\"").contains("\"編輯客戶資料\"");
        assertThat(app().queryForObject("select detail from custody.admin_log where seq > ? and action = 'ADMIN_LOG_EXPORT'", String.class, logBase)).contains("共 2 筆");

        // 匯出「匯出紀錄」本身：條件會比對到自己這一筆，但檔案裡不能有它，筆數也是匯出前的筆數
        int before = app().queryForObject("select count(*) from custody.admin_log where action = 'ADMIN_LOG_EXPORT'", Integer.class);
        MvcResult self = mvc.perform(export("/admin/admin-logs/export", "{\"action\":\"ADMIN_LOG_EXPORT\"}")).andReturn();
        assertThat(status(self)).isEqualTo(200);
        assertThat(records(csv(self)) - 1).as("不含自己").isEqualTo(before);
        assertThat(app().queryForObject("select count(*) from custody.admin_log where action = 'ADMIN_LOG_EXPORT'", Integer.class)).isEqualTo(before + 1);
        assertThat(app().queryForList("select detail from custody.admin_log where action = 'ADMIN_LOG_EXPORT' order by seq desc", String.class).get(0)).contains("共 " + before + " 筆");
    }

    @Test
    void anExportOverTheLimitIsRefusedAndLeavesNoLogRow() throws Exception {
        Seeded a = seed();
        for (int i = 0; i < 51; i++) callLog(a.institutionId(), "GET /v1/ping", 200, null, "第 " + i + " 筆", "10.0.0.1", null);
        MvcResult r = mvc.perform(export("/admin/call-logs/export", "{\"institutionId\":\"" + a.institutionId() + "\"}")).andReturn();
        assertThat(status(r)).isEqualTo(400);
        assertThat(errorCode(r)).isEqualTo("EXPORT_TOO_LARGE");
        assertThat(logRows("CALL_LOG_EXPORT", "ok")).isZero();
        // 縮小範圍就可以：剛好 50 筆
        callLog(null, "GET /v1/ping", 200, null, "別的", "10.0.0.1", null);
        assertThat(status(mvc.perform(export("/admin/call-logs/export", "{\"institutionId\":\"" + a.institutionId() + "\",\"keyword\":\"第 1\"}")).andReturn())).isEqualTo(200);
    }

    @Test
    void anExportNeedsALoginAndTheCustomHeaderAndRefusedRequestsLeaveNoRow() throws Exception {
        MvcResult noHeader = mvc.perform(post("/admin/call-logs/export").cookie(in).contentType(MediaType.APPLICATION_JSON).content("{}")).andReturn();
        assertThat(status(noHeader)).isEqualTo(403);
        MvcResult noLogin = mvc.perform(post("/admin/admin-logs/export").header("X-Custody-Admin", "1").contentType(MediaType.APPLICATION_JSON).content("{}")).andReturn();
        assertThat(status(noLogin)).isEqualTo(401);
        MvcResult badFilter = mvc.perform(export("/admin/call-logs/export", "{\"from\":\"昨天\"}")).andReturn();
        assertThat(status(badFilter)).isEqualTo(400);
        assertThat(logRows("CALL_LOG_EXPORT", "ok") + logRows("ADMIN_LOG_EXPORT", "ok")).isZero();
    }
}
