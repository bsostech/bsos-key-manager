package tw.bsos.hsmsigning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import jakarta.servlet.http.Cookie;
import tools.jackson.databind.JsonNode;
import tw.bsos.hsmsigning.admin.AdminAuthService.Principal;
import tw.bsos.hsmsigning.admin.AdminException;
import tw.bsos.hsmsigning.admin.AdminGate;
import tw.bsos.hsmsigning.security.Argon2idHasher;

/** 後台管理員登入、鎖定、閒置登出、初始密碼、密碼閘門；同一組檢查對每個資料庫各跑一遍。 */
abstract class AbstractAdminAuthTest extends AdminTestBase {
    /** 讓鎖定剛好落在慢雜湊的期間：下一次 hash() 被呼叫時先把帳號鎖住，再照常算。 */
    @MockitoSpyBean Argon2idHasher spiedHasher;
    @Autowired @Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping mappings;

    private static final String ANY_PATH_VARIABLE = "no-such-id";

    /** 每個後台的讀取端點都要先驗登入：從實際註冊的路由列出來，之後新增的端點也會被檢查到。 */
    @Test
    void everyAdminReadEndpointNeedsASession() throws Exception {
        TreeSet<String> paths = new TreeSet<>();
        mappings.getHandlerMethods().forEach((info, method) -> {
            if (!info.getMethodsCondition().getMethods().contains(RequestMethod.GET)) return;
            for (String pattern : info.getPatternValues()) {
                if (!pattern.startsWith("/admin/")) continue;
                paths.add(pattern.replaceAll("\\{[^}]+}", ANY_PATH_VARIABLE));   // {requestId} 這類路徑參數換成任意值
            }
        });
        assertThat(paths).as("確認真的列到了端點").contains("/admin/call-logs", "/admin/call-logs/" + ANY_PATH_VARIABLE, "/admin/mail-deliveries", "/admin/rescue", "/admin/session");
        for (String path : paths) {
            MvcResult r = mvc.perform(get(path)).andReturn();
            assertThat(status(r)).as(path).isEqualTo(401);
            assertThat(errorCode(r)).as(path).isEqualTo("UNAUTHENTICATED");
        }
    }

    @Test
    void firstLoginBindsTheAuthenticatorSetsANewPasswordAndKillsTheInitialPassword() throws Exception {
        seedUnbound(clock.instant().plus(Duration.ofHours(24)));
        MvcResult step1 = login(INITIAL);
        assertThat(status(step1)).isEqualTo(200);
        JsonNode first = body(step1);
        assertThat(first.get("next").asString()).isEqualTo("enroll");
        String newSecret = first.get("secret").asString();
        assertThat(first.get("otpauth").asString()).startsWith("otpauth://totp/BSOS%20Key%20Manager:admin?").contains(newSecret).contains("&issuer=BSOS%20Key%20Manager&");
        assertThat(sessionStatus(cookieOf(step1))).as("還沒綁定完成不能用").isEqualTo(401);

        MvcResult weak = mvc.perform(json("/admin/login/verify", "{\"code\":\"" + code(newSecret) + "\",\"newPassword\":\"short\"}", cookieOf(step1))).andReturn();
        assertThat(status(weak)).isEqualTo(400);
        assertThat(errorCode(weak)).isEqualTo("INVALID_PASSWORD");
        MvcResult same = mvc.perform(json("/admin/login/verify", "{\"code\":\"" + code(newSecret) + "\",\"newPassword\":\"" + INITIAL + "\"}", cookieOf(step1))).andReturn();
        assertThat(status(same)).as("新密碼不可與初始密碼相同").isEqualTo(400);

        MvcResult step2 = mvc.perform(json("/admin/login/verify", "{\"code\":\"" + code(newSecret) + "\",\"newPassword\":\"" + NEW_PASSWORD + "\"}", cookieOf(step1))).andReturn();
        assertThat(status(step2)).as(step2.getResponse().getContentAsString()).isEqualTo(200);
        assertThat(cookieOf(step2).getValue()).as("驗證碼通過後換新權杖").isNotEqualTo(cookieOf(step1).getValue());
        assertThat(cookieOf(step2).isHttpOnly()).isTrue();
        assertThat(cookieOf(step2).getSecure()).isTrue();
        assertThat(sessionStatus(cookieOf(step2))).isEqualTo(200);
        assertThat(sessionStatus(cookieOf(step1))).as("舊權杖作廢").isEqualTo(401);

        // 初始密碼用過一次就失效，之後只認新密碼
        assertThat(status(login(INITIAL))).isEqualTo(401);
        assertThat(status(login(NEW_PASSWORD))).isEqualTo(200);
        assertThat(logRows("MFA_ENROLL", "ok")).isEqualTo(1);
    }

    @Test
    void anotherBrowserLogsInWithPasswordAndCodeAndNeverSeesEnrollmentAgain() throws Exception {
        seedBound();
        MvcResult step1 = login(PASSWORD);
        assertThat(body(step1).get("next").asString()).isEqualTo("verify");
        assertThat(body(step1).has("secret")).isFalse();
        advance(Duration.ofSeconds(60));
        Cookie in = loginFully(PASSWORD);
        assertThat(sessionStatus(in)).isEqualTo(200);
        assertThat(body(mvc.perform(admin(get("/admin/session"), in)).andReturn()).get("idleTimeoutMinutes").asInt()).isEqualTo(15);
    }

    @Test
    void whenOneEnrollmentFinishesTheOtherPendingLoginsAreGone() throws Exception {
        seedUnbound(clock.instant().plus(Duration.ofHours(24)));
        MvcResult a = login(INITIAL), b = login(INITIAL);
        String secretA = body(a).get("secret").asString();
        MvcResult done = mvc.perform(json("/admin/login/verify", "{\"code\":\"" + code(secretA) + "\",\"newPassword\":\"" + NEW_PASSWORD + "\"}", cookieOf(a))).andReturn();
        assertThat(status(done)).isEqualTo(200);
        assertThat(app().queryForObject("select count(*) from custody.admin_session", Integer.class)).as("只剩剛登入的這一個").isEqualTo(1);
        advance(Duration.ofSeconds(60));
        MvcResult late = mvc.perform(json("/admin/login/verify", "{\"code\":\"" + code(body(b).get("secret").asString()) + "\",\"newPassword\":\"Other-New-Pass-2027\"}", cookieOf(b))).andReturn();
        assertThat(status(late)).as("後到的不能蓋掉先綁定完成的密碼與密鑰").isEqualTo(401);
        assertThat(status(login(NEW_PASSWORD))).isEqualTo(200);
        assertThat(status(login("Other-New-Pass-2027"))).isEqualTo(401);
    }

    @Test
    void anExpiredInitialPasswordCannotBeUsed() throws Exception {
        seedUnbound(clock.instant().plus(Duration.ofHours(24)));
        advance(Duration.ofHours(24).plusSeconds(1));
        MvcResult r = login(INITIAL);
        assertThat(status(r)).isEqualTo(401);
        assertThat(errorCode(r)).isEqualTo("INITIAL_PASSWORD_EXPIRED");
        assertThat(cookieOf(r) == null || cookieOf(r).getValue().isEmpty()).as("不發新的登入狀態").isTrue();
    }

    @Test
    void theInitialPasswordIsStillSingleUseIfTheCodeStepWasNeverFinished() throws Exception {
        seedUnbound(clock.instant().plus(Duration.ofHours(24)));
        MvcResult step1 = login(INITIAL);
        advance(Duration.ofMinutes(6));   // 暫時狀態只有 5 分鐘
        MvcResult late = mvc.perform(json("/admin/login/verify", "{\"code\":\"000000\",\"newPassword\":\"" + NEW_PASSWORD + "\"}", cookieOf(step1))).andReturn();
        assertThat(status(late)).isEqualTo(401);
        assertThat(status(login(INITIAL))).as("沒綁定成功，初始密碼還在有效期內可以重來").isEqualTo(200);
    }

    @Test
    void anIdleSessionIsLoggedOutAfter15MinutesAndActivityKeepsItAlive() throws Exception {
        seedBound();
        Cookie in = loginFully(PASSWORD);
        advance(Duration.ofMinutes(14));
        assertThat(sessionStatus(in)).isEqualTo(200);   // 有活動，重新計時
        advance(Duration.ofMinutes(14));
        assertThat(sessionStatus(in)).isEqualTo(200);
        advance(Duration.ofMinutes(15).plusSeconds(1));
        MvcResult expired = mvc.perform(admin(get("/admin/session"), in)).andReturn();
        assertThat(status(expired)).isEqualTo(401);
        assertThat(errorCode(expired)).isEqualTo("SESSION_EXPIRED");
        assertThat(app().queryForObject("select count(*) from custody.admin_log where seq > ? and action = 'LOGOUT' and detail like '%閒置%'", Integer.class, logBase)).isEqualTo(1);
        assertThat(sessionStatus(in)).isEqualTo(401);
    }

    @Test
    void aSessionUsedFromAnotherIpIsLoggedOut() throws Exception {
        seedBound();
        Cookie in = loginFully(PASSWORD);   // 從 127.0.0.1 登入
        MvcResult sameAddress = mvc.perform(admin(get("/admin/session"), in).with(r -> { r.setRemoteAddr("::ffff:127.0.0.1"); return r; })).andReturn();
        assertThat(status(sameAddress)).as("同一個位址的 IPv6 寫法不算換 IP").isEqualTo(200);
        MvcResult elsewhere = mvc.perform(admin(get("/admin/session"), in).with(r -> { r.setRemoteAddr("10.20.30.99"); return r; })).andReturn();
        assertThat(status(elsewhere)).isEqualTo(401);
        assertThat(errorCode(elsewhere)).isEqualTo("SESSION_IP_CHANGED");
        assertThat(app().queryForObject("select count(*) from custody.admin_log where seq > ? and action = 'LOGOUT' and detail like '%來源 IP%'", Integer.class, logBase)).isEqualTo(1);
        assertThat(sessionStatus(in)).as("回到原本的 IP 也不能再用，要重新登入").isEqualTo(401);
    }

    @Test
    void failuresOfAllKindsShareOneBudgetThenLockAndSignEveryoneOutAndUnlockAfter15Minutes() throws Exception {
        seedBound();
        Cookie in = loginFully(PASSWORD);
        advance(Duration.ofSeconds(60));

        MvcResult wrongCurrent = mvc.perform(json("/admin/password", "{\"current\":\"Wrong-Pass-1234\",\"next\":\"" + NEW_PASSWORD + "\"}", in)).andReturn();
        assertThat(status(wrongCurrent)).isEqualTo(401);                       // 1：改密碼時目前密碼輸錯
        assertThat(status(login("Wrong-Pass-1234"))).isEqualTo(401);           // 2：登入密碼錯
        MvcResult step1 = login(PASSWORD);
        assertThat(status(mvc.perform(json("/admin/login/verify", "{\"code\":\"000000\"}", cookieOf(step1))).andReturn())).isEqualTo(401);   // 3：驗證碼錯
        assertThat(status(login("Wrong-Pass-1234"))).isEqualTo(401);           // 4
        assertThat(logRows("PASSWORD_CHANGE", "failed")).as("密碼驗錯留一筆操作紀錄").isEqualTo(1);

        assertThat(sessionStatus(in)).as("還沒鎖定，原本的登入還在").isEqualTo(200);
        assertThatThrownByGate(() -> gate.requireSecondFactor(principal(), "000000", tw.bsos.hsmsigning.admin.AdminAction.RESCUE_REGENERATE), 423);   // 5：再驗 6 位數錯，剛好鎖住

        assertThat(sessionStatus(in)).as("鎖定就登出").isEqualTo(401);
        MvcResult locked = login(PASSWORD);   // 密碼正確也不行
        assertThat(status(locked)).isEqualTo(423);
        assertThat(errorCode(locked)).isEqualTo("ACCOUNT_LOCKED");
        assertThat(body(locked).get("lockedUntil").asString()).isNotEmpty();

        advance(Duration.ofMinutes(15).plusSeconds(1));
        assertThat(sessionStatus(loginFully(PASSWORD))).as("15 分鐘後自動解鎖").isEqualTo(200);
    }

    @Test
    void failuresOlderThanTheWindowDoNotAdd() throws Exception {
        seedBound();
        for (int i = 0; i < 4; i++) assertThat(status(login("Wrong-Pass-1234"))).isEqualTo(401);
        advance(Duration.ofMinutes(16));
        for (int i = 0; i < 4; i++) assertThat(status(login("Wrong-Pass-1234"))).as("窗口已過，從頭算").isEqualTo(401);
        assertThat(status(login("Wrong-Pass-1234"))).as("這個窗口的第 5 次才鎖").isEqualTo(423);
    }

    @Test
    void theGateCountsAndLogsEvenWhenTheBusinessTransactionRollsBack() {
        seedBound();
        tx.execute(s -> {
            assertThatThrownByGate(() -> gate.requirePassword(principal(), "Wrong-Pass-1234", tw.bsos.hsmsigning.admin.AdminAction.API_KEY_REVOKE, "key_x", "測試金鑰"), 401);
            s.setRollbackOnly();   // 業務交易失敗回滾
            return null;
        });
        assertThat(logRows("API_KEY_REVOKE", "failed")).as("失敗紀錄不跟著回滾").isEqualTo(1);
        assertThat(app().queryForObject("select failure_count from custody.admin_account where username = 'admin'", Integer.class)).isEqualTo(1);
    }

    @Test
    void theSameCodeCannotBeUsedTwice() throws Exception {
        seedBound();
        String used = code(secret);
        MvcResult a = login(PASSWORD);
        assertThat(status(mvc.perform(json("/admin/login/verify", "{\"code\":\"" + used + "\"}", cookieOf(a))).andReturn())).isEqualTo(200);
        MvcResult b = login(PASSWORD);
        MvcResult replay = mvc.perform(json("/admin/login/verify", "{\"code\":\"" + used + "\"}", cookieOf(b))).andReturn();
        assertThat(status(replay)).as("同一組驗證碼重放").isEqualTo(401);
        assertThat(errorCode(replay)).isEqualTo("INVALID_CODE");
        advance(Duration.ofSeconds(30));
        assertThat(status(mvc.perform(json("/admin/login/verify", "{\"code\":\"" + code(secret) + "\"}", cookieOf(b))).andReturn())).isEqualTo(200);
    }

    @Test
    void theAuthenticatorSecretIsNotStoredInPlaintext() throws Exception {
        seedUnbound(clock.instant().plus(Duration.ofHours(24)));
        String newSecret = body(login(INITIAL)).get("secret").asString();
        Cookie pending = null;
        MvcResult step1 = login(INITIAL);
        String secret2 = body(step1).get("secret").asString();
        mvc.perform(json("/admin/login/verify", "{\"code\":\"" + code(secret2) + "\",\"newPassword\":\"" + NEW_PASSWORD + "\"}", cookieOf(step1)));
        byte[] stored = app().queryForObject("select totp_secret_enc from custody.admin_account where username = 'admin'", byte[].class);
        assertThat(stored).isNotNull();
        assertThat(new String(stored, java.nio.charset.StandardCharsets.ISO_8859_1)).doesNotContain(secret2).doesNotContain(newSecret);
        assertThat(crypto.decrypt(stored, "totp:admin")).isEqualTo(secret2);
        assertThat(pending).isNull();
    }

    @Test
    void afterChangingThePasswordTheOldOneNoLongerWorksAndOtherSessionsAreGone() throws Exception {
        seedBound();
        Cookie first = loginFully(PASSWORD);
        advance(Duration.ofSeconds(60));
        Cookie second = loginFully(PASSWORD);

        MvcResult weak = mvc.perform(json("/admin/password", "{\"current\":\"" + PASSWORD + "\",\"next\":\"short\"}", second)).andReturn();
        assertThat(status(weak)).isEqualTo(400);
        assertThat(app().queryForObject("select failure_count from custody.admin_account where username = 'admin'", Integer.class)).as("新密碼不合規則不計入鎖定").isZero();

        MvcResult changed = mvc.perform(json("/admin/password", "{\"current\":\"" + PASSWORD + "\",\"next\":\"" + NEW_PASSWORD + "\"}", second)).andReturn();
        assertThat(status(changed)).as(changed.getResponse().getContentAsString()).isEqualTo(200);
        assertThat(sessionStatus(first)).as("其他登入狀態作廢").isEqualTo(401);
        assertThat(sessionStatus(second)).as("舊權杖作廢").isEqualTo(401);
        assertThat(sessionStatus(cookieOf(changed))).as("目前這次換新權杖").isEqualTo(200);

        assertThat(status(login(PASSWORD))).as("舊密碼登不進去").isEqualTo(401);
        assertThat(status(login(NEW_PASSWORD))).isEqualTo(200);
        assertThat(logRows("PASSWORD_CHANGE", "ok")).isEqualTo(1);
    }

    @Test
    void postsWithoutTheCustomHeaderOrFromAnotherOriginAreRejected() throws Exception {
        seedBound();
        MvcResult noHeader = mvc.perform(post("/admin/login").contentType(MediaType.APPLICATION_JSON).content("{\"username\":\"admin\",\"password\":\"" + PASSWORD + "\"}")).andReturn();
        assertThat(status(noHeader)).isEqualTo(403);
        assertThat(errorCode(noHeader)).isEqualTo("CSRF_REJECTED");
        MvcResult otherOrigin = mvc.perform(json("/admin/login", "{\"username\":\"admin\",\"password\":\"" + PASSWORD + "\"}", null).header("Origin", "https://evil.example")).andReturn();
        assertThat(status(otherOrigin)).isEqualTo(403);
        assertThat(app().queryForObject("select count(*) from custody.admin_session", Integer.class)).isZero();
    }

    @Test
    void unknownAccountsGetTheSameAnswerAndOnlyALogRow() throws Exception {
        seedBound();
        MvcResult r = mvc.perform(json("/admin/login", "{\"username\":\"nobody\",\"password\":\"x\"}", null)).andReturn();
        assertThat(status(r)).isEqualTo(401);
        assertThat(errorCode(r)).isEqualTo("INVALID_CREDENTIALS");
        Map<String, Object> row = app().queryForMap("select admin, detail from custody.admin_log where seq > ? and action = 'LOGIN_FAILED'", logBase);
        assertThat(row.get("admin")).isEqualTo("（未知帳號）");
        assertThat(String.valueOf(row.get("detail"))).doesNotContain("nobody");
    }

    /** 含 NUL 字元的帳號當成不存在的帳號：回應、紀錄都相同，不算到相近的真實帳號頭上，密碼或重設碼正確也不放行。 */
    @Test
    void anAccountNameWithANulCharacterIsTreatedAsAnUnknownAccount() throws Exception {
        String resetCode = enrollWithKit().kit().get("resetCode").asString();
        for (String[] c : new String[][] {
            {"/admin/login", "\"password\":\"" + NEW_PASSWORD + "\"", "INVALID_CREDENTIALS"},
            {"/admin/password-reset", "\"resetCode\":\"" + resetCode + "\"", "INVALID_RESET_CODE"}}) {
            JsonNode unknown = body(mvc.perform(json(c[0], "{\"username\":\"nobody\"," + c[1] + "}", null)).andReturn()).get("error");
            assertThat(unknown.get("code").asString()).isEqualTo(c[2]);
            long before = app().queryForObject("select max(seq) from custody.admin_log", Long.class);
            List<String> names = List.of("admin\\u0000", "\\u0000admin", "ad\\u0000min", "nobody\\u0000", "\\u0000", "admin\\u0000");   // 超過鎖定的 5 次
            for (String name : names) {
                MvcResult r = mvc.perform(json(c[0], "{\"username\":\"" + name + "\"," + c[1] + "}", null)).andReturn();
                assertThat(status(r)).as(c[0] + " " + name).isEqualTo(401);
                assertThat(body(r).get("error")).as("跟不存在的帳號同一個回應").isEqualTo(unknown);
                assertThat(cookieOf(r)).isNull();
            }
            List<Map<String, Object>> rows = app().queryForList("select admin, action, result, detail from custody.admin_log where seq >= ? order by seq", before);
            assertThat(rows).as("每次各留一筆，內容跟不存在的帳號相同").hasSize(names.size() + 1);
            assertThat(rows).allSatisfy(row -> assertThat(row).isEqualTo(rows.get(0)));
        }
        assertThat(app().queryForObject("select failure_count from custody.admin_account where username = 'admin'", Integer.class)).as("不計入 admin 的失敗次數").isZero();
        assertThat(status(login(NEW_PASSWORD))).as("admin 沒有被鎖住").isEqualTo(200);
    }

    @Test
    void logoutEndsTheSession() throws Exception {
        seedBound();
        Cookie in = loginFully(PASSWORD);
        assertThat(status(mvc.perform(json("/admin/logout", "{}", in)).andReturn())).isEqualTo(200);
        assertThat(sessionStatus(in)).isEqualTo(401);
        assertThat(logRows("LOGOUT", "ok")).isEqualTo(1);
    }

    @Test
    void aLateAnswerForADeadLoginLeavesTheCookieAloneSoTheNewLoginSurvives() throws Exception {
        seedBound();
        Cookie old = loginFully(PASSWORD);
        advance(Duration.ofMinutes(15).plusSeconds(1));   // 上一次登入閒置逾時
        Cookie current = loginFully(PASSWORD);
        // 上一次登入留在路上的請求這時才到：瀏覽器收到清 cookie 的標頭，刪掉的會是同名的、新登入的那個
        MvcResult late = mvc.perform(admin(get("/admin/session"), old)).andReturn();
        assertThat(status(late)).isEqualTo(401);
        assertThat(errorCode(late)).isEqualTo("SESSION_EXPIRED");
        assertThat(late.getResponse().getHeader("Set-Cookie")).isNull();
        MvcResult unknown = mvc.perform(admin(get("/admin/session"), new Cookie("custody_admin", hex(64)))).andReturn();
        assertThat(errorCode(unknown)).isEqualTo("UNAUTHENTICATED");
        assertThat(unknown.getResponse().getHeader("Set-Cookie")).isNull();
        assertThat(sessionStatus(current)).isEqualTo(200);
        // 登出是這個瀏覽器自己要求的，照樣清
        MvcResult out = mvc.perform(json("/admin/logout", "{}", current)).andReturn();
        assertThat(cookieOf(out).getMaxAge()).isZero();
    }

    @Test
    void bootstrapCreatesReseedsAndLeavesABoundAccountAlone() throws Exception {
        assertThat(bootstrap.ensureAdmin("")).as("沒設定初始密碼就不建立").isFalse();
        assertThat(app().queryForObject("select count(*) from custody.admin_account", Integer.class)).isZero();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> bootstrap.ensureAdmin("weak")).isInstanceOf(IllegalStateException.class);

        assertThat(bootstrap.ensureAdmin(INITIAL)).isTrue();
        assertThat(bootstrap.ensureAdmin(INITIAL)).as("還在有效期內不動").isFalse();
        assertThat(status(login(INITIAL))).isEqualTo(200);

        advance(Duration.ofHours(25));
        assertThat(status(login(INITIAL))).isEqualTo(401);
        assertThat(bootstrap.ensureAdmin("Another-Initial-2026")).as("尚未綁定且過期：重新發放").isTrue();
        assertThat(status(login("Another-Initial-2026"))).isEqualTo(200);

        int seeded = app().queryForObject("select count(*) from custody.admin_log where seq > ? and action = 'ADMIN_SEED'", Integer.class, logBase);
        cleanAdmin();
        seedBound();
        advance(Duration.ofHours(48));
        assertThat(bootstrap.ensureAdmin("Yet-Another-2026")).as("已綁定驗證器的帳號不看環境變數").isFalse();
        assertThat(status(login("Yet-Another-2026"))).isEqualTo(401);
        assertThat(seeded).as("建立一次、重新發放一次").isEqualTo(2);
    }

    @Test
    void backupAdminIsSeparateAndRevokedWhenTurnedOff() throws Exception {
        bootstrap.revokeBackupAdmin();   // 沒開：帳號不存在就什麼都不做
        assertThat(bootstrap.ensureBackupAdmin("")).as("開了但沒有初始密碼也不建立").isFalse();
        assertThat(app().queryForObject("select count(*) from custody.admin_account where username = 'backup'", Integer.class)).isZero();

        seedBound();   // admin 已綁定（this.secret 是 admin 的驗證器密鑰）
        assertThat(bootstrap.ensureBackupAdmin("Backup-Initial-2026")).isTrue();
        assertThat(bootstrap.ensureBackupAdmin("Backup-Initial-2026")).as("還在有效期內不動").isFalse();

        // 備援管理員自己綁定驗證器，拿到自己的救援信封
        MvcResult step1 = backupLogin("Backup-Initial-2026");
        assertThat(status(step1)).as(step1.getResponse().getContentAsString()).isEqualTo(200);
        String backupSecret = body(step1).get("secret").asString();
        MvcResult step2 = mvc.perform(json("/admin/login/verify", "{\"code\":\"" + code(backupSecret) + "\",\"newPassword\":\"" + NEW_PASSWORD + "\"}", cookieOf(step1))).andReturn();
        assertThat(status(step2)).as(step2.getResponse().getContentAsString()).isEqualTo(200);
        assertThat(body(step2).get("rescueKit")).isNotNull();
        Cookie backupCookie = cookieOf(step2);
        assertThat(app().queryForObject("select count(*) from custody.admin_rescue_code where username = 'backup'", Integer.class)).isEqualTo(9);

        // 兩個帳號同時登入；備援管理員被鎖住不影響 admin
        Cookie adminCookie = loginFully(PASSWORD);
        for (int i = 0; i < 5; i++) backupLogin("Wrong-Password-2026");
        assertThat(status(backupLogin(NEW_PASSWORD))).isEqualTo(423);
        assertThat(sessionStatus(backupCookie)).as("鎖定即強制登出").isEqualTo(401);
        assertThat(sessionStatus(adminCookie)).isEqualTo(200);
        assertThat(app().queryForObject("select locked_until from custody.admin_account where username = 'admin'", java.sql.Timestamp.class)).isNull();

        // 關掉：備援管理員的登入要件全部作廢（鎖定也清掉，帳號仍然登不進去），admin 不受影響；再關一次不重複記錄
        bootstrap.revokeBackupAdmin();
        bootstrap.revokeBackupAdmin();
        assertThat(logRows("ADMIN_DISABLE", "ok")).isEqualTo(1);
        assertThat(status(backupLogin(NEW_PASSWORD))).isEqualTo(401);
        assertThat(app().queryForObject("select count(*) from custody.admin_rescue_code where username = 'backup'", Integer.class)).isZero();
        assertThat(app().queryForObject("select count(*) from custody.admin_session where username = 'backup'", Integer.class)).isZero();
        assertThat(sessionStatus(adminCookie)).isEqualTo(200);

        // 重新開啟：部署設定還留著作廢前那組初始密碼時不發（前一個綁定的人也知道它）
        assertThat(bootstrap.ensureBackupAdmin("Backup-Initial-2026")).as("同一組初始密碼不重發").isFalse();
        assertThat(status(backupLogin("Backup-Initial-2026"))).isEqualTo(401);

        // 換一組新的：跟新帳號一樣重新發初始密碼，要重新綁定
        assertThat(bootstrap.ensureBackupAdmin("Backup-Again-2026")).isTrue();
        MvcResult again = backupLogin("Backup-Again-2026");
        assertThat(status(again)).isEqualTo(200);
        assertThat(body(again).get("next").asString()).isEqualTo("enroll");
    }

    MvcResult backupLogin(String password) throws Exception {
        return mvc.perform(json("/admin/login", "{\"username\":\"backup\",\"password\":\"" + password + "\"}", null)).andReturn();
    }

    /** 首次登入並綁定驗證器，回登入後的 cookie 與信封明文；this.secret 是新綁定的驗證器密鑰。 */
    record Enrolled(Cookie cookie, JsonNode kit) {}

    Enrolled enrollWithKit() throws Exception {
        seedUnbound(clock.instant().plus(Duration.ofHours(24)));
        MvcResult step1 = login(INITIAL);
        secret = body(step1).get("secret").asString();
        MvcResult step2 = mvc.perform(json("/admin/login/verify", "{\"code\":\"" + code(secret) + "\",\"newPassword\":\"" + NEW_PASSWORD + "\"}", cookieOf(step1))).andReturn();
        assertThat(status(step2)).as(step2.getResponse().getContentAsString()).isEqualTo(200);
        return new Enrolled(cookieOf(step2), body(step2).get("rescueKit"));
    }

    /** 下一組驗證碼：同一組只能用一次，所以先把時間撥過一個時間步。 */
    String nextCode(String s) {
        advance(Duration.ofSeconds(31));
        return code(s);
    }

    String backup(JsonNode kit, int i) {
        return kit.get("backupCodes").get(i).asString();
    }

    MvcResult loginWithBackup(String password, String backupCode) throws Exception {
        MvcResult step1 = login(password);
        assertThat(status(step1)).isEqualTo(200);
        return mvc.perform(json("/admin/login/verify", "{\"backupCode\":\"" + backupCode + "\"}", cookieOf(step1))).andReturn();
    }

    @Test
    void enrollmentIssuesTheRescueKitOnceAndOnlyHashesAreStored() throws Exception {
        Enrolled e = enrollWithKit();
        assertThat(e.kit().get("backupCodes")).hasSize(8);
        for (JsonNode c : e.kit().get("backupCodes")) assertThat(c.asString()).matches("[A-Z2-9]{4}-[A-Z2-9]{4}");
        assertThat(e.kit().get("resetCode").asString()).matches("RST-[A-Z2-9]{5}-[A-Z2-9]{5}-[A-Z2-9]{5}-[A-Z2-9]{5}");
        List<String> hashes = app().queryForList("select code_hash from custody.admin_rescue_code where username = 'admin'", String.class);
        assertThat(hashes).hasSize(9).allMatch(h -> h.startsWith("$argon2id$"));
        for (JsonNode c : e.kit().get("backupCodes")) assertThat(String.join("", hashes)).doesNotContain(c.asString().replace("-", ""));
        assertThat(logRows("RESCUE_ISSUE", "ok")).as("第一套信封記為產生，不是重新產生").isEqualTo(1);
        assertThat(logRows("RESCUE_REGENERATE", "ok")).isZero();

        JsonNode rescue = body(mvc.perform(admin(get("/admin/rescue"), e.cookie())).andReturn());
        assertThat(rescue.get("remainingBackup").asInt()).isEqualTo(8);
        assertThat(rescue.get("resetAvailable").asBoolean()).isTrue();
        assertThat(rescue.get("regenerateAdvised").asBoolean()).isFalse();
    }

    @Test
    void aBackupCodeReplacesTheAuthenticatorOnceAndTheReminderAppears() throws Exception {
        Enrolled e = enrollWithKit();
        advance(Duration.ofSeconds(31));
        MvcResult in = loginWithBackup(NEW_PASSWORD, backup(e.kit(), 0));
        assertThat(status(in)).as(in.getResponse().getContentAsString()).isEqualTo(200);
        assertThat(body(in).get("usedBackupCode").asBoolean()).isTrue();
        assertThat(body(in).get("remainingBackup").asInt()).isEqualTo(7);
        assertThat(logRows("BACKUP_CODE_LOGIN", "ok")).isEqualTo(1);
        JsonNode session = body(mvc.perform(admin(get("/admin/session"), cookieOf(in))).andReturn());
        assertThat(session.get("rescue").get("regenerateAdvised").asBoolean()).as("用掉任何一組就提醒重新產生").isTrue();

        MvcResult again = loginWithBackup(NEW_PASSWORD, backup(e.kit(), 0));
        assertThat(status(again)).as("同一組備援碼用過就作廢").isEqualTo(401);
        assertThat(errorCode(again)).isEqualTo("INVALID_CODE");

        String sloppy = backup(e.kit(), 1).replace("-", "").toLowerCase();   // 抄寫時不分大小寫、不打連字號
        assertThat(status(loginWithBackup(NEW_PASSWORD, sloppy))).isEqualTo(200);
    }

    @Test
    void aBackupCodeCannotBeUsedToEnrollTheAuthenticator() throws Exception {
        seedUnbound(clock.instant().plus(Duration.ofHours(24)));
        MvcResult step1 = login(INITIAL);
        MvcResult r = mvc.perform(json("/admin/login/verify", "{\"backupCode\":\"AAAA-AAAA\",\"newPassword\":\"" + NEW_PASSWORD + "\"}", cookieOf(step1))).andReturn();
        assertThat(status(r)).isEqualTo(400);
    }

    @Test
    void forgotPasswordWithTheResetCodeAndTheAuthenticatorSetsANewPassword() throws Exception {
        Enrolled e = enrollWithKit();
        String resetCode = e.kit().get("resetCode").asString();
        MvcResult start = mvc.perform(json("/admin/password-reset", "{\"username\":\"admin\",\"resetCode\":\"" + resetCode + "\"}", null)).andReturn();
        assertThat(status(start)).as(start.getResponse().getContentAsString()).isEqualTo(200);
        assertThat(sessionStatus(cookieOf(start))).as("只通過重設碼還不算登入").isEqualTo(401);

        MvcResult weak = mvc.perform(json("/admin/login/verify", "{\"code\":\"" + nextCode(secret) + "\",\"newPassword\":\"short\"}", cookieOf(start))).andReturn();
        assertThat(status(weak)).isEqualTo(400);
        MvcResult done = mvc.perform(json("/admin/login/verify", "{\"code\":\"" + nextCode(secret) + "\",\"newPassword\":\"Reset-Pass-2028\"}", cookieOf(start))).andReturn();
        assertThat(status(done)).as(done.getResponse().getContentAsString()).isEqualTo(200);
        assertThat(sessionStatus(cookieOf(done))).isEqualTo(200);
        assertThat(sessionStatus(e.cookie())).as("其他登入狀態作廢").isEqualTo(401);
        assertThat(logRows("PASSWORD_RESET", "ok")).isEqualTo(1);

        assertThat(status(login(NEW_PASSWORD))).as("舊密碼失效").isEqualTo(401);
        assertThat(status(login("Reset-Pass-2028"))).isEqualTo(200);
        MvcResult reuse = mvc.perform(json("/admin/password-reset", "{\"username\":\"admin\",\"resetCode\":\"" + resetCode + "\"}", null)).andReturn();
        assertThat(status(reuse)).as("重設碼用過就作廢").isEqualTo(401);
        assertThat(errorCode(reuse)).isEqualTo("INVALID_RESET_CODE");
    }

    @Test
    void forgotPasswordCanUseABackupCodeAsTheSecondStepAndThatCodeIsConsumed() throws Exception {
        Enrolled e = enrollWithKit();
        MvcResult start = mvc.perform(json("/admin/password-reset", "{\"username\":\"admin\",\"resetCode\":\"" + e.kit().get("resetCode").asString() + "\"}", null)).andReturn();
        MvcResult done = mvc.perform(json("/admin/login/verify", "{\"backupCode\":\"" + backup(e.kit(), 3) + "\",\"newPassword\":\"Reset-Pass-2028\"}", cookieOf(start))).andReturn();
        assertThat(status(done)).as(done.getResponse().getContentAsString()).isEqualTo(200);
        assertThat(body(done).get("remainingBackup").asInt()).isEqualTo(7);
        assertThat(app().queryForObject("select count(*) from custody.admin_rescue_code where used_at is not null", Integer.class)).isEqualTo(2);
    }

    @Test
    void wrongResetCodesCountTowardTheLockout() throws Exception {
        enrollWithKit();
        for (int i = 0; i < 4; i++) {
            assertThat(status(mvc.perform(json("/admin/password-reset", "{\"username\":\"admin\",\"resetCode\":\"RST-AAAAA-AAAAA-AAAAA-AAAAA\"}", null)).andReturn())).isEqualTo(401);
        }
        MvcResult locked = mvc.perform(json("/admin/password-reset", "{\"username\":\"admin\",\"resetCode\":\"RST-AAAAA-AAAAA-AAAAA-AAAAA\"}", null)).andReturn();
        assertThat(status(locked)).isEqualTo(423);
    }

    @Test
    void aPendingResetCannotFinishAfterTheKitWasRegenerated() throws Exception {
        Enrolled e = enrollWithKit();
        MvcResult start = mvc.perform(json("/admin/password-reset", "{\"username\":\"admin\",\"resetCode\":\"" + e.kit().get("resetCode").asString() + "\"}", null)).andReturn();
        MvcResult regen = mvc.perform(json("/admin/rescue/regenerate", "{\"password\":\"" + NEW_PASSWORD + "\",\"code\":\"" + nextCode(secret) + "\"}", e.cookie())).andReturn();
        assertThat(status(regen)).as(regen.getResponse().getContentAsString()).isEqualTo(200);
        MvcResult late = mvc.perform(json("/admin/login/verify", "{\"code\":\"" + nextCode(secret) + "\",\"newPassword\":\"Reset-Pass-2028\"}", cookieOf(start))).andReturn();
        assertThat(status(late)).as("信封換新後，舊的重設流程不能完成").isEqualTo(401);
        assertThat(errorCode(late)).isEqualTo("INVALID_RESET_CODE");
        assertThat(status(login(NEW_PASSWORD))).as("密碼沒被改掉").isEqualTo(200);
    }

    @Test
    void ofTwoPendingResetsOnlyOneCanFinish() throws Exception {
        Enrolled e = enrollWithKit();
        String reset = "{\"username\":\"admin\",\"resetCode\":\"" + e.kit().get("resetCode").asString() + "\"}";
        MvcResult one = mvc.perform(json("/admin/password-reset", reset, null)).andReturn();
        MvcResult two = mvc.perform(json("/admin/password-reset", reset, null)).andReturn();
        assertThat(status(mvc.perform(json("/admin/login/verify", "{\"code\":\"" + nextCode(secret) + "\",\"newPassword\":\"Reset-Pass-2028\"}", cookieOf(one))).andReturn())).isEqualTo(200);
        MvcResult loser = mvc.perform(json("/admin/login/verify", "{\"code\":\"" + nextCode(secret) + "\",\"newPassword\":\"Other-Reset-2028\"}", cookieOf(two))).andReturn();
        assertThat(status(loser)).isEqualTo(401);
        assertThat(status(login("Other-Reset-2028"))).isEqualTo(401);
    }

    @Test
    void regeneratingTheKitNeedsThePasswordAndASecondFactorAndRetiresTheOldOne() throws Exception {
        Enrolled e = enrollWithKit();
        MvcResult noFactor = mvc.perform(json("/admin/rescue/regenerate", "{\"password\":\"" + NEW_PASSWORD + "\"}", e.cookie())).andReturn();
        assertThat(status(noFactor)).as("只輸入密碼會被拒絕").isEqualTo(400);
        MvcResult wrong = mvc.perform(json("/admin/rescue/regenerate", "{\"password\":\"" + NEW_PASSWORD + "\",\"code\":\"000000\"}", e.cookie())).andReturn();
        assertThat(status(wrong)).isEqualTo(401);
        assertThat(logRows("RESCUE_REGENERATE", "failed")).as("驗錯留一筆紀錄").isEqualTo(1);
        MvcResult both = mvc.perform(json("/admin/rescue/regenerate", "{\"password\":\"" + NEW_PASSWORD + "\",\"code\":\"123456\",\"backupCode\":\"AAAA-AAAA\"}", e.cookie())).andReturn();
        assertThat(status(both)).isEqualTo(400);

        MvcResult ok = mvc.perform(json("/admin/rescue/regenerate", "{\"password\":\"" + NEW_PASSWORD + "\",\"code\":\"" + nextCode(secret) + "\"}", e.cookie())).andReturn();
        assertThat(status(ok)).as(ok.getResponse().getContentAsString()).isEqualTo(200);
        JsonNode fresh = body(ok).get("rescueKit");
        assertThat(fresh.get("resetCode").asString()).isNotEqualTo(e.kit().get("resetCode").asString());
        assertThat(status(loginWithBackup(NEW_PASSWORD, backup(e.kit(), 0)))).as("舊的備援碼作廢").isEqualTo(401);
        assertThat(status(mvc.perform(json("/admin/password-reset", "{\"username\":\"admin\",\"resetCode\":\"" + e.kit().get("resetCode").asString() + "\"}", null)).andReturn())).isEqualTo(401);

        // 第二道驗證也可以用一組備援碼，用掉就作廢（用的是新的一套）
        MvcResult viaBackup = mvc.perform(json("/admin/rescue/regenerate", "{\"password\":\"" + NEW_PASSWORD + "\",\"backupCode\":\"" + backup(fresh, 0) + "\"}", e.cookie())).andReturn();
        assertThat(status(viaBackup)).as(viaBackup.getResponse().getContentAsString()).isEqualTo(200);
        assertThat(status(loginWithBackup(NEW_PASSWORD, backup(fresh, 1)))).as("再次換新後，上一套也作廢").isEqualTo(401);
        assertThat(logRows("RESCUE_REGENERATE", "ok")).as("手動換新兩次").isEqualTo(2);
        assertThat(logRows("RESCUE_ISSUE", "ok")).as("首次綁定那一筆").isEqualTo(1);
    }

    @Test
    void reBindingTheAuthenticatorNeedsPasswordPlusASecondFactorThenReplacesTheSecretAndTheKit() throws Exception {
        Enrolled e = enrollWithKit();
        Cookie other = null;
        advance(Duration.ofSeconds(31));
        other = loginFully(NEW_PASSWORD);

        MvcResult noFactor = mvc.perform(json("/admin/mfa/start", "{\"password\":\"" + NEW_PASSWORD + "\"}", e.cookie())).andReturn();
        assertThat(status(noFactor)).as("只輸入密碼會被拒絕").isEqualTo(400);

        MvcResult start = mvc.perform(json("/admin/mfa/start", "{\"password\":\"" + NEW_PASSWORD + "\",\"code\":\"" + nextCode(secret) + "\"}", e.cookie())).andReturn();
        assertThat(status(start)).as(start.getResponse().getContentAsString()).isEqualTo(200);
        String newSecret = body(start).get("secret").asString();
        assertThat(newSecret).isNotEqualTo(secret);

        MvcResult wrong = mvc.perform(json("/admin/mfa/finish", "{\"code\":\"" + nextCode(secret) + "\"}", e.cookie())).andReturn();   // 舊密鑰的碼
        assertThat(status(wrong)).as("要用新密鑰的驗證碼").isEqualTo(401);
        advance(Duration.ofSeconds(31));
        assertThat(sessionStatus(loginFully(NEW_PASSWORD))).as("還沒完成，舊密鑰仍然有效").isEqualTo(200);

        MvcResult done = mvc.perform(json("/admin/mfa/finish", "{\"code\":\"" + nextCode(newSecret) + "\"}", e.cookie())).andReturn();
        assertThat(status(done)).as(done.getResponse().getContentAsString()).isEqualTo(200);
        assertThat(body(done).get("rescueKit").get("resetCode").asString()).isNotEqualTo(e.kit().get("resetCode").asString());
        assertThat(sessionStatus(other)).as("其他登入狀態作廢").isEqualTo(401);
        assertThat(sessionStatus(e.cookie())).as("目前的權杖換新，舊的作廢").isEqualTo(401);
        assertThat(cookieOf(done)).isNotNull();
        assertThat(sessionStatus(cookieOf(done))).as("換新的權杖可以用").isEqualTo(200);
        assertThat(logRows("MFA_RESET", "ok")).isEqualTo(1);
        assertThat(logRows("RESCUE_REGENERATE", "ok")).as("隨重新綁定換新的信封").isEqualTo(1);

        String old = secret;
        secret = newSecret;
        advance(Duration.ofSeconds(31));
        MvcResult step1 = login(NEW_PASSWORD);
        MvcResult oldCode = mvc.perform(json("/admin/login/verify", "{\"code\":\"" + code(old) + "\"}", cookieOf(step1))).andReturn();
        assertThat(status(oldCode)).as("舊密鑰作廢").isEqualTo(401);
        assertThat(status(mvc.perform(json("/admin/login/verify", "{\"code\":\"" + code(newSecret) + "\"}", cookieOf(login(NEW_PASSWORD)))).andReturn())).isEqualTo(200);
    }

    @Test
    void whoeverOnlyHoldsTheResetCodeCannotProbeTheCurrentPassword() throws Exception {
        Enrolled e = enrollWithKit();
        MvcResult start = mvc.perform(json("/admin/password-reset", "{\"username\":\"admin\",\"resetCode\":\"" + e.kit().get("resetCode").asString() + "\"}", null)).andReturn();
        // 沒有第二道驗證就拿到「不可與目前密碼相同」的回應，等於可以反覆試探目前的密碼
        MvcResult guess = mvc.perform(json("/admin/login/verify", "{\"code\":\"000000\",\"newPassword\":\"" + NEW_PASSWORD + "\"}", cookieOf(start))).andReturn();
        assertThat(status(guess)).isEqualTo(401);
        assertThat(errorCode(guess)).isEqualTo("INVALID_CODE");
        assertThat(guess.getResponse().getContentAsString()).doesNotContain("目前密碼");
        assertThat(app().queryForObject("select failure_count from custody.admin_account where username = 'admin'", Integer.class)).as("驗錯有計次").isEqualTo(1);

        // 忘記密碼不比對新密碼是否與目前相同：沒有任何回應能讓人藉此探測目前的密碼
        MvcResult same = mvc.perform(json("/admin/login/verify", "{\"code\":\"" + nextCode(secret) + "\",\"newPassword\":\"" + NEW_PASSWORD + "\"}", cookieOf(start))).andReturn();
        assertThat(status(same)).isEqualTo(200);
        assertThat(same.getResponse().getContentAsString()).doesNotContain("不可與");
    }

    @Test
    void aResetCannotFinishWithoutTheSecondFactor() throws Exception {
        Enrolled e = enrollWithKit();
        MvcResult start = mvc.perform(json("/admin/password-reset", "{\"username\":\"admin\",\"resetCode\":\"" + e.kit().get("resetCode").asString() + "\"}", null)).andReturn();
        MvcResult missing = mvc.perform(json("/admin/login/verify", "{\"newPassword\":\"Reset-Pass-2028\"}", cookieOf(start))).andReturn();
        assertThat(status(missing)).isEqualTo(400);
        MvcResult wrong = mvc.perform(json("/admin/login/verify", "{\"backupCode\":\"AAAA-AAAA\",\"newPassword\":\"Reset-Pass-2028\"}", cookieOf(start))).andReturn();
        assertThat(status(wrong)).isEqualTo(401);
        assertThat(app().queryForObject("select failure_count from custody.admin_account where username = 'admin'", Integer.class)).isEqualTo(1);
        assertThat(status(login("Reset-Pass-2028"))).as("密碼沒被改掉").isEqualTo(401);
        assertThat(status(login(NEW_PASSWORD))).isEqualTo(200);
    }

    @Test
    void leavingOutThePasswordIsA400AndDoesNotCountAsAGuess() throws Exception {
        Enrolled e = enrollWithKit();
        assertThat(status(mvc.perform(json("/admin/password", "{\"next\":\"Other-Pass-2029\"}", e.cookie())).andReturn())).isEqualTo(400);
        assertThat(status(mvc.perform(json("/admin/mfa/start", "{\"password\":\"  \",\"code\":\"" + nextCode(secret) + "\"}", e.cookie())).andReturn())).isEqualTo(400);
        assertThat(app().queryForObject("select failure_count from custody.admin_account where username = 'admin'", Integer.class)).as("漏填不計入鎖定").isZero();
        assertThat(logRows("PASSWORD_CHANGE", "failed") + logRows("MFA_RESET", "failed")).as("漏填不留失敗紀錄").isZero();
    }

    @Test
    void finishingAReBindNeedsAStartAndWrongCodesCount() throws Exception {
        Enrolled e = enrollWithKit();
        MvcResult noStart = mvc.perform(json("/admin/mfa/finish", "{\"code\":\"123456\"}", e.cookie())).andReturn();
        assertThat(status(noStart)).isEqualTo(400);
        MvcResult start = mvc.perform(json("/admin/mfa/start", "{\"password\":\"" + NEW_PASSWORD + "\",\"code\":\"" + nextCode(secret) + "\"}", e.cookie())).andReturn();
        assertThat(status(start)).isEqualTo(200);
        MvcResult wrong = mvc.perform(json("/admin/mfa/finish", "{\"code\":\"000000\"}", e.cookie())).andReturn();
        assertThat(status(wrong)).isEqualTo(401);
        assertThat(app().queryForObject("select failure_count from custody.admin_account where username = 'admin'", Integer.class)).isEqualTo(1);
        assertThat(logRows("MFA_RESET", "failed")).isEqualTo(1);
    }

    @Test
    void aPendingReBindExpiresAfterFiveMinutes() throws Exception {
        Enrolled e = enrollWithKit();
        MvcResult start = mvc.perform(json("/admin/mfa/start", "{\"password\":\"" + NEW_PASSWORD + "\",\"code\":\"" + nextCode(secret) + "\"}", e.cookie())).andReturn();
        String newSecret = body(start).get("secret").asString();
        advance(Duration.ofMinutes(6));
        assertThat(sessionStatus(e.cookie())).as("登入狀態本身還在（閒置不到 15 分鐘）").isEqualTo(200);
        MvcResult late = mvc.perform(json("/admin/mfa/finish", "{\"code\":\"" + code(newSecret) + "\"}", e.cookie())).andReturn();
        assertThat(status(late)).as("逾時就作廢，不能拿事後的 QR Code 完成").isEqualTo(400);
        assertThat(status(mvc.perform(json("/admin/mfa/finish", "{\"code\":\"" + code(newSecret) + "\"}", e.cookie())).andReturn())).isEqualTo(400);
        assertThat(sessionStatus(loginFully(NEW_PASSWORD))).as("舊密鑰仍然有效").isEqualTo(200);
    }

    @Test
    void theGateAcceptsABackupCodeOnceAsTheSecondFactor() throws Exception {
        Enrolled e = enrollWithKit();
        Principal p = principal();
        String via = gate.requireSecondFactor(p, new tw.bsos.hsmsigning.admin.AdminGate.SecondFactor(null, backup(e.kit(), 2)), tw.bsos.hsmsigning.admin.AdminAction.RESCUE_REGENERATE);
        assertThat(via).contains("備援碼").contains("剩餘 7 組");
        assertThatThrownByGate(() -> gate.requireSecondFactor(p, new tw.bsos.hsmsigning.admin.AdminGate.SecondFactor(null, backup(e.kit(), 2)), tw.bsos.hsmsigning.admin.AdminAction.RESCUE_REGENERATE), 401);
        assertThat(logRows("RESCUE_REGENERATE", "failed")).isEqualTo(1);
    }

    /** 下一次算雜湊時，別處剛好把帳號鎖住（與 AdminLockout 鎖定時做的相同：設鎖定時間、作廢所有登入狀態）。 */
    void lockDuringNextHash() {
        doAnswer(inv -> {
            app().update("update custody.admin_account set failure_count = 5, locked_until = ? where username = 'admin'", at(clock.instant().plus(Duration.ofMinutes(15))));
            app().update("delete from custody.admin_session where username = 'admin'");
            return inv.callRealMethod();
        }).doCallRealMethod().when(spiedHasher).hash(anyString());
    }

    int adminSessions() {
        return app().queryForObject("select count(*) from custody.admin_session where username = 'admin'", Integer.class);
    }

    @Test
    void aLockThatLandsWhileTheNewPasswordIsHashedStopsThePasswordChange() throws Exception {
        seedBound();
        Cookie in = loginFully(PASSWORD);
        lockDuringNextHash();
        MvcResult changed = mvc.perform(json("/admin/password", "{\"current\":\"" + PASSWORD + "\",\"next\":\"" + NEW_PASSWORD + "\"}", in)).andReturn();
        assertThat(status(changed)).as(changed.getResponse().getContentAsString()).isEqualTo(423);
        assertThat(errorCode(changed)).isEqualTo("ACCOUNT_LOCKED");
        assertThat(adminSessions()).as("鎖定期間不能留下新的登入狀態").isZero();
        assertThat(logRows("PASSWORD_CHANGE", "ok")).isZero();

        advance(Duration.ofMinutes(15).plusSeconds(1));
        assertThat(status(login(NEW_PASSWORD))).as("密碼沒有改").isEqualTo(401);
        assertThat(sessionStatus(loginFully(PASSWORD))).isEqualTo(200);
    }

    @Test
    void aLockThatLandsWhileTheNewRescueKitIsHashedStopsTheReBind() throws Exception {
        Enrolled e = enrollWithKit();
        MvcResult start = mvc.perform(json("/admin/mfa/start", "{\"password\":\"" + NEW_PASSWORD + "\",\"code\":\"" + nextCode(secret) + "\"}", e.cookie())).andReturn();
        assertThat(status(start)).as(start.getResponse().getContentAsString()).isEqualTo(200);
        String newSecret = body(start).get("secret").asString();

        lockDuringNextHash();
        MvcResult done = mvc.perform(json("/admin/mfa/finish", "{\"code\":\"" + nextCode(newSecret) + "\"}", e.cookie())).andReturn();
        assertThat(status(done)).as(done.getResponse().getContentAsString()).isEqualTo(423);
        assertThat(errorCode(done)).isEqualTo("ACCOUNT_LOCKED");
        assertThat(adminSessions()).as("鎖定期間不能留下新的登入狀態").isZero();
        assertThat(logRows("MFA_RESET", "ok")).isZero();

        advance(Duration.ofMinutes(15).plusSeconds(1));
        assertThat(sessionStatus(loginFully(NEW_PASSWORD))).as("驗證器沒有換，舊密鑰仍然有效").isEqualTo(200);
    }

    @Test
    void aLockThatLandsWhileANewRescueKitIsHashedKeepsTheOldKit() throws Exception {
        Enrolled e = enrollWithKit();
        lockDuringNextHash();
        MvcResult regen = mvc.perform(json("/admin/rescue/regenerate", "{\"password\":\"" + NEW_PASSWORD + "\",\"code\":\"" + nextCode(secret) + "\"}", e.cookie())).andReturn();
        assertThat(status(regen)).as(regen.getResponse().getContentAsString()).isEqualTo(423);
        assertThat(logRows("RESCUE_REGENERATE", "ok")).isZero();

        advance(Duration.ofMinutes(15).plusSeconds(1));
        assertThat(status(loginWithBackup(NEW_PASSWORD, backup(e.kit(), 0)))).as("信封沒有換，舊的備援碼仍然有效").isEqualTo(200);
    }

    @Test
    void finishingAReBindWhenTheAccountHasNoAuthenticatorIsAStateConflict() throws Exception {
        Enrolled e = enrollWithKit();
        MvcResult start = mvc.perform(json("/admin/mfa/start", "{\"password\":\"" + NEW_PASSWORD + "\",\"code\":\"" + nextCode(secret) + "\"}", e.cookie())).andReturn();
        String newSecret = body(start).get("secret").asString();
        app().update("update custody.admin_account set totp_secret_enc = null, totp_key_version = null where username = 'admin'");
        MvcResult done = mvc.perform(json("/admin/mfa/finish", "{\"code\":\"" + nextCode(newSecret) + "\"}", e.cookie())).andReturn();
        assertThat(status(done)).as(done.getResponse().getContentAsString()).isEqualTo(409);
        assertThat(errorCode(done)).isEqualTo("INVALID_STATE");
    }

    interface Thrower {
        void run();
    }

    void assertThatThrownByGate(Thrower t, int status) {
        try {
            t.run();
            org.assertj.core.api.Assertions.fail("應該被拒絕");
        } catch (AdminException e) {
            assertThat(e.status()).isEqualTo(status);
        }
    }
}
