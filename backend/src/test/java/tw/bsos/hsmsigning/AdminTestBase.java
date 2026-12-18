package tw.bsos.hsmsigning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.time.Duration;
import java.time.Instant;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import jakarta.servlet.http.Cookie;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tw.bsos.hsmsigning.admin.AdminAuthService.Principal;
import tw.bsos.hsmsigning.admin.AdminBootstrap;
import tw.bsos.hsmsigning.admin.AdminGate;
import tw.bsos.hsmsigning.admin.PendingChangeService;
import tw.bsos.hsmsigning.admin.Totp;
import tw.bsos.hsmsigning.admin.TotpCrypto;
import tw.bsos.hsmsigning.support.TestDb;

/** 後台測試共用的輔助方法：種管理員、登入、讀回應、操作紀錄。沒有測試案例。 */
abstract class AdminTestBase extends ClientApiTestBase {
    static final JsonMapper JSON = JsonMapper.builder().build();
    static final String INITIAL = "Initial-Pass-2026";
    static final String PASSWORD = "Sign-Demo-2026";
    static final String NEW_PASSWORD = "Brand-New-Pass-2027";

    @Autowired TotpCrypto crypto;
    @Autowired AdminGate gate;
    @Autowired AdminBootstrap bootstrap;
    @Autowired TransactionTemplate tx;
    @Autowired PendingChangeService pendingChanges;

    String secret;   // 已綁定帳號的驗證器密鑰
    long logBase;    // 操作紀錄只增不減，每個測試只看自己開始之後新增的

    @BeforeEach
    void cleanAdmin() {
        JdbcTemplate owner = new JdbcTemplate(db().dataSource(TestDb.OWNER));
        owner.update("delete from custody.admin_session");
        owner.update("delete from custody.admin_rescue_code");
        owner.update("delete from custody.admin_account");
        secret = null;
        logBase = app().queryForObject("select coalesce(max(seq), 0) from custody.admin_log", Long.class);
    }

    /** 還沒綁定驗證器、持有一次性初始密碼的 admin。 */
    void seedUnbound(Instant expiresAt) {
        app().update("insert into custody.admin_account (username, display_name, password_hash, initial_password_expires_at) values ('admin', '系統管理員', ?, ?)",
            hasher.hash(INITIAL), at(expiresAt));
    }

    /** 已綁定驗證器的 admin。 */
    void seedBound() {
        secret = Totp.generateSecret();
        app().update("""
            insert into custody.admin_account (username, display_name, password_hash, totp_secret_enc, totp_key_version, password_changed_at)
            values ('admin', '系統管理員', ?, ?, 1, ?)""", hasher.hash(PASSWORD), crypto.encrypt(secret, "totp:admin"), at(clock.instant()));
    }

    String code(String s) {
        return Totp.code(s, Totp.stepAt(clock.millis()));
    }

    void advance(Duration d) {
        clock.set(clock.instant().plus(d));
    }

    /** 撥過冷卻期（預設 24 小時）再套用到期的變更。閒置 15 分鐘會登出，回傳重新登入的 cookie（要先 seedBound）。 */
    Cookie afterCooldown() throws Exception {
        advance(Duration.ofHours(24).plusSeconds(1));
        pendingChanges.applyDue();
        return loginFully(PASSWORD);
    }

    MockHttpServletRequestBuilder admin(MockHttpServletRequestBuilder b, Cookie cookie) {
        b.header("X-Custody-Admin", "1");
        if (cookie != null) b.cookie(cookie);
        return b;
    }

    MockHttpServletRequestBuilder json(String path, String body, Cookie cookie) {
        return admin(post(path).contentType(MediaType.APPLICATION_JSON).content(body), cookie);
    }

    MvcResult login(String password) throws Exception {
        return mvc.perform(json("/admin/login", "{\"username\":\"admin\",\"password\":\"" + password + "\"}", null)).andReturn();
    }

    JsonNode body(MvcResult r) throws Exception {
        return JSON.readTree(r.getResponse().getContentAsString());
    }

    Cookie cookieOf(MvcResult r) {
        return r.getResponse().getCookie("custody_admin");
    }

    /** 密碼與驗證碼都通過，回登入後的 cookie。 */
    Cookie loginFully(String password) throws Exception {
        MvcResult step1 = login(password);
        assertThat(step1.getResponse().getStatus()).as(step1.getResponse().getContentAsString()).isEqualTo(200);
        MvcResult step2 = mvc.perform(json("/admin/login/verify", "{\"code\":\"" + code(secret) + "\"}", cookieOf(step1))).andReturn();
        assertThat(step2.getResponse().getStatus()).as(step2.getResponse().getContentAsString()).isEqualTo(200);
        return cookieOf(step2);
    }

    int status(MvcResult r) {
        return r.getResponse().getStatus();
    }

    String errorCode(MvcResult r) throws Exception {
        return body(r).get("error").get("code").asString();
    }

    int sessionStatus(Cookie c) throws Exception {
        return status(mvc.perform(admin(get("/admin/session"), c)).andReturn());
    }

    Principal principal() {
        String hash = hex(64);
        return new Principal("admin", "系統管理員", hash, "127.0.0.1");
    }

    int logRows(String action, String result) {
        return app().queryForObject("select count(*) from custody.admin_log where seq > ? and action = ? and result = ?", Integer.class, logBase, action, result);
    }

}
