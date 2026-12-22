package tw.bsos.hsmsigning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doReturn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MvcResult;

import jakarta.servlet.http.Cookie;
import tools.jackson.databind.JsonNode;
import tw.bsos.hsmsigning.health.SystemHealth;
import tw.bsos.hsmsigning.health.SystemHealth.Level;
import tw.bsos.hsmsigning.hsm.FakeHsm;
import tw.bsos.hsmsigning.mail.MailJobs;
import tw.bsos.hsmsigning.mail.MailService;
import tw.bsos.hsmsigning.mail.MailType;
import tw.bsos.hsmsigning.mail.SecurityEvent;
import tw.bsos.hsmsigning.support.TestDb;

// 被拒絕的門檻故意不用預設的 10：設定的名稱打錯時，下面呼叫異常的測試會失敗
@TestPropertySource(properties = "custody.mail.call-anomaly.denied-limit=7")
abstract class AbstractMailTest extends AdminTestBase {
    static final ZoneId TAIPEI = ZoneId.of("Asia/Taipei");

    @Autowired MailJobs jobs;
    @Autowired MailService mail;
    @Autowired FakeHsm hsm;
    @MockitoSpyBean SystemHealth health;   // 平常照真的跑；「一直沒有跑完第一次」那個案例改它的回傳

    @BeforeEach
    void hsmUp() {
        hsm.down = false;
        jobs.checkHsm();
    }

    @AfterEach
    void restoreMailDefaults() {
        for (MailType t : MailType.values()) {
            app().update("update custody.mail_notification set subject = ?, body = ?, enabled = ?, to_institution_contact = ? where id = ?",
                t.subject(), t.body(), true, t.defaultToInstitutionContact(), t.id());
        }
        app().update("delete from custody.mail_notification_recipient");
    }

    @AfterEach
    void clearSystemHealthLevels() {
        new JdbcTemplate(db().dataSource(TestDb.OWNER)).update("delete from custody.system_health_level");   // 應用程式帳號沒有 DELETE
    }

    /** 換上一次「ageHours 小時前跑完」的系統檢查結果（測試關掉了檢查的排程，直接給結果）。 */
    void checked(long ageHours, SystemHealth.Item... items) {
        advance(Duration.ofMinutes(1));
        health.record(clock.instant().minus(Duration.ofHours(ageHours)), List.of(items));
    }

    static SystemHealth.Item disk(Level level, int used) {
        return new SystemHealth.Item("data-disk", "資料磁碟", level, Map.of("usedPercent", used));
    }

    static final SystemHealth.Item CRL_OK = new SystemHealth.Item("client-ca-crl", "撤銷清單", Level.OK, crlFields());

    private static Map<String, Object> crlFields() {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("expiresAt", "2027-11-10T09:35:09Z");
        f.put("daysLeft", 364);
        return f;
    }

    JsonNode systemHealth(Cookie in) throws Exception {
        return body(mvc.perform(admin(get("/admin/system-health"), in)).andReturn());
    }

    Cookie signIn() throws Exception {
        seedBound();
        return loginFully(PASSWORD);
    }

    /** 修改通知信要再驗密碼：本文自動帶上正確的密碼。 */
    MvcResult patchTemplate(Cookie in, String id, String json) throws Exception {
        String withPassword = "{\"password\":\"" + PASSWORD + "\"" + (json.strip().equals("{}") ? "}" : "," + json.strip().substring(1));
        return patchTemplateRaw(in, id, withPassword);
    }

    MvcResult patchTemplateRaw(Cookie in, String id, String json) throws Exception {
        return mvc.perform(admin(patch("/admin/mail-notifications/" + id).contentType(MediaType.APPLICATION_JSON).content(json), in)).andReturn();
    }

    MvcResult restoreDefault(Cookie in, String id, String password) throws Exception {
        String json = password == null ? "{}" : "{\"password\":\"" + password + "\"}";
        return mvc.perform(admin(post("/admin/mail-notifications/" + id + "/restore-default").contentType(MediaType.APPLICATION_JSON).content(json), in)).andReturn();
    }

    void setRecipients(String type, String... emails) {
        app().update("delete from custody.mail_notification_recipient where notification_id = ?", type);
        for (String e : emails) app().update("insert into custody.mail_notification_recipient (notification_id, email) values (?, ?)", type, e);
    }

    int messages(String type) {
        return app().queryForObject("select count(*) from custody.mail_message where notification_id = ?", Integer.class, type);
    }

    /** 呼叫紀錄的時間是資料庫的真實時間（不能指定）：測試把時鐘撥到「現在之後的下一個整點」，剛寫入的紀錄就落在上一個完整窗口。 */
    void clockToNextHour() {
        clock.set(Instant.now().plus(Duration.ofHours(1)));
    }

    void calls(Seeded s, int n, int status, String errorCode) {
        for (int i = 0; i < n; i++) {
            app().update("""
                insert into custody.call_log (request_id, institution_id, method, path, endpoint, http_status, error_code, latency_ms, ip, summary, request_body, response_body)
                values (?, ?, 'POST', '/v1/sign', 'POST /v1/sign', ?, ?, 5, '203.0.113.7', 'x', '{}', '{}')""", "req_" + hex(12), s.institutionId(), status, errorCode);
        }
    }

    void expireOn(Seeded s, LocalDate day) {
        app().update("update custody.institution set cert_expires_at = ? where id = ?", at(day.plusDays(1).atStartOfDay(TAIPEI).toInstant().minusMillis(1)), s.institutionId());
    }

    LocalDate today() {
        return LocalDate.ofInstant(clock.instant(), TAIPEI);
    }

    @Test
    void callAnomalyIsDecidedPerCustomerFromTheServerErrorRateAndTheNumberOfDeniedCalls() throws Exception {
        Seeded busy = seed(), exactlyTen = seed(), tooFew = seed(), blocked = seed(), atLimit = seed(), clientErrors = seed();
        setRecipients("call-anomaly", "ops@bank.example");
        calls(busy, 17, 200, null);
        calls(busy, 3, 503, "HSM_UNAVAILABLE");                  // 3/20 = 15% > 10%
        calls(exactlyTen, 18, 200, null);
        calls(exactlyTen, 2, 500, "INTERNAL_ERROR");             // 2/20 = 10%，要超過才算
        calls(tooFew, 5, 503, "HSM_UNAVAILABLE");                // 5 次全失敗，但不到 15 次呼叫
        calls(blocked, 22, 403, "FORBIDDEN_IP");                 // 失敗率 0%，但被拒超過門檻（測試設 7）
        calls(atLimit, 7, 403, "FORBIDDEN_IP");                  // 剛好 7，要超過才算
        calls(clientErrors, 30, 400, "INVALID_REQUEST");         // 400 不算失敗，也不算被拒絕
        calls(clientErrors, 1, 401, "KEY_REVOKED");
        clockToNextHour();

        jobs.checkCallAnomaly();

        List<Map<String, Object>> a = mails(busy.institutionId(), "call-anomaly");
        assertThat(a).hasSize(1);
        assertThat((String) a.get(0).get("body")).contains("15%（失敗 3 次，共 20 次）", "HSM_UNAVAILABLE 3 次", "測試客戶").doesNotContain("{{");
        assertThat((String) a.get(0).get("body")).containsPattern("期間：\\d{4}-\\d{2}-\\d{2} \\d{2}:00～\\d{2}:00");
        assertThat(mailTo(a.get(0).get("id"))).as("維運的警示不寄給客戶").containsExactly("ops@bank.example");

        List<Map<String, Object>> b = mails(blocked.institutionId(), "call-anomaly");
        assertThat(b).hasSize(1);
        assertThat((String) b.get(0).get("body")).contains("0%（失敗 0 次，共 22 次）", "FORBIDDEN_IP 22 次");
        for (Seeded quiet : List.of(exactlyTen, tooFew, atLimit, clientErrors)) assertThat(mails(quiet.institutionId(), "call-anomaly")).isEmpty();

        jobs.checkCallAnomaly();
        advance(Duration.ofHours(1));
        jobs.checkCallAnomaly();
        assertThat(mails(busy.institutionId(), "call-anomaly")).hasSize(1);
        assertThat(mails(blocked.institutionId(), "call-anomaly")).hasSize(1);
    }

    @Test
    void deniedCallsOfAnyKindAddUpButOtherClientErrorsAndSuspendedCustomersDoNot() throws Exception {
        Seeded mixed = seed(), badLockSignature = seed(), gone = seed(), suspended = seed();
        setRecipients("call-anomaly", "ops@bank.example");
        calls(mixed, 3, 401, "KEY_REVOKED");                     // 3 + 3 + 2 = 8 次被拒絕，混在一起算
        calls(mixed, 3, 403, "CLIENT_CERT_MISMATCH");
        calls(mixed, 2, 403, "LOCK_APPROVAL_INSUFFICIENT");
        calls(badLockSignature, 8, 400, "INVALID_LOCK_SIGNATURE");    // 簽名格式錯是 400，不是被拒絕
        calls(gone, 8, 410, "ADDRESS_RETIRED");
        calls(suspended, 8, 401, "KEY_REVOKED");                 // 停用中的客戶什麼都不判斷
        app().update("update custody.institution set status = 'suspended', suspended_at = ?, suspended_by = 'admin', suspend_reason = 'x' where id = ?", at(clock.instant()), suspended.institutionId());
        clockToNextHour();

        jobs.checkCallAnomaly();

        List<Map<String, Object>> m = mails(mixed.institutionId(), "call-anomaly");
        assertThat(m).hasSize(1);
        assertThat((String) m.get(0).get("body")).contains("呼叫數未達 15 次", "CLIENT_CERT_MISMATCH 3 次", "KEY_REVOKED 3 次", "LOCK_APPROVAL_INSUFFICIENT 2 次");
        for (Seeded quiet : List.of(badLockSignature, gone, suspended)) assertThat(mails(quiet.institutionId(), "call-anomaly")).isEmpty();
    }

    @Test
    void callsRejectedWhileSuspendedDoNotRaiseAnAnomalyAfterTheCustomerIsResumed() throws Exception {
        Seeded s = seed();
        setRecipients("call-anomaly", "ops@bank.example");
        calls(s, 20, 403, "INSTITUTION_SUSPENDED");             // 停用期間客戶的排程還在打
        app().update("update custody.institution set status = 'suspended', suspended_at = ?, suspended_by = 'admin', suspend_reason = 'x' where id = ?", at(clock.instant()), s.institutionId());
        clockToNextHour();
        jobs.checkCallAnomaly();
        assertThat(mails(s.institutionId(), "call-anomaly")).isEmpty();

        app().update("update custody.institution set status = 'active', suspended_at = null, suspended_by = null, suspend_reason = null where id = ?", s.institutionId());
        jobs.checkCallAnomaly();                                  // 回頭看的 3 個整點還涵蓋停用期間
        assertThat(mails(s.institutionId(), "call-anomaly")).as("停用是我方的處置，恢復後不補發").isEmpty();
    }

    @Test
    void anAnomalyWithTooFewCallsShowsWhyTheRateIsNotCountedWhenOnlyTheBlockedCountTrips() throws Exception {
        Seeded s = seed();
        setRecipients("call-anomaly", "ops@bank.example");
        calls(s, 21, 403, "FORBIDDEN_IP");
        calls(s, 1, 503, "HSM_UNAVAILABLE");
        clockToNextHour();
        jobs.checkCallAnomaly();
        assertThat((String) mails(s.institutionId(), "call-anomaly").get(0).get("body")).contains("FORBIDDEN_IP 21 次、HSM_UNAVAILABLE 1 次");
    }

    @Test
    void certificateRemindersComeAt30And7DaysAndOnTheDayOnceEachAndRestartWithANewCertificate() throws Exception {
        Seeded far = seedWithoutKey(), at30 = seedWithoutKey(), at20 = seedWithoutKey(), at7 = seedWithoutKey(), at0 = seedWithoutKey(), past = seedWithoutKey();
        expireOn(far, today().plusDays(31));
        expireOn(at30, today().plusDays(30));
        expireOn(at20, today().plusDays(20));
        expireOn(at7, today().plusDays(7));
        expireOn(at0, today());
        expireOn(past, today().minusDays(1));

        jobs.checkCertExpiry();

        assertThat(mails(far.institutionId(), "cert-expiring")).as("還早").isEmpty();
        assertThat(mails(past.institutionId(), "cert-expiring")).as("已經過期的不補").isEmpty();
        for (Object[] c : new Object[][] {{at30, 30}, {at20, 20}, {at7, 7}, {at0, 0}}) {
            Seeded s = (Seeded) c[0];
            List<Map<String, Object>> m = mails(s.institutionId(), "cert-expiring");
            assertThat(m).as("剩 " + c[1] + " 天").hasSize(1);
            assertThat((String) m.get(0).get("body")).contains("剩餘 " + c[1] + " 天", MailService.formatFingerprint(s.fingerprint()), "預留冷卻期（24 小時）").doesNotContain("{{");
            assertThat(mailTo(m.get(0).get("id"))).containsExactly("tech@client.example");
        }
        assertThat((String) mails(at0.institutionId(), "cert-expiring").get(0).get("subject")).contains(today().toString());

        jobs.checkCertExpiry();
        assertThat(mails(at30.institutionId(), "cert-expiring")).as("同一個時間點只一封").hasSize(1);

        app().update("update custody.institution set cert_fingerprint = ? where id = ?", hex(64).toUpperCase(), at30.institutionId());
        jobs.checkCertExpiry();
        assertThat(mails(at30.institutionId(), "cert-expiring")).hasSize(2);

        advance(Duration.ofDays(13));
        jobs.checkCertExpiry();
        List<Map<String, Object>> later = mails(at20.institutionId(), "cert-expiring");
        assertThat(later).hasSize(2);
        assertThat(later).anyMatch(m -> ((String) m.get("body")).contains("剩餘 7 天"));
    }

    @Test
    void aLaterExpiryDateOnTheSameCertificateGetsItsOwnReminders() throws Exception {
        Seeded s = seedWithoutKey();
        expireOn(s, today().plusDays(30));
        jobs.checkCertExpiry();
        assertThat(mails(s.institutionId(), "cert-expiring")).hasSize(1);

        LocalDate later = today().plusDays(60);
        expireOn(s, later);
        jobs.checkCertExpiry();
        assertThat(mails(s.institutionId(), "cert-expiring")).as("新日期還早").hasSize(1);

        advance(Duration.ofDays(30));
        jobs.checkCertExpiry();
        List<Map<String, Object>> m = mails(s.institutionId(), "cert-expiring");
        assertThat(m).hasSize(2);
        assertThat(m).anyMatch(x -> ((String) x.get("subject")).contains(later.toString()) && ((String) x.get("body")).contains("剩餘 30 天"));
    }

    @Test
    void certificateRemindersSkipSuspendedInstitutionsAndResumeAfterRestore() throws Exception {
        Seeded active = seedWithoutKey(), byAdmin = seedWithoutKey(), bySelf = seedWithoutKey();
        for (Seeded s : List.of(active, byAdmin, bySelf)) expireOn(s, today().plusDays(7));
        app().update("update custody.institution set status = 'suspended', suspended_at = ?, suspended_by = 'admin', suspend_reason = 'x' where id = ?", at(clock.instant()), byAdmin.institutionId());
        app().update("update custody.institution set status = 'suspended', suspended_at = ?, suspended_by = 'institution', suspend_reason = 'x' where id = ?", at(clock.instant()), bySelf.institutionId());

        jobs.checkCertExpiry();

        assertThat(mails(active.institutionId(), "cert-expiring")).as("啟用中（這裡沒有 API Key，也就是待啟用）照提醒").hasSize(1);
        assertThat(mails(byAdmin.institutionId(), "cert-expiring")).as("後台停用").isEmpty();
        assertThat(mails(bySelf.institutionId(), "cert-expiring")).as("客戶自助凍結").isEmpty();

        app().update("update custody.institution set status = 'active', suspended_at = null, suspended_by = null, suspend_reason = null where id = ?", byAdmin.institutionId());
        jobs.checkCertExpiry();
        assertThat(mails(byAdmin.institutionId(), "cert-expiring")).hasSize(1);
        assertThat(mails(bySelf.institutionId(), "cert-expiring")).isEmpty();
    }

    /** V6 只換還是舊預設內文的「憑證即將到期」範本，換上去的就是 MailType 的新預設；管理員改過的不動。 */
    @Test
    void theCertExpiringMigrationOnlyReplacesTheOldDefaultBody() throws Exception {
        String oldDefault = """
            貴公司（{{客戶名稱}}）登記在本服務的客戶端憑證將於 {{到期日}} 到期（剩餘 {{剩餘天數}} 天）。
            憑證指紋：{{憑證指紋}}

            到期後所有 API 呼叫都會被拒絕（403 CLIENT_CERT_EXPIRED）。請及早申請換發，並由服務窗口登記新憑證；登記完成後舊憑證即不再被接受。

            服務窗口""";
        String script = new String(getClass().getResourceAsStream("/db/migration/" + (db().isSqlServer() ? "sqlserver" : "postgresql")
            + "/V6__cert_expiring_cooldown.sql").readAllBytes(), StandardCharsets.UTF_8)
            .lines().filter(l -> !l.startsWith("--") && !l.strip().equalsIgnoreCase("GO")).reduce("", (a, b) -> a + b + "\n");
        JdbcTemplate owner = new JdbcTemplate(db().dataSource(TestDb.OWNER));
        String body = "select body from custody.mail_notification where id = 'cert-expiring'";

        app().update("update custody.mail_notification set body = ? where id = 'cert-expiring'", oldDefault);
        owner.execute(script);
        assertThat(owner.queryForObject(body, String.class)).isEqualTo(MailType.CERT_EXPIRING.body());

        String edited = oldDefault.replace("服務窗口", "營運單位服務窗口");
        app().update("update custody.mail_notification set body = ? where id = 'cert-expiring'", edited);
        owner.execute(script);
        assertThat(owner.queryForObject(body, String.class)).as("管理員改過").isEqualTo(edited);
    }

    @Test
    void theAdminSeesTheWorstLevelOrAStaleCheck() throws Exception {
        Cookie in = signIn();
        checked(1, CRL_OK, disk(Level.OK, 40));
        JsonNode ok = systemHealth(in);
        assertThat(ok.get("status").asString()).isEqualTo("ok");
        assertThat(ok.has("message")).isFalse();
        assertThat(ok.get("checkedAt").asString()).isEqualTo(clock.instant().minus(Duration.ofHours(1)).toString());
        assertThat(ok.get("items")).hasSize(2);
        assertThat(ok.get("items").get(0).get("daysLeft").asInt()).as("各項欄位原樣轉給前端").isEqualTo(364);
        assertThat(ok.get("items").get(0).get("expiresAt").asString()).isEqualTo("2027-11-10T09:35:09Z");
        assertThat(ok.get("items").get(1).get("name").asString()).isEqualTo("資料磁碟");
        String raw = mvc.perform(admin(get("/admin/system-health"), in)).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(raw).as("每一項的欄位與順序不變：key、name、level，再接這一項的欄位")
            .contains("\"items\":[{\"key\":\"client-ca-crl\",\"name\":\"撤銷清單\",\"level\":\"ok\",\"expiresAt\":\"2027-11-10T09:35:09Z\",\"daysLeft\":364},"
                + "{\"key\":\"data-disk\",\"name\":\"資料磁碟\",\"level\":\"ok\",\"usedPercent\":40}]");

        checked(1, CRL_OK, disk(Level.WARNING, 83));
        assertThat(systemHealth(in).get("status").asString()).isEqualTo("warning");
        checked(1, disk(Level.WARNING, 83), new SystemHealth.Item("time-sync", "校時", Level.CRITICAL, Map.of("message", "問不到校時伺服器 ntp.bank.example")));
        assertThat(systemHealth(in).get("status").asString()).isEqualTo("critical");

        checked(47, disk(Level.OK, 40));
        assertThat(systemHealth(in).get("status").asString()).as("47 小時還沒逾時").isEqualTo("ok");
        checked(49, disk(Level.WARNING, 83));
        JsonNode stale = systemHealth(in);
        assertThat(stale.get("status").asString()).isEqualTo("stale");
        assertThat(stale.get("items")).as("逾時照樣回傳項目").hasSize(1);
        assertThat(status(mvc.perform(get("/admin/system-health")).andReturn())).as("沒登入").isEqualTo(401);
    }

    @Test
    void readingTheSystemHealthEveryTenMinutesDoesNotKeepAnIdleSessionAlive() throws Exception {
        Cookie in = signIn();
        checked(1, disk(Level.OK, 40));
        advance(Duration.ofMinutes(10));
        assertThat(status(mvc.perform(admin(get("/admin/system-health"), in)).andReturn())).isEqualTo(200);
        advance(Duration.ofMinutes(6));
        MvcResult r = mvc.perform(admin(get("/admin/system-health"), in)).andReturn();
        assertThat(status(r)).as("頁面開著、只有背景讀取，16 分鐘沒操作就閒置登出").isEqualTo(401);
        assertThat(body(r).get("error").get("code").asString()).isEqualTo("SESSION_EXPIRED");
    }

    @Test
    void aSystemHealthMailComesOncePerItemAndLevelAndAgainAfterRecovery() throws Exception {
        setRecipients("system-health", "oncall@bank.example");
        int before = messages("system-health");   // 信只能新增，同一個類別的其他測試留下的不算
        checked(1, CRL_OK, disk(Level.OK, 40));
        assertThat(jobs.checkSystemHealth()).as("全部正常").isZero();

        checked(1, CRL_OK, disk(Level.WARNING, 83));
        assertThat(jobs.checkSystemHealth()).as("正常→警告").isEqualTo(1);
        assertThat(jobs.checkSystemHealth()).as("同一等級不重複").isZero();
        checked(1, CRL_OK, disk(Level.WARNING, 85));
        assertThat(jobs.checkSystemHealth()).as("隔天還是警告").isZero();
        checked(1, CRL_OK, disk(Level.CRITICAL, 91));
        assertThat(jobs.checkSystemHealth()).as("警告→嚴重").isEqualTo(1);
        checked(1, CRL_OK, disk(Level.OK, 60));
        assertThat(jobs.checkSystemHealth()).as("恢復不寄").isZero();
        checked(1, CRL_OK, disk(Level.CRITICAL, 95));
        assertThat(jobs.checkSystemHealth()).as("正常直接跳到嚴重也算").isEqualTo(1);
        assertThat(messages("system-health")).isEqualTo(before + 3);

        assertThat(app().queryForList("select subject from custody.mail_message where notification_id = 'system-health'", String.class))
            .contains("【簽名服務】系統檢查異常：資料磁碟（警告）", "【簽名服務】系統檢查異常：資料磁碟（嚴重）");
        List<String> bodies = app().queryForList("select body from custody.mail_message where notification_id = 'system-health'", String.class);
        assertThat(bodies).anyMatch(b -> b.contains("說明：用量 83%"));
        bodies.forEach(b -> assertThat(b).doesNotContain("{{"));
    }

    @Test
    void aStaleCheckMailsOnceAndAgainAfterRecovery() throws Exception {
        setRecipients("system-health", "oncall@bank.example");
        int before = messages("system-health");
        checked(49, disk(Level.OK, 40));
        assertThat(jobs.checkSystemHealth()).as("逾時").isEqualTo(1);
        assertThat(jobs.checkSystemHealth()).as("一直逾時也只一封").isZero();
        checked(1, disk(Level.OK, 40));
        assertThat(jobs.checkSystemHealth()).as("恢復").isZero();
        checked(50, disk(Level.OK, 40));
        assertThat(jobs.checkSystemHealth()).as("又逾時").isEqualTo(1);
        assertThat(messages("system-health")).isEqualTo(before + 2);
        assertThat(app().queryForList("select body from custody.mail_message where notification_id = 'system-health'", String.class))
            .anyMatch(b -> b.contains("項目：系統檢查") && b.contains("說明：已超過 2 天沒有執行（最近一次："));
    }

    /** 第一次檢查一直沒跑完（例如卡住）：還沒有結果時不判斷，但從服務啟動算起超過 48 小時就跟逾時一樣產生一封。 */
    @Test
    void aFirstCheckThatNeverFinishesMailsOnceTwoDaysAfterStartup() throws Exception {
        setRecipients("system-health", "oncall@bank.example");
        int before = messages("system-health");
        Instant started = clock.instant();
        doReturn(new SystemHealth.Result("stale", null, List.of())).when(health).read();
        doReturn(started).when(health).startedAt();

        assertThat(jobs.checkSystemHealth()).as("剛啟動").isZero();
        advance(Duration.ofHours(48));
        assertThat(jobs.checkSystemHealth()).as("剛好 48 小時").isZero();
        advance(Duration.ofMinutes(1));
        assertThat(jobs.checkSystemHealth()).as("超過 48 小時").isEqualTo(1);
        assertThat(jobs.checkSystemHealth()).as("一直沒有結果也只一封").isZero();
        assertThat(messages("system-health")).isEqualTo(before + 1);
        assertThat(app().queryForObject("select level from custody.system_health_level where item_key = 'stale'", String.class)).isEqualTo("warning");
        String at = MailService.taipeiTime(started).substring(0, 16);
        assertThat(app().queryForList("select body from custody.mail_message where notification_id = 'system-health'", String.class))
            .anyMatch(b -> b.contains("項目：系統檢查") && b.contains("說明：服務啟動後一直沒有跑完系統檢查（啟動時間：" + at + "）"));
    }

    @Test
    void hsmFailureMakesOneMailAfterThreeConsecutiveFailuresAndAgainOnlyAfterRecovery() throws Exception {
        setRecipients("hsm-health", "oncall@bank.example");
        int before = messages("hsm-health");

        hsm.down = true;
        jobs.checkHsm();
        jobs.checkHsm();
        assertThat(messages("hsm-health")).as("只失敗 2 次").isEqualTo(before);
        jobs.checkHsm();
        assertThat(messages("hsm-health")).isEqualTo(before + 1);
        jobs.checkHsm();
        jobs.checkHsm();
        assertThat(messages("hsm-health")).as("持續失敗不重複").isEqualTo(before + 1);
        List<String> bodies = app().queryForList("select body from custody.mail_message where notification_id = 'hsm-health'", String.class);
        assertThat(bodies).anyMatch(b -> b.contains("連續失敗 3 次"));
        bodies.forEach(b -> assertThat(b).doesNotContain("{{"));

        hsm.down = false;
        jobs.checkHsm();
        advance(Duration.ofMinutes(10));
        hsm.down = true;
        jobs.checkHsm();
        jobs.checkHsm();
        assertThat(messages("hsm-health")).as("恢復後只再失敗 2 次").isEqualTo(before + 1);
        jobs.checkHsm();
        assertThat(messages("hsm-health")).as("恢復後再連續 3 次失敗").isEqualTo(before + 2);
    }

    @Test
    void anOutageWithNoRecipientsMakesNothingUntilARecipientIsAdded() throws Exception {
        int before = messages("hsm-health");
        advance(Duration.ofHours(2));
        hsm.down = true;
        for (int i = 0; i < 4; i++) jobs.checkHsm();
        assertThat(messages("hsm-health")).isEqualTo(before);
        setRecipients("hsm-health", "oncall@bank.example");
        jobs.checkHsm();
        assertThat(messages("hsm-health")).as("中斷期間補上收件人，下一次檢查就產生").isEqualTo(before + 1);
        jobs.checkHsm();
        assertThat(messages("hsm-health")).isEqualTo(before + 1);
    }

    private static final Map<String, String> HSM_VALUES = Map.of("時間", "2026-10-30 18:00:00", "連續失敗次數", "3");

    @Test
    void aDisabledTypeOrOneWithNoRecipientMakesNoMailAndTheOtherTypesAreUnaffected() throws Exception {
        Cookie in = signIn();
        int before = messages("hsm-health");
        assertThat(mail.generate(MailType.HSM_HEALTH, null, HSM_VALUES)).as("沒有收件人").isFalse();
        assertThat(patchTemplate(in, "hsm-health", "{\"recipients\":[\"Ops@Bank.example\",\"ops@bank.example\",\" \"]}").getResponse().getStatus()).isEqualTo(200);
        assertThat(app().queryForList("select email from custody.mail_notification_recipient where notification_id = 'hsm-health'", String.class)).as("不分大小寫去重").hasSize(1);
        assertThat(mail.generate(MailType.HSM_HEALTH, null, HSM_VALUES)).isTrue();
        assertThat(app().queryForObject("select count(*) from custody.mail_notification where id = 'hsm-health' and last_sent_at is not null", Integer.class)).as("最近寄送").isEqualTo(1);

        patchTemplate(in, "hsm-health", "{\"enabled\":false}");
        assertThat(mail.generate(MailType.HSM_HEALTH, null, HSM_VALUES)).as("停用").isFalse();
        assertThat(messages("hsm-health")).isEqualTo(before + 1);
    }

    @Test
    void theContactAndTheDesignatedAddressesAreMergedWithoutDuplicates() throws Exception {
        Seeded s = seed();
        setRecipients("institution-created", "TECH@client.example", "audit@bank.example");
        assertThat(mail.generate(MailType.INSTITUTION_CREATED, s.institutionId(), Map.of())).isTrue();
        assertThat(mailTo(mails(s.institutionId(), "institution-created").get(0).get("id"))).as("同一個信箱（不分大小寫）只留一個").containsExactlyInAnyOrder("tech@client.example", "audit@bank.example");
        app().update("update custody.mail_notification set to_institution_contact = ? where id = 'institution-created'", false);
        mail.generate(MailType.INSTITUTION_CREATED, s.institutionId(), Map.of());
        List<Map<String, Object>> all = mails(s.institutionId(), "institution-created");
        assertThat(all).hasSize(2);
        assertThat(all.stream().map(m -> mailTo(m.get("id"))).toList()).as("沒勾客戶技術聯絡人，只寄指定的信箱")
            .anyMatch(r -> r.size() == 2 && r.contains("TECH@client.example") && !r.contains("tech@client.example"));
    }

    @Test
    void anEditedTemplateAppliesToLaterMailsOnlyAndRestoreDefaultBringsTheOriginalBack() throws Exception {
        Cookie in = signIn();
        setRecipients("hsm-health", "oncall@bank.example");
        mail.generate(MailType.HSM_HEALTH, null, Map.of("時間", "T1", "連續失敗次數", "3"));
        MvcResult edited = patchTemplate(in, "hsm-health", "{\"subject\":\"改過的主旨 {{時間}}\",\"body\":\"新內文 {{連續失敗次數}}\"}");
        assertThat(edited.getResponse().getStatus()).as(edited.getResponse().getContentAsString()).isEqualTo(200);
        mail.generate(MailType.HSM_HEALTH, null, Map.of("時間", "T2", "連續失敗次數", "3"));

        assertThat(app().queryForList("select subject from custody.mail_message where notification_id = 'hsm-health'", String.class))
            .as("已產生的信不受影響，之後的信用新範本").contains("【簽名服務】HSM 連線異常（T1）", "改過的主旨 T2");
        assertThat(app().queryForObject("select body from custody.mail_message where notification_id = 'hsm-health' and subject = '改過的主旨 T2'", String.class)).isEqualTo("新內文 3");
        assertThat(logRows("MAIL_NOTIFICATION_UPDATE", "ok")).isEqualTo(1);
        assertThat(app().queryForObject("select detail from custody.admin_log where seq > ? and action = 'MAIL_NOTIFICATION_UPDATE'", String.class, logBase))
            .startsWith("修改主旨；修改內文\n\n").contains("【主旨】\n改前：" + MailType.HSM_HEALTH.subject() + "\n改後：改過的主旨 {{時間}}", "改後：\n  新內文 {{連續失敗次數}}");

        MvcResult restored = restoreDefault(in, "hsm-health", PASSWORD);
        assertThat(restored.getResponse().getStatus()).isEqualTo(200);
        JsonNode view = body(restored);
        assertThat(view.get("subject").asString()).isEqualTo(MailType.HSM_HEALTH.subject());
        assertThat(view.get("body").asString()).isEqualTo(MailType.HSM_HEALTH.body());
        assertThat(view.get("recipients")).as("還原預設只還原主旨與內文").hasSize(1);
        assertThat(logRows("MAIL_NOTIFICATION_UPDATE", "ok")).isEqualTo(2);
        assertThat(app().queryForList("select detail from custody.admin_log where seq > ? and action = 'MAIL_NOTIFICATION_UPDATE' order by seq", String.class, logBase).get(1)).contains("還原預設範本");
    }

    @Test
    void savingWhatIsAlreadyThereChangesNothingAndWritesNoLog() throws Exception {
        Cookie in = signIn();
        String edit = "{\"subject\":\"改過的主旨 {{時間}}\",\"body\":\"新內文\",\"recipients\":[\"Ops@bank.example\",\"audit@bank.example\"]}";
        JsonNode first = body(patchTemplate(in, "hsm-health", edit));
        assertThat(logRows("MAIL_NOTIFICATION_UPDATE", "ok")).isEqualTo(1);

        advance(Duration.ofMinutes(5));
        for (String same : List.of(edit, "{\"enabled\":" + first.get("enabled").asBoolean() + "}", "{\"toInstitutionContact\":" + first.get("toInstitutionContact").asBoolean() + "}",
            "{\"recipients\":[\"audit@bank.example\",\"Ops@bank.example\"]}")) {
            MvcResult again = patchTemplate(in, "hsm-health", same);
            assertThat(again.getResponse().getStatus()).as(same).isEqualTo(200);
            assertThat(body(again)).as("內容一樣：回現有的那一種信，更新時間不動").isEqualTo(first);
        }
        assertThat(logRows("MAIL_NOTIFICATION_UPDATE", "ok")).as("沒有變更（收件人只是換順序也算）不寫操作紀錄").isEqualTo(1);

        JsonNode recased = body(patchTemplate(in, "hsm-health", "{\"recipients\":[\"ops@bank.example\",\"audit@bank.example\"]}"));
        assertThat(recased.get("recipients").toString()).as("只改大小寫也是變更，要存").contains("ops@bank.example").doesNotContain("Ops@bank.example");
        assertThat(logRows("MAIL_NOTIFICATION_UPDATE", "ok")).isEqualTo(2);

        restoreDefault(in, "hsm-health", PASSWORD);
        assertThat(logRows("MAIL_NOTIFICATION_UPDATE", "ok")).isEqualTo(3);
        MvcResult restoredAgain = restoreDefault(in, "hsm-health", PASSWORD);
        assertThat(restoredAgain.getResponse().getStatus()).isEqualTo(200);
        assertThat(body(restoredAgain).get("subject").asString()).isEqualTo(MailType.HSM_HEALTH.subject());
        assertThat(logRows("MAIL_NOTIFICATION_UPDATE", "ok")).as("已經是預設內容，再還原一次不寫操作紀錄").isEqualTo(3);
    }

    @Test
    void theAdminApiListsEveryTypeAndRefusesBadEdits() throws Exception {
        Cookie in = signIn();
        JsonNode list = body(mvc.perform(admin(get("/admin/mail-notifications"), in)).andReturn()).get("data");
        assertThat(list).hasSize(MailType.values().length).hasSize(14);
        JsonNode first = list.get(0);
        assertThat(first.get("id").asString()).isEqualTo("institution-created");
        assertThat(first.get("placeholders")).isNotEmpty();
        assertThat(first.get("trigger").asString()).isNotBlank();
        assertThat(first.has("enabled") && first.has("toInstitutionContact") && first.has("recipients")).isTrue();

        for (String bad : List.of(
            "{\"subject\":\"  \"}", "{\"body\":\"\"}", "{\"subject\":\"第一行\\n第二行\"}",
            "{\"subject\":\"含不支援的欄位 {{客戶名稱}}\"}", "{\"body\":\"{{不存在}}\"}",
            "{\"recipients\":[\"不是信箱\"]}", "{\"recipients\":[\"日本語@bank.example\"]}")) {
            MvcResult r = patchTemplate(in, "hsm-health", bad);
            assertThat(status(r)).as(bad).isEqualTo(400);
        }
        StringBuilder many = new StringBuilder("{\"recipients\":[");
        for (int i = 0; i < 21; i++) many.append(i == 0 ? "" : ",").append("\"a").append(i).append("@bank.example\"");
        assertThat(status(patchTemplate(in, "hsm-health", many + "]}"))).as("最多 20 個").isEqualTo(400);
        assertThat(status(patchTemplate(in, "no-such-mail", "{}"))).isEqualTo(404);
        assertThat(logRows("MAIL_NOTIFICATION_UPDATE", "ok")).as("被拒的修改不留紀錄").isZero();

        assertThat(status(mvc.perform(get("/admin/mail-notifications")).andReturn())).as("沒登入").isEqualTo(401);
        assertThat(status(mvc.perform(patch("/admin/mail-notifications/hsm-health").contentType(MediaType.APPLICATION_JSON).content("{}").cookie(in)).andReturn())).as("沒帶標頭").isEqualTo(403);
    }

    @Test
    void everyChangeToANotificationNeedsThePasswordAndAWrongOneCountsTowardsTheLock() throws Exception {
        Cookie in = signIn();
        String subject = app().queryForObject("select subject from custody.mail_notification where id = 'hsm-health'", String.class);
        List<String> edits = List.of("{\"enabled\":false}", "{\"recipients\":[\"intruder@bank.example\"]}", "{\"toInstitutionContact\":true}",
            "{\"subject\":\"改過的主旨\",\"body\":\"新內文\"}");

        for (String edit : edits) {
            MvcResult r = patchTemplateRaw(in, "hsm-health", edit);
            assertThat(status(r)).as("沒帶密碼：" + edit).isEqualTo(400);
            assertThat(errorCode(r)).isEqualTo("INVALID_REQUEST");
        }
        assertThat(status(restoreDefault(in, "hsm-health", null))).as("還原預設沒帶密碼").isEqualTo(400);
        assertThat(logRows("MAIL_NOTIFICATION_UPDATE", "failed")).as("漏填密碼不算猜測").isZero();
        assertThat(failureCount()).isZero();

        String wrong = "Wrong-Pass-1234";
        MvcResult bad = patchTemplateRaw(in, "hsm-health", "{\"password\":\"" + wrong + "\",\"enabled\":false}");
        assertThat(status(bad)).isEqualTo(401);
        assertThat(errorCode(bad)).isEqualTo("PASSWORD_INVALID");
        MvcResult badRestore = restoreDefault(in, "hsm-health", wrong);
        assertThat(status(badRestore)).isEqualTo(401);
        assertThat(errorCode(badRestore)).isEqualTo("PASSWORD_INVALID");
        assertThat(logRows("MAIL_NOTIFICATION_UPDATE", "failed")).as("密碼錯一次留一筆失敗紀錄").isEqualTo(2);
        assertThat(app().queryForList("select target_id from custody.admin_log where seq > ? and action = 'MAIL_NOTIFICATION_UPDATE' and result = 'failed'", String.class, logBase))
            .containsOnly("hsm-health");
        assertThat(failureCount()).as("計入登入後再驗證的鎖定額度").isEqualTo(2);
        assertThat(logRows("MAIL_NOTIFICATION_UPDATE", "ok")).isZero();
        assertThat(app().queryForObject("select enabled from custody.mail_notification where id = 'hsm-health'", Boolean.class)).as("沒有改").isTrue();
        assertThat(app().queryForObject("select subject from custody.mail_notification where id = 'hsm-health'", String.class)).isEqualTo(subject);

        for (String edit : edits) assertThat(status(patchTemplate(in, "hsm-health", edit))).as("密碼對：" + edit).isEqualTo(200);
        assertThat(app().queryForObject("select enabled from custody.mail_notification where id = 'hsm-health'", Boolean.class)).isFalse();
        assertThat(app().queryForList("select email from custody.mail_notification_recipient where notification_id = 'hsm-health'", String.class)).containsExactly("intruder@bank.example");
        assertThat(status(restoreDefault(in, "hsm-health", PASSWORD))).isEqualTo(200);
        assertThat(logRows("MAIL_NOTIFICATION_UPDATE", "ok")).isEqualTo(edits.size() + 1);

        for (int i = 0; i < 2; i++) assertThat(status(patchTemplateRaw(in, "hsm-health", "{\"password\":\"" + wrong + "\",\"enabled\":true}"))).isEqualTo(401);
        MvcResult locked = patchTemplateRaw(in, "hsm-health", "{\"password\":\"" + wrong + "\",\"enabled\":true}");
        assertThat(status(locked)).as("跟其他高風險操作合計 5 次就鎖定").isEqualTo(423);
        assertThat(errorCode(locked)).isEqualTo("ACCOUNT_LOCKED");
        assertThat(app().queryForObject("select enabled from custody.mail_notification where id = 'hsm-health'", Boolean.class)).isFalse();
    }

    @Test
    void aSecurityMailCannotBeTurnedOffOrLoseTheContactButItsWordingAndExtraRecipientsCanChange() throws Exception {
        Cookie in = signIn();
        JsonNode list = body(mvc.perform(admin(get("/admin/mail-notifications"), in)).andReturn()).get("data");
        for (JsonNode t : list) {
            MailType type = MailType.ofId(t.get("id").asString());
            assertThat(t.get("security").asBoolean()).as(type.id()).isEqualTo(type.security());
        }
        assertThat(MailType.values()).filteredOn(MailType::security).extracting(MailType::id).containsExactlyInAnyOrder(
            "activation-done", "address-changed", "cert-changed", "sign-lock-changed", "key-revoked", "institution-status", "contact-email-changed", "change-pending", "change-not-applied");

        for (String edit : List.of("{\"enabled\":false}", "{\"toInstitutionContact\":false}", "{\"enabled\":false,\"subject\":\"x {{客戶名稱}}\"}")) {
            MvcResult r = patchTemplate(in, "cert-changed", edit);
            assertThat(status(r)).as(edit).isEqualTo(409);
            assertThat(errorCode(r)).isEqualTo("SECURITY_MAIL_REQUIRED");
        }
        MvcResult wrongPassword = patchTemplateRaw(in, "cert-changed", "{\"password\":\"Wrong-Pass-1234\",\"enabled\":false}");
        assertThat(status(wrongPassword)).as("先擋下、不驗密碼").isEqualTo(409);
        assertThat(failureCount()).isZero();
        assertThat(logRows("MAIL_NOTIFICATION_UPDATE", "ok") + logRows("MAIL_NOTIFICATION_UPDATE", "failed")).isZero();

        MvcResult reworded = patchTemplate(in, "cert-changed", "{\"enabled\":true,\"toInstitutionContact\":true,\"subject\":\"憑證更換 {{客戶名稱}}\",\"recipients\":[\"audit@bank.example\"]}");
        assertThat(status(reworded)).as(reworded.getResponse().getContentAsString()).isEqualTo(200);
        assertThat(status(patchTemplate(in, "hsm-health", "{\"enabled\":false}"))).as("不是安全相關的信照樣可以停用").isEqualTo(200);

        // 資料庫被直接改掉（或升級前就停用的）也照樣產生、寄給客戶技術聯絡人
        Seeded s = seed();
        app().update("update custody.mail_notification set enabled = ?, to_institution_contact = ? where id = 'cert-changed'", false, false);
        assertThat(mail.generate(SecurityEvent.CERT_CHANGED, s.institutionId(), clock.instant(), Map.of("憑證指紋", "AA", "到期日", "2027-01-01", "時間", "t"), List.of())).isTrue();
        assertThat(mailTo(mails(s.institutionId(), "cert-changed").get(0).get("id"))).containsExactlyInAnyOrder("tech@client.example", "audit@bank.example");
        JsonNode shown = body(mvc.perform(admin(get("/admin/mail-notifications"), in)).andReturn()).get("data");
        for (JsonNode t : shown) {
            if (t.get("id").asString().equals("cert-changed")) {
                assertThat(t.get("enabled").asBoolean() && t.get("toInstitutionContact").asBoolean()).as("畫面照實際的行為顯示").isTrue();
            }
        }
    }

    int failureCount() {
        return app().queryForObject("select failure_count from custody.admin_account where username = 'admin'", Integer.class);
    }

    @Test
    void aSubjectStaysOneLineAndMissingOrExtraFieldsAreProgrammingErrors() throws Exception {
        Cookie in = signIn();
        setRecipients("hsm-health", "oncall@bank.example");
        patchTemplate(in, "hsm-health", "{\"subject\":\"x {{時間}}\"}");
        mail.generate(MailType.HSM_HEALTH, null, Map.of("時間", "a\r\nb", "連續失敗次數", "3"));
        assertThat(app().queryForList("select subject from custody.mail_message where notification_id = 'hsm-health'", String.class)).contains("x a b");

        assertThatThrownBy(() -> mail.generate(MailType.HSM_HEALTH, null, Map.of("時間", "t"))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("連續失敗次數");
        assertThatThrownBy(() -> mail.generate(MailType.HSM_HEALTH, null, Map.of("時間", "t", "連續失敗次數", "3", "多的", "x"))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aMissingTemplateRowIsCreatedOnTheSpotAndALongSubjectFitsBothDatabases() throws Exception {
        Cookie in = signIn();
        // 產生出來的信對應用程式帳號是只能新增的，清掉要用擁有者帳號
        org.springframework.jdbc.core.JdbcTemplate owner = new org.springframework.jdbc.core.JdbcTemplate(db().dataSource(tw.bsos.hsmsigning.support.TestDb.OWNER));
        owner.update("delete from custody.mail_message_recipient where message_id in (select id from custody.mail_message where notification_id = 'hsm-health')");
        owner.update("delete from custody.mail_message where notification_id = 'hsm-health'");
        owner.update("delete from custody.mail_notification_recipient where notification_id = 'hsm-health'");
        owner.update("delete from custody.mail_notification where id = 'hsm-health'");
        assertThat(mail.generate(MailType.HSM_HEALTH, null, Map.of("時間", "t", "連續失敗次數", "3"))).as("範本列不存在時現場補上預設（沒有收件人，所以不產生）").isFalse();
        assertThat(app().queryForObject("select count(*) from custody.mail_notification where id = 'hsm-health'", Integer.class)).isEqualTo(1);
        setRecipients("hsm-health", "oncall@bank.example");
        assertThat(mail.generate(MailType.HSM_HEALTH, null, Map.of("時間", "t", "連續失敗次數", "3"))).isTrue();

        patchTemplate(in, "hsm-health", "{\"subject\":\"{{時間}}\"}");
        mail.generate(MailType.HSM_HEALTH, null, Map.of("時間", "😀".repeat(400), "連續失敗次數", "3"));
        String subject = app().queryForList("select subject from custody.mail_message where notification_id = 'hsm-health'", String.class).stream().filter(x -> x.startsWith("😀")).findFirst().orElseThrow();
        assertThat(subject.getBytes(java.nio.charset.StandardCharsets.UTF_8).length).as("SQL Server 的主旨欄位以位元組算 900").isLessThanOrEqualTo(900);
        assertThat(subject.codePointCount(0, subject.length())).isLessThanOrEqualTo(300);
        assertThat(subject).endsWith("…");
    }

    /** 寄信功能預設關閉：信只產生、不寄出，後台看得到但不能寄測試信。開啟時的行為在 AbstractMailDeliveryTest。 */
    @Test
    void withSendingOffMailIsOnlyStoredAndTheAdminSeesSendingIsOff() throws Exception {
        setRecipients("hsm-health", "ops@bank.example");
        assertThat(mail.generateOnce(MailType.HSM_HEALTH, null, "off:" + hex(8), Map.of("時間", "t", "連續失敗次數", "3"))).isTrue();
        assertThat(app().queryForObject("select count(*) from custody.mail_delivery", Integer.class)).as("沒有寄送列，之後開啟也不會補寄").isZero();

        Cookie in = signIn();
        assertThat(systemHealth(in).get("mailDelivery").isNull()).isTrue();
        JsonNode list = body(mvc.perform(admin(get("/admin/mail-notifications"), in)).andReturn());
        assertThat(list.get("sendingEnabled").asBoolean()).isFalse();
        assertThat(list.get("smtp").isNull()).as("關閉時不給設定").isTrue();
        assertThat(list.get("data").get(0).get("failedLast7Days").isNull()).isTrue();
        assertThat(body(mvc.perform(admin(get("/admin/mail-deliveries"), in)).andReturn()).get("data")).isEmpty();

        MvcResult test = mvc.perform(admin(post("/admin/mail-notifications/test").contentType(MediaType.APPLICATION_JSON).content("{\"email\":\"a@bank.example\"}"), in)).andReturn();
        assertThat(status(test)).isEqualTo(409);
        assertThat(errorCode(test)).isEqualTo("MAIL_SENDING_DISABLED");
        assertThat(logRows("MAIL_TEST_SEND", "ok") + logRows("MAIL_TEST_SEND", "failed")).isZero();
    }

    @Test
    void theReminderDaysAreSortedAndDeduplicatedAndAWrongReminderOrDeniedLimitSettingStopsTheService() {
        assertThat(MailJobs.normalizeDays(new int[] {7, 30, 0, 7})).containsExactly(0, 7, 30);
        assertThatThrownBy(() -> MailJobs.normalizeDays(new int[] {})).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MailJobs.normalizeDays(new int[] {30, -1})).isInstanceOf(IllegalArgumentException.class);
        assertThat(MailJobs.checkDeniedLimit(1)).isEqualTo(1);
        assertThatThrownBy(() -> MailJobs.checkDeniedLimit(0)).isInstanceOf(IllegalArgumentException.class);
    }
}
