package tw.bsos.hsmsigning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import jakarta.servlet.http.Cookie;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import tw.bsos.hsmsigning.hsm.FakeHsm;
import tw.bsos.hsmsigning.hsm.HsmUnavailableException;
import tw.bsos.hsmsigning.hsm.Secp256k1;
import tw.bsos.hsmsigning.hsm.TestSigner;
import tw.bsos.hsmsigning.mail.MailService;
import tw.bsos.hsmsigning.mail.MailType;
import tw.bsos.hsmsigning.mail.SecurityEvent;

/** 後台「客戶管理」API；同一組檢查對每個資料庫各跑一遍。 */
abstract class AbstractInstitutionAdminTest extends AdminTestBase {
    static final String WRONG = "Wrong-Pass-1234";
    static final ZoneId TAIPEI = ZoneId.of("Asia/Taipei");

    @Autowired FakeHsm hsm;
    @Autowired MailService mail;
    Cookie in;
    /** 這個測試案例的統一編號；要建第二家客戶時另外用 newTaxId()。 */
    String taxId;

    @BeforeEach
    void loginAdmin() throws Exception {
        hsm.down = false;
        hsm.beforeSign = () -> {};
        taxId = newTaxId();
        seedBound();
        in = loginFully(PASSWORD);
    }

    MockHttpServletRequestBuilder body(MockHttpServletRequestBuilder b, String json) {
        return admin(b.contentType(MediaType.APPLICATION_JSON).content(json), in);
    }

    MvcResult send(MockHttpServletRequestBuilder b) throws Exception {
        return mvc.perform(b).andReturn();
    }

    String expiry() {
        return today().plusYears(1).toString();
    }

    /** 注入的時鐘算出的今天（台北時間）：驗證用的是同一個來源。 */
    LocalDate today() {
        return LocalDate.ofInstant(clock.instant(), TAIPEI);
    }

    String nextLabel() {
        int max = 0;
        for (String c : app().queryForList("select code from custody.institution", String.class)) {
            if (c.startsWith("IN-")) max = Math.max(max, Integer.parseInt(c.substring(3)));
        }
        return "KM-SIGN-IN-" + String.format("%04d", max + 1) + "-1";
    }

    String createJson(String name, String taxId, String fingerprint, String expires, String ipsJson) {
        return "{\"name\":\"" + name + "\",\"taxId\":\"" + taxId + "\",\"contactName\":\"林怡安\",\"contactEmail\":\"it-ops@xinghe.client.example\","
            + "\"contactPhone\":\"02-2345-6789\",\"note\":\"測試\",\"ipAllowlist\":" + ipsJson + ",\"clientCert\":{\"fingerprint\":\"" + fingerprint
            + "\",\"expiresAt\":\"" + expires + "\",\"subject\":\"CN=xinghe\"}}";
    }

    JsonNode create() throws Exception {
        MvcResult r = send(body(post("/admin/institutions"), createJson("星河範例股份有限公司", taxId, hex(64).toUpperCase(), expiry(), "[\"203.0.113.10\",\"198.51.100.0/28\"]")));
        assertThat(status(r)).as(r.getResponse().getContentAsString()).isEqualTo(200);
        return body(r);
    }

    JsonNode detail(String id) throws Exception {
        MvcResult r = send(admin(get("/admin/institutions/" + id), in));
        assertThat(status(r)).isEqualTo(200);
        return body(r);
    }

    String pw(String password) {
        return "{\"password\":\"" + password + "\"}";
    }

    String statusOf(String id) {
        return app().queryForObject("select status from custody.institution where id = ?", String.class, id);
    }

    int count(String sql, Object... args) {
        return app().queryForObject(sql, Integer.class, args);
    }

    @Test
    void creatingAnInstitutionMakesAKeyInTheHsmAndTheShownAddressIsThatKeysAddress() throws Exception {
        int before = hsm.generateCalls.get();
        JsonNode out = create();
        assertThat(hsm.generateCalls.get()).as("HSM 裡多一把私鑰").isEqualTo(before + 1);
        String id = out.get("id").asString(), code = out.get("code").asString();
        assertThat(code).matches("IN-\\d{4}");

        JsonNode addr = out.get("signingAddress");
        String label = "KM-SIGN-" + code + "-1";
        assertThat(addr.get("hsmKeyLabel").asString()).isEqualTo(label);
        assertThat(addr.get("address").asString()).as("地址就是這把私鑰的地址").isEqualTo(Secp256k1.address(hsm.publicKey(label)));
        assertThat(addr.get("status").asString()).isEqualTo("active");
        assertThat(app().queryForObject("select address from custody.signing_address where institution_id = ?", String.class, id)).isEqualTo(addr.get("address").asString());
        assertThat(count("select address_seq_next from custody.institution where id = ?", id)).isEqualTo(2);

        String activation = out.get("activationCode").asString();
        assertThat(activation).matches("ACT-[A-Z2-9]{4}(-[A-Z2-9]{4}){3}");
        assertThat(out.get("displayStatus").asString()).isEqualTo("pending");
        assertThat(out.get("activationExpiresAt").asString()).as("72 小時").isEqualTo(clock.instant().plus(Duration.ofHours(72)).toString());
        // 啟用碼只在這次回應出現：資料庫只有雜湊與提示，之後查詢沒有明文
        Map<String, Object> row = app().queryForMap("select code_hash, hint, status from custody.activation_code where institution_id = ?", id);
        assertThat(String.valueOf(row.get("code_hash"))).startsWith("$argon2id$").doesNotContain(activation);
        assertThat(row.get("status")).isEqualTo("pending");
        JsonNode again = detail(id);
        assertThat(again.has("activationCode")).isFalse();
        assertThat(again.toString()).doesNotContain(activation);
        assertThat(again.get("activationCodes").get(0).get("status").asString()).isEqualTo("pending");

        for (String action : List.of("CUSTOMER_CREATE", "CLIENT_CERT_REGISTER", "ADDRESS_ADD", "IP_ALLOWLIST_UPDATE", "ACTIVATION_CODE_ISSUE")) {
            assertThat(logRows(action, "ok")).as(action).isEqualTo(1);
        }
        assertThat(again.get("ipAllowlist")).hasSize(2);
        assertThat(again.get("clientCert").get("subject").asString()).isEqualTo("CN=xinghe");
    }

    @Test
    void invalidNewInstitutionsAreRejectedAndNothingIsCreated() throws Exception {
        int institutions = count("select count(*) from custody.institution"), keys = hsm.generateCalls.get();
        String fp = hex(64).toUpperCase(), ok = expiry();
        List<String> bad = new ArrayList<>(List.of(
            createJson("", taxId, fp, ok, "[]"),
            createJson("星河", "11045082", fp, ok, "[]"),
            createJson("星河", taxId, "1", ok, "[]"),
            createJson("星河", taxId, fp, "2020-01-01", "[]"),
            createJson("星河", taxId, fp, "不是日期", "[]"),
            createJson("星河", taxId, fp, ok, "[\"not-an-ip\"]"),
            createJson("星河", taxId, fp, ok, "[\"2001:db8::1\"]"),
            createJson("星河", taxId, fp, ok, "[\"203.0.113.10/33\"]"),
            createJson("星河", taxId, fp, ok, "[" + String.join(",", java.util.stream.IntStream.range(1, 22).mapToObj(i -> "\"203.0.113." + i + "\"").toList()) + "]")));
        bad.add(createJson("星河", taxId, fp, ok, "[]").replace("it-ops@xinghe.client.example", "不是email"));
        for (String json : bad) assertThat(status(send(body(post("/admin/institutions"), json)))).as(json).isEqualTo(400);
        assertThat(count("select count(*) from custody.institution")).isEqualTo(institutions);
        assertThat(hsm.generateCalls.get()).as("驗證沒過就不碰 HSM").isEqualTo(keys);
    }

    @Test
    void aTaxIdAlreadyRegisteredIsRefusedBeforeTouchingTheHsm() throws Exception {
        assertThat(status(send(body(post("/admin/institutions"), createJson("甲公司", taxId, hex(64), expiry(), "[]"))))).isEqualTo(200);
        int keys = hsm.generateCalls.get();
        int institutions = count("select count(*) from custody.institution");
        MvcResult dup = send(body(post("/admin/institutions"), createJson("乙公司", taxId, hex(64), expiry(), "[]")));
        assertThat(status(dup)).isEqualTo(409);
        assertThat(errorCode(dup)).isEqualTo("TAX_ID_IN_USE");
        assertThat(hsm.generateCalls.get()).isEqualTo(keys);
        assertThat(count("select count(*) from custody.institution")).isEqualTo(institutions);
    }

    @Test
    void editingToATaxIdOfAnotherCustomerIsRefusedAndTheDatabaseRefusesItToo() throws Exception {
        String other = newTaxId();
        assertThat(status(send(body(post("/admin/institutions"), createJson("甲公司", other, hex(64), expiry(), "[]"))))).isEqualTo(200);
        String id = create().get("id").asString();
        String edit = "{\"name\":\"星河綜合範例\",\"taxId\":\"%s\",\"contactName\":\"林怡安\",\"contactEmail\":\"it-ops@xinghe.client.example\"}";
        MvcResult dup = send(body(patch("/admin/institutions/" + id), edit.formatted(other)));
        assertThat(status(dup)).isEqualTo(409);
        assertThat(errorCode(dup)).isEqualTo("TAX_ID_IN_USE");
        assertThat(app().queryForMap("select name, tax_id from custody.institution where id = ?", id)).as("被擋下的那次什麼都沒改")
            .containsEntry("name", "星河範例股份有限公司").containsEntry("tax_id", taxId);
        assertThat(count("select count(*) from custody.admin_log where action = 'CUSTOMER_UPDATE' and seq > ?", logBase)).isZero();
        // 自己原本的統一編號照樣可以存
        assertThat(status(send(body(patch("/admin/institutions/" + id), edit.formatted(taxId))))).isEqualTo(200);
        // 同時送出的兩筆繞過先查再寫時，由唯一索引擋下
        assertThatThrownBy(() -> app().update("update custody.institution set tax_id = ? where id = ?", other, id))
            .isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    void aFingerprintAlreadyRegisteredIsRefusedBeforeTouchingTheHsm() throws Exception {
        String fp = hex(64).toUpperCase();
        assertThat(status(send(body(post("/admin/institutions"), createJson("甲公司", taxId, fp, expiry(), "[]"))))).isEqualTo(200);
        int keys = hsm.generateCalls.get();
        MvcResult dup = send(body(post("/admin/institutions"), createJson("乙公司", newTaxId(), fp.toLowerCase(), expiry(), "[]")));
        assertThat(status(dup)).isEqualTo(409);
        assertThat(errorCode(dup)).isEqualTo("CERT_FINGERPRINT_IN_USE");
        assertThat(hsm.generateCalls.get()).isEqualTo(keys);
    }

    @Test
    void whenTheHsmIsDownNothingIsCreatedAndARetryWorks() throws Exception {
        int institutions = count("select count(*) from custody.institution");
        hsm.down = true;
        MvcResult down = send(body(post("/admin/institutions"), createJson("星河範例股份有限公司", taxId, hex(64).toUpperCase(), expiry(), "[]")));
        assertThat(status(down)).isEqualTo(503);
        assertThat(errorCode(down)).isEqualTo("HSM_UNAVAILABLE");
        assertThat(count("select count(*) from custody.institution")).as("不留半成品").isEqualTo(institutions);
        hsm.down = false;
        assertThat(status(send(body(post("/admin/institutions"), createJson("星河範例股份有限公司", taxId, hex(64).toUpperCase(), expiry(), "[]"))))).isEqualTo(200);
    }

    @Test
    void aKeyLeftInTheHsmByAnEarlierFailedAttemptIsReusedNotDuplicated() throws Exception {
        byte[] orphan = hsm.generateKey(nextLabel());   // 上一次 HSM 成功、資料庫沒寫進去留下的
        int keys = hsm.generateCalls.get();
        JsonNode out = create();
        assertThat(hsm.generateCalls.get()).as("重用，不再產生").isEqualTo(keys);
        assertThat(out.get("signingAddress").get("address").asString()).isEqualTo(Secp256k1.address(orphan));
        assertThat(logRows("HSM_KEY_REUSE", "ok")).as("沿用留一筆紀錄").isEqualTo(1);
        assertThat(app().queryForMap("select target_id, detail from custody.admin_log where seq > ? and action = 'HSM_KEY_REUSE'", logBase))
            .containsEntry("target_id", out.get("id").asString())
            .hasEntrySatisfying("detail", d -> assertThat((String) d).contains(out.get("signingAddress").get("hsmKeyLabel").asString(), Secp256k1.address(orphan)));
    }

    @Test
    void aNewlyGeneratedKeyLeavesNoReuseLog() throws Exception {
        create();
        assertThat(logRows("HSM_KEY_REUSE", "ok")).isZero();
    }

    @Test
    void changingTheAddressReusesAKeyLeftInTheHsmAndLogsIt() throws Exception {
        JsonNode created = create();
        String id = created.get("id").asString();
        String label = created.get("signingAddress").get("hsmKeyLabel").asString().replaceAll("-1$", "-2");
        byte[] orphan = hsm.generateKey(label);
        JsonNode out = body(send(body(post("/admin/institutions/" + id + "/address"), "{\"password\":\"" + PASSWORD + "\",\"assetsMigrated\":true}")));
        assertThat(out.get("addressChange").get("next").get("address").asString()).isEqualTo(Secp256k1.address(orphan));
        assertThat(app().queryForObject("select detail from custody.admin_log where seq > ? and action = 'HSM_KEY_REUSE' and target_id = ?", String.class, logBase, id))
            .contains(label);
    }

    @Test
    void aKeyImportedIntoTheHsmIsReusedWhenItsPrivateKeyMatches() throws Exception {
        // 有的部署用匯入的金鑰簽名：不看是不是 HSM 產生的，私鑰在且成對就沿用
        byte[] imported = hsm.importKey(nextLabel(), new BigInteger(hex(62), 16).add(BigInteger.ONE));
        JsonNode out = create();
        assertThat(out.get("signingAddress").get("address").asString()).isEqualTo(Secp256k1.address(imported));
        assertThat(logRows("HSM_KEY_REUSE", "ok")).isEqualTo(1);
    }

    @Test
    void aPublicKeyWithoutItsPrivateKeyIsNotReused() throws Exception {
        String label = nextLabel();
        hsm.generateKey(label);
        hsm.publicKeyOnlyLabels.add(label);
        try {
            refusedAsUnpairedKey(label, "只有公鑰、找不到私鑰");
        } finally {
            hsm.forget(label);
        }
    }

    @Test
    void aPublicKeyThatIsNotThePairOfThePrivateKeyIsNotReused() throws Exception {
        String label = nextLabel();
        hsm.generateKey(label);
        hsm.mismatchedPublicKeys.put(label, hsm.generateKey("KM-SIGN-OTHER-" + hex(6)));   // 另一把金鑰的公鑰
        try {
            refusedAsUnpairedKey(label, "私鑰與公鑰不是同一對");
        } finally {
            hsm.forget(label);
        }
    }

    @Test
    void aPrivateKeyThatCannotSignIsNotReusedAndIsNotCalledUnavailable() throws Exception {
        // 匯入時沒給簽名權限：重試也不會好，要回 409 並寫出代號，不是 503「請稍後重試」
        String label = nextLabel();
        hsm.generateKey(label);
        hsm.unsignableLabels.add(label);
        try {
            refusedAsUnpairedKey(label, "的私鑰不能用來簽名");
        } finally {
            hsm.forget(label);
        }
    }

    @Test
    void aKeyOnAnotherCurveIsNotReusedAndIsNotCalledUnavailable() throws Exception {
        String label = nextLabel();
        hsm.generateKey(label);
        hsm.wrongCurveLabels.add(label);
        try {
            refusedAsUnpairedKey(label, "的私鑰不能用來簽名");
        } finally {
            hsm.forget(label);
        }
    }

    @Test
    void anHsmFailureDuringThePairCheckIsUnavailableAndChangesNothing() throws Exception {
        String label = nextLabel();
        hsm.generateKey(label);
        int institutions = count("select count(*) from custody.institution");
        int keys = hsm.generateCalls.get();
        hsm.beforeSign = () -> { throw new HsmUnavailableException("HSM 沒有回應（測試）"); };
        try {
            MvcResult r = send(body(post("/admin/institutions"), createJson("星河範例股份有限公司", taxId, hex(64).toUpperCase(), expiry(), "[]")));
            assertThat(status(r)).isEqualTo(503);
            assertThat(errorCode(r)).isEqualTo("HSM_UNAVAILABLE");
        } finally {
            hsm.beforeSign = () -> {};
            hsm.forget(label);
        }
        assertThat(count("select count(*) from custody.institution")).as("客戶沒有建立").isEqualTo(institutions);
        assertThat(hsm.generateCalls.get()).as("也不另外產生一把").isEqualTo(keys);
        assertThat(logRows("HSM_KEY_REUSE", "ok")).isZero();
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aSignatureOutOfRangeDuringThePairCheckIsAnHsmFaultNotAMismatch(CapturedOutput output) throws Exception {
        // HSM 回了 r 為 0 的簽章：是 HSM 的異常（503），不是「不是同一對」
        String label = nextLabel();
        hsm.generateKey(label);
        hsm.brokenSignatureLabels.add(label);
        try {
            MvcResult r = send(body(post("/admin/institutions"), createJson("星河範例股份有限公司", taxId, hex(64).toUpperCase(), expiry(), "[]")));
            assertThat(status(r)).isEqualTo(503);
            assertThat(errorCode(r)).isEqualTo("HSM_UNAVAILABLE");
        } finally {
            hsm.forget(label);
        }
        assertThat(output).as("管理員只看到 503，原因要在日誌查得到").contains("沿用前試簽 HSM 金鑰代號 " + label, "r、s 要在 1 到 N-1 之間");
    }

    @Test
    void changingTheAddressRefusesAKeyThatIsNotAPairAndKeepsTheOldAddress() throws Exception {
        JsonNode created = create();
        String id = created.get("id").asString();
        String before = created.get("signingAddress").get("address").asString();
        String label = created.get("signingAddress").get("hsmKeyLabel").asString().replaceAll("-1$", "-2");
        hsm.generateKey(label);
        hsm.mismatchedPublicKeys.put(label, hsm.generateKey("KM-SIGN-OTHER-" + hex(6)));
        try {
            MvcResult r = send(body(post("/admin/institutions/" + id + "/address"), "{\"password\":\"" + PASSWORD + "\",\"assetsMigrated\":true}"));
            assertThat(status(r)).isEqualTo(409);
            assertThat(errorCode(r)).isEqualTo("HSM_KEY_PAIR_INVALID");
            assertThat(body(r).get("error").get("message").asString()).contains(label + " 的私鑰與公鑰不是同一對");
        } finally {
            hsm.forget(label);
        }
        assertThat(app().queryForObject("select count(*) from custody.signing_address where institution_id = ?", Integer.class, id)).as("沒有加新地址").isEqualTo(1);
        assertThat(app().queryForObject("select address from custody.signing_address where institution_id = ?", String.class, id)).isEqualTo(before);
        assertThat(logRows("HSM_KEY_REUSE", "ok")).isZero();
    }

    private void refusedAsUnpairedKey(String label, String why) throws Exception {
        int institutions = count("select count(*) from custody.institution");
        int keys = hsm.generateCalls.get();
        MvcResult r = send(body(post("/admin/institutions"), createJson("星河範例股份有限公司", taxId, hex(64).toUpperCase(), expiry(), "[]")));
        assertThat(status(r)).isEqualTo(409);
        assertThat(errorCode(r)).isEqualTo("HSM_KEY_PAIR_INVALID");
        assertThat(body(r).get("error").get("message").asString()).contains(label + " ", why);
        assertThat(count("select count(*) from custody.institution")).as("客戶沒有建立").isEqualTo(institutions);
        assertThat(hsm.generateCalls.get()).as("也不另外產生一把").isEqualTo(keys);
        assertThat(logRows("HSM_KEY_REUSE", "ok")).isZero();
    }

    String profileWithEmail(String email, String password) {
        return "{" + (password == null ? "" : "\"password\":\"" + password + "\",") + "\"name\":\"星河範例股份有限公司\",\"taxId\":\"" + taxId
            + "\",\"contactName\":\"林怡安\",\"contactEmail\":\"" + email + "\",\"contactPhone\":\"02-2345-6789\",\"note\":\"測試\"}";
    }

    List<String> lastMailTo(String institutionId, String type) {
        List<Map<String, Object>> all = app().queryForList("select id from custody.mail_message where institution_id = ? and notification_id = ? order by created_at desc, id desc", institutionId, type);
        return mailTo(all.get(0).get("id"));
    }

    @Test
    void changingTheContactEmailNeedsThePasswordAndTellsBothTheOldAndTheNewAddress() throws Exception {
        String id = create().get("id").asString();
        String old = "it-ops@xinghe.client.example", fresh = "new-ops@xinghe.client.example";

        MvcResult noPassword = send(body(patch("/admin/institutions/" + id), profileWithEmail(fresh, null)));
        assertThat(status(noPassword)).isEqualTo(400);
        MvcResult wrong = send(body(patch("/admin/institutions/" + id), profileWithEmail(fresh, WRONG)));
        assertThat(status(wrong)).isEqualTo(401);
        assertThat(errorCode(wrong)).isEqualTo("PASSWORD_INVALID");
        assertThat(logRows("CUSTOMER_UPDATE", "failed")).isEqualTo(1);
        assertThat(app().queryForObject("select contact_email from custody.institution where id = ?", String.class, id)).isEqualTo(old);
        assertThat(status(send(body(patch("/admin/institutions/" + id), profileWithEmail(old, null))))).as("聯絡 Email 沒變不用密碼").isEqualTo(200);

        MvcResult ok = send(body(patch("/admin/institutions/" + id), profileWithEmail(fresh, PASSWORD)));
        assertThat(status(ok)).as(ok.getResponse().getContentAsString()).isEqualTo(200);
        Instant until = clock.instant().plus(Duration.ofHours(24));
        assertThat(body(ok).get("changeCooldownHours").asLong()).as("詳情附上部署設定的冷卻期").isEqualTo(24);
        JsonNode previous = body(ok).get("previousContactEmails");
        assertThat(previous).hasSize(1);
        assertThat(previous.get(0).get("email").asString()).isEqualTo(old);
        assertThat(Instant.parse(previous.get(0).get("notifyUntil").asString())).isEqualTo(until);
        assertThat(lastMailTo(id, "contact-email-changed")).as("新舊信箱都收到").containsExactlyInAnyOrder(old, fresh);
        assertThat(app().queryForList("select detail from custody.admin_log where seq > ? and action = 'CUSTOMER_UPDATE' and result = 'ok' order by seq desc", String.class, logBase).get(0))
            .contains("聯絡 Email：" + old + " → " + fresh).contains("舊 Email 在").contains("前續收安全通知");

        // 冷卻期內：安全相關的信也寄給舊信箱，其他的信只寄新信箱
        Map<String, String> cert = Map.of("憑證指紋", "AA", "到期日", "2027-01-01", "時間", "t");
        mail.generate(SecurityEvent.CERT_CHANGED, id, clock.instant(), cert, List.of());
        assertThat(lastMailTo(id, "cert-changed")).containsExactlyInAnyOrder(old, fresh);
        mail.generate(MailType.CERT_EXPIRING, id, Map.of("到期日", "2027-01-01", "剩餘天數", "7", "憑證指紋", "AA", "冷卻期", "24 小時"));
        assertThat(lastMailTo(id, "cert-expiring")).containsExactly(fresh);

        // 冷卻期內再改一次：兩個舊信箱都續收，免得先改到中間的信箱、再改掉它，把最早的聯絡人甩開
        String third = "third@xinghe.client.example";
        advance(Duration.ofHours(1));
        in = loginFully(PASSWORD);   // 閒置 15 分鐘就登出
        assertThat(status(send(body(patch("/admin/institutions/" + id), profileWithEmail(third, PASSWORD))))).isEqualTo(200);
        assertThat(lastMailTo(id, "contact-email-changed")).containsExactlyInAnyOrder(old, fresh, third);

        clock.set(until.plusSeconds(1));
        mail.generate(SecurityEvent.CERT_CHANGED, id, clock.instant(), cert, List.of());
        assertThat(lastMailTo(id, "cert-changed")).as("第一個舊信箱過了冷卻期就不再收").containsExactlyInAnyOrder(fresh, third);
        in = loginFully(PASSWORD);
        assertThat(detail(id).get("previousContactEmails")).hasSize(1);
        advance(Duration.ofHours(1));
        mail.generate(SecurityEvent.CERT_CHANGED, id, clock.instant(), cert, List.of());
        assertThat(lastMailTo(id, "cert-changed")).containsExactly(third);
        in = loginFully(PASSWORD);
        assertThat(detail(id).get("previousContactEmails")).isEmpty();
    }

    @Test
    void editingTheProfileLogsWhatChangedAndRejectsInvalidValues() throws Exception {
        String id = create().get("id").asString();
        MvcResult ok = send(body(patch("/admin/institutions/" + id), "{\"name\":\"星河綜合範例\",\"taxId\":\"" + taxId + "\",\"contactName\":\"林怡安\","
            + "\"contactEmail\":\"it-ops@xinghe.client.example\",\"contactPhone\":\"\",\"note\":\"\"}"));
        assertThat(status(ok)).as(ok.getResponse().getContentAsString()).isEqualTo(200);
        assertThat(body(ok).get("name").asString()).isEqualTo("星河綜合範例");
        assertThat(app().queryForObject("select detail from custody.admin_log where seq > ? and action = 'CUSTOMER_UPDATE'", String.class, logBase))
            .contains("公司名稱：星河範例股份有限公司 → 星河綜合範例").contains("聯絡電話：02-2345-6789 → —");
        assertThat(status(send(body(patch("/admin/institutions/" + id), "{\"name\":\"x\",\"taxId\":\"11045082\",\"contactName\":\"a\",\"contactEmail\":\"a@b.co\"}")))).isEqualTo(400);
        assertThat(status(send(body(patch("/admin/institutions/ins_nope"), "{\"name\":\"x\",\"taxId\":\"" + taxId + "\",\"contactName\":\"a\",\"contactEmail\":\"a@b.co\"}")))).isEqualTo(404);
    }

    @Test
    void everythingNeedsALoginAndPostsNeedTheCustomHeader() throws Exception {
        assertThat(status(send(get("/admin/institutions")))).isEqualTo(401);
        assertThat(status(send(get("/admin/institutions/anything")))).isEqualTo(401);
        assertThat(status(send(get("/admin/institutions/details?ids=anything")))).isEqualTo(401);
        MvcResult noHeader = send(post("/admin/institutions").cookie(in).contentType(MediaType.APPLICATION_JSON).content("{}"));
        assertThat(status(noHeader)).isEqualTo(403);
        assertThat(status(send(admin(get("/admin/institutions"), in)))).isEqualTo(200);
    }

    @Test
    void theBatchDetailIsTheSameAsEachSingleDetail() throws Exception {
        String a = create().get("id").asString();
        String b = seed().institutionId();
        int logs = count("select count(*) from custody.admin_log");
        // 照請求的順序、重複的只回一次、不存在的略過
        MvcResult res = send(admin(get("/admin/institutions/details?ids=" + b + "," + a + "," + a + ",ins_nope"), in));
        assertThat(status(res)).as(res.getResponse().getContentAsString()).isEqualTo(200);
        JsonNode data = body(res).get("data");
        assertThat(data.size()).isEqualTo(2);
        assertThat(data.get(0)).isEqualTo(body(send(admin(get("/admin/institutions/" + b), in))));
        assertThat(data.get(1)).isEqualTo(body(send(admin(get("/admin/institutions/" + a), in))));
        assertThat(count("select count(*) from custody.admin_log")).as("只讀，不寫操作紀錄").isEqualTo(logs);
    }

    @Test
    void theBatchDetailNeedsIdsAndAtMostAHundred() throws Exception {
        assertThat(status(send(admin(get("/admin/institutions/details"), in)))).isEqualTo(400);
        assertThat(status(send(admin(get("/admin/institutions/details?ids= , "), in)))).isEqualTo(400);
        MvcResult tooMany = send(admin(get("/admin/institutions/details?ids=" + ids(101) + ",ins_0"), in));
        assertThat(status(tooMany)).isEqualTo(400);
        assertThat(errorCode(tooMany)).isEqualTo("INVALID_REQUEST");
        // 上限算的是去掉重複之後的家數
        assertThat(body(send(admin(get("/admin/institutions/details?ids=" + ids(100) + ",ins_0"), in))).get("data").size()).isZero();
    }

    private static String ids(int n) {
        return String.join(",", java.util.stream.IntStream.range(0, n).mapToObj(i -> "ins_" + i).toList());
    }

    MockHttpServletRequestBuilder background(MockHttpServletRequestBuilder b) {
        return admin(b, in).header("X-Custody-Background", "1");
    }

    @Test
    void backgroundReadsOfTheListDoNotKeepAnIdleSessionAlive() throws Exception {
        String id = create().get("id").asString();
        // 頁面停在客戶管理、每分鐘背景重抓列表與批次詳情，管理員沒有任何操作
        for (int i = 0; i < 15; i++) {
            advance(Duration.ofMinutes(1));
            assertThat(status(send(background(get("/admin/institutions"))))).isEqualTo(200);
            assertThat(status(send(background(get("/admin/institutions/details?ids=" + id))))).isEqualTo(200);
        }
        advance(Duration.ofMinutes(1));
        MvcResult expired = send(background(get("/admin/institutions")));
        assertThat(status(expired)).as("最後一次操作之後 16 分鐘，只有背景重抓就閒置登出").isEqualTo(401);
        assertThat(errorCode(expired)).isEqualTo("SESSION_EXPIRED");
        assertThat(sessionStatus(in)).isEqualTo(401);
    }

    @Test
    void theSameReadsWithoutTheHeaderKeepTheSessionAlive() throws Exception {
        String id = create().get("id").asString();
        for (String path : List.of("/admin/institutions", "/admin/institutions/details?ids=" + id)) {
            for (int i = 0; i < 4; i++) {
                advance(Duration.ofMinutes(10));
                assertThat(status(send(admin(get(path), in)))).as(path + " 沒帶標頭，算一次活動").isEqualTo(200);
            }
        }
    }

    @Test
    void theHeaderOnAWriteIsIgnoredAndTheWriteCountsAsActivity() throws Exception {
        advance(Duration.ofMinutes(10));
        MvcResult created = send(body(post("/admin/institutions").header("X-Custody-Background", "1"),
            createJson("星河範例股份有限公司", taxId, hex(64).toUpperCase(), expiry(), "[]")));
        assertThat(status(created)).as(created.getResponse().getContentAsString()).isEqualTo(200);
        advance(Duration.ofMinutes(10));
        assertThat(status(send(background(get("/admin/institutions"))))).as("登入後 20 分鐘，但新增客戶是 10 分鐘前的活動").isEqualTo(200);
    }

    @Test
    void everyActionAnswersWithTheDetailAsItIsAfterTheAction() throws Exception {
        // 後台直接用操作的回應更新畫面、不再重抓：回應去掉附帶的欄位後，要與緊接著查的單筆詳情相同
        JsonNode created = create();
        String id = created.get("id").asString(), path = "/admin/institutions/" + id;
        String fp = hex(64).toUpperCase();
        assertSameAsDetail(id, send(body(patch(path), "{\"name\":\"星河綜合範例\",\"taxId\":\"" + taxId + "\",\"contactName\":\"林怡安\","
            + "\"contactEmail\":\"it-ops@xinghe.client.example\",\"contactPhone\":\"\",\"note\":\"\"}")));
        assertSameAsDetail(id, send(body(post(path + "/client-cert"), "{\"password\":\"" + PASSWORD + "\",\"fingerprint\":\"" + fp + "\",\"expiresAt\":\"" + expiry() + "\"}")));
        JsonNode r = assertSameAsDetail(id, send(body(post(path + "/address"), "{\"password\":\"" + PASSWORD + "\",\"assetsMigrated\":true}")));
        assertThat(r.has("addressChange")).isTrue();
        assertSameAsDetail(id, send(body(put(path + "/ip-allowlist"), "{\"password\":\"" + PASSWORD + "\",\"ips\":[\"203.0.113.10\"]}")));
        // 簽核鎖的三個操作回應也是操作後的完整詳情
        TestSigner lock = TestSigner.random();
        String address = r.get("addressChange").get("next").get("address").asString();
        String challenge = String.join("\n", "Key Manager sign-lock binding", "Customer: " + created.get("code").asString(), "Address: " + address,
            "Lock: " + lock.address(), "Nonce: 0123456789abcdef");
        ObjectNode add = JSON.createObjectNode().put("password", PASSWORD).put("lockAddress", lock.address()).put("note", "經辦").put("challenge", challenge)
            .put("signature", lock.signText(challenge));
        JsonNode withLock = assertSameAsDetail(id, send(body(post(path + "/sign-lock/keys"), add.toString())));
        String keyId = withLock.get("signLock").get("keys").get(0).get("id").asString();
        assertThat(assertSameAsDetail(id, send(body(put(path + "/sign-lock"), "{\"password\":\"" + PASSWORD + "\",\"required\":true}")))
            .get("signLock").get("required").asBoolean()).isTrue();
        assertThat(assertSameAsDetail(id, send(body(put(path + "/sign-lock"), "{\"password\":\"" + PASSWORD + "\",\"required\":false}")))
            .get("pendingChanges")).as("關閉走冷卻期").isNotEmpty();
        in = afterCooldown();
        assertThat(assertSameAsDetail(id, send(body(post(path + "/sign-lock/keys/" + keyId + "/remove"), pw(PASSWORD)))).get("pendingChanges")).hasSize(1);
        in = afterCooldown();
        assertThat(detail(id).get("signLock").get("keys")).isEmpty();
        Seeded withKey = addKey(id, created.get("code").asString(), fp, taxId, "active");
        assertSameAsDetail(id, send(body(post(path + "/api-keys/" + withKey.keyId() + "/revoke"), pw(PASSWORD))));
        r = assertSameAsDetail(id, send(body(post(path + "/activation-code"), pw(PASSWORD))));
        assertThat(r.has("activationCode") && r.has("activationExpiresAt") && r.has("activationUsableFrom")).isTrue();
        assertSameAsDetail(id, send(body(post(path + "/suspend"), pw(PASSWORD))));
        r = assertSameAsDetail(id, send(body(post(path + "/resume"), "{\"password\":\"" + PASSWORD + "\",\"reissue\":true}")));
        assertThat(r.has("activationCode") && r.has("activationExpiresAt")).isTrue();
        assertSameAsDetail(id, send(body(post(path + "/suspend"), pw(PASSWORD))));
        r = assertSameAsDetail(id, send(body(post(path + "/resume"), "{\"password\":\"" + PASSWORD + "\",\"reissue\":false}")));
        assertThat(r.has("activationCode") || r.has("activationExpiresAt")).isFalse();

        // 後台把同一份詳情也當列表的那一列用：列表的每個欄位詳情都要有、值相同（列表另附的目前地址除外，詳情裡是 addresses）
        JsonNode row = null;
        for (JsonNode n : body(send(admin(get("/admin/institutions"), in))).get("data")) if (n.get("id").asString().equals(id)) row = n;
        assertThat(row).isNotNull();
        for (String field : row.propertyNames()) {
            if (!field.equals("activeAddress")) assertThat(r.get(field)).as(field).isEqualTo(row.get(field));
        }
    }

    @Test
    void creatingAnswersWithTheDetailOfTheNewInstitution() throws Exception {
        // 後台把新增客戶的回應直接放進列表、不再重抓整份：回應去掉附帶的欄位後，要與緊接著查的單筆詳情相同
        JsonNode created = create();
        assertThat(created.has("signingAddress") && created.has("activationCode") && created.has("activationExpiresAt")).isTrue();
        ObjectNode bare = (ObjectNode) created.deepCopy();
        bare.remove(List.of("signingAddress", "activationCode", "activationExpiresAt"));
        assertThat(bare).isEqualTo(detail(created.get("id").asString()));
    }

    /** 操作成功、回應去掉附帶欄位後等於單筆詳情；回傳原本的回應，讓呼叫端再看附帶欄位。 */
    private JsonNode assertSameAsDetail(String id, MvcResult r) throws Exception {
        assertThat(status(r)).as(r.getResponse().getContentAsString()).isEqualTo(200);
        JsonNode out = body(r);
        ObjectNode bare = (ObjectNode) out.deepCopy();
        bare.remove(List.of("addressChange", "activationCode", "activationExpiresAt", "activationUsableFrom"));
        assertThat(bare).isEqualTo(detail(id));
        return out;
    }

    @Test
    void theListShowsTheFourStatusesFromTheKeysAndWhoSuspended() throws Exception {
        Seeded active = seed(), pending = seedWithoutKey(), mine = seed(), theirs = seed();
        app().update("update custody.institution set status = 'suspended', suspended_at = ?, suspended_by = 'admin' where id = ?", at(clock.instant()), mine.institutionId());
        app().update("update custody.institution set status = 'suspended', suspended_at = ?, suspended_by = 'institution', suspend_reason = '客戶自助凍結' where id = ?", at(clock.instant()), theirs.institutionId());
        Map<String, String> byId = new java.util.HashMap<>();
        for (JsonNode n : body(send(admin(get("/admin/institutions"), in))).get("data")) byId.put(n.get("id").asString(), n.get("displayStatus").asString());
        assertThat(byId).containsEntry(active.institutionId(), "active").containsEntry(pending.institutionId(), "pending")
            .containsEntry(mine.institutionId(), "suspended").containsEntry(theirs.institutionId(), "self-suspended");
    }

    @Test
    void theDetailCountsTheLastSevenDaysOfCallsLikeTheCallLogFilter() throws Exception {
        // 呼叫紀錄的時間由資料庫決定，時鐘要對齊資料庫的現在，窗口才算得準
        Instant dbNow = app().queryForObject(db().isSqlServer() ? "select sysdatetimeoffset()" : "select current_timestamp", OffsetDateTime.class).toInstant();
        clock.set(dbNow);
        in = loginFully(PASSWORD);
        Seeded s = seed();
        assertThat(status(send(ping(s)))).isEqualTo(200);
        assertThat(status(send(viaGateway(get("/v1/ping"), s.secret(), hex(64).toUpperCase(), CLIENT_IP)))).isGreaterThanOrEqualTo(400);   // 憑證不符：記在這家名下、算失敗

        JsonNode recent = detail(s.institutionId()).get("recentCalls");
        assertThat(recent.get("total").asLong()).isEqualTo(2);
        assertThat(recent.get("failed").asLong()).isEqualTo(1);
        Instant lastAt = Instant.parse(recent.get("lastAt").asString());
        assertThat(lastAt).isAfterOrEqualTo(dbNow.minusSeconds(60));
        assertWindow(recent);
        assertThat(callLogTotal(s.institutionId(), recent)).as("用回傳的區間查呼叫紀錄，筆數與統計相同").isEqualTo(2);

        // 窗口是台北日界的「今天含前 6 天」：呼叫那天算第 1 天，第 7 天的最後一刻還算，第 8 天 00:00 起滑出
        LocalDate callDay = LocalDate.ofInstant(lastAt, TAIPEI);

        // 伺服器的時鐘比資料庫慢、還停在前一天時：呼叫屬於明天，不算進統計，與預帶的篩選一致
        // （時鐘往回撥不重新登入：驗證碼不收比上次更早的時間步）
        clock.set(callDay.atStartOfDay(TAIPEI).toInstant().minusSeconds(1));
        recent = detail(s.institutionId()).get("recentCalls");
        assertThat(recent.get("total").asLong()).isZero();
        assertWindow(recent);
        assertThat(callLogTotal(s.institutionId(), recent)).isZero();

        clock.set(callDay.plusDays(7).atStartOfDay(TAIPEI).toInstant().minusSeconds(1));
        in = loginFully(PASSWORD);
        recent = detail(s.institutionId()).get("recentCalls");
        assertThat(recent.get("total").asLong()).isEqualTo(2);
        assertWindow(recent);
        assertThat(recent.get("from").asString()).as("呼叫那天是區間的第一天").isEqualTo(callDay.toString());
        assertThat(callLogTotal(s.institutionId(), recent)).isEqualTo(2);

        clock.set(callDay.plusDays(7).atStartOfDay(TAIPEI).toInstant());
        in = loginFully(PASSWORD);
        recent = detail(s.institutionId()).get("recentCalls");
        assertThat(recent.get("total").asLong()).isZero();
        assertThat(recent.get("failed").asLong()).isZero();
        assertThat(recent.get("lastAt").isNull()).isTrue();
        assertWindow(recent);
        assertThat(callLogTotal(s.institutionId(), recent)).isZero();
    }

    /** 區間是台北時間今天含前 6 天，日期依伺服器的時鐘。 */
    private void assertWindow(JsonNode recent) {
        LocalDate today = LocalDate.ofInstant(clock.instant(), TAIPEI);
        assertThat(recent.get("to").asString()).isEqualTo(today.toString());
        assertThat(recent.get("from").asString()).isEqualTo(today.minusDays(6).toString());
    }

    /** 用詳情回傳的區間查呼叫紀錄（後台「查看 API 呼叫紀錄」預帶的篩選）的總筆數。 */
    private int callLogTotal(String institutionId, JsonNode recent) throws Exception {
        MvcResult r = send(admin(get("/admin/call-logs?institutionId=" + institutionId
            + "&from=" + recent.get("from").asString() + "&to=" + recent.get("to").asString()), in));
        assertThat(status(r)).isEqualTo(200);
        return body(r).get("page").get("total").asInt();
    }

    @Test
    void everyHighRiskActionRefusesAWrongPasswordLeavesTheStateAloneAndLogsTheFailure() throws Exception {
        Seeded s = seed();
        String id = s.institutionId();
        String fp = hex(64).toUpperCase();
        Map<String, String> calls = new java.util.LinkedHashMap<>();
        calls.put("CLIENT_CERT_REPLACE", "POST /admin/institutions/" + id + "/client-cert|{\"password\":\"" + WRONG + "\",\"fingerprint\":\"" + fp + "\",\"expiresAt\":\"" + expiry() + "\"}");
        calls.put("ADDRESS_CHANGE", "POST /admin/institutions/" + id + "/address|{\"password\":\"" + WRONG + "\",\"assetsMigrated\":true}");
        calls.put("ACTIVATION_CODE_ISSUE", "POST /admin/institutions/" + id + "/activation-code|" + pw(WRONG));
        calls.put("IP_ALLOWLIST_UPDATE", "PUT /admin/institutions/" + id + "/ip-allowlist|{\"password\":\"" + WRONG + "\",\"ips\":[\"203.0.113.10\"]}");
        calls.put("API_KEY_REVOKE", "POST /admin/institutions/" + id + "/api-keys/" + s.keyId() + "/revoke|" + pw(WRONG));
        calls.put("CUSTOMER_SUSPEND", "POST /admin/institutions/" + id + "/suspend|" + pw(WRONG));
        calls.put("CUSTOMER_RESUME", "POST /admin/institutions/" + id + "/resume|" + pw(WRONG));
        for (Map.Entry<String, String> e : calls.entrySet()) {
            String[] parts = e.getValue().split("\\|", 2), head = parts[0].split(" ");
            MockHttpServletRequestBuilder b = head[0].equals("PUT") ? put(head[1]) : post(head[1]);
            MvcResult r = send(body(b, parts[1]));
            assertThat(status(r)).as(e.getKey()).isEqualTo(401);
            assertThat(errorCode(r)).as(e.getKey()).isEqualTo("PASSWORD_INVALID");
            assertThat(logRows(e.getKey(), "failed")).as(e.getKey() + " 留一筆失敗紀錄").isEqualTo(1);
            advance(Duration.ofMinutes(16));   // 失敗合計 5 次會鎖定，每次隔開
            in = loginFully(PASSWORD);
        }
        assertThat(statusOf(id)).isEqualTo("active");
        assertThat(count("select count(*) from custody.api_key where institution_id = ? and status = 'active'", id)).isEqualTo(1);
        assertThat(count("select count(*) from custody.institution_ip_allowlist where institution_id = ?", id)).isZero();
        assertThat(count("select count(*) from custody.activation_code where institution_id = ?", id)).as("沒有新啟用碼").isEqualTo(0);
    }

    @Test
    void changingTheAddressNeedsTheConfirmationCreatesANewKeyAndRetiresTheOldAddress() throws Exception {
        JsonNode created = create();
        String id = created.get("id").asString(), code = created.get("code").asString();
        String oldAddress = created.get("signingAddress").get("address").asString();

        MvcResult unconfirmed = send(body(post("/admin/institutions/" + id + "/address"), "{\"password\":\"" + PASSWORD + "\",\"reason\":\"輪替\"}"));
        assertThat(status(unconfirmed)).isEqualTo(400);
        assertThat(errorCode(unconfirmed)).isEqualTo("ASSETS_NOT_CONFIRMED");
        assertThat(count("select count(*) from custody.signing_address where institution_id = ?", id)).isEqualTo(1);

        MvcResult ok = send(body(post("/admin/institutions/" + id + "/address"), "{\"password\":\"" + PASSWORD + "\",\"reason\":\"定期輪替\",\"assetsMigrated\":true}"));
        assertThat(status(ok)).as(ok.getResponse().getContentAsString()).isEqualTo(200);
        JsonNode out = body(ok);
        String label = "KM-SIGN-" + code + "-2";
        JsonNode next = out.get("addressChange").get("next");
        assertThat(next.get("address").asString()).isEqualTo(Secp256k1.address(hsm.publicKey(label)));
        assertThat(out.get("addressChange").get("previous").get("address").asString()).isEqualTo(oldAddress);

        JsonNode addresses = out.get("addresses");
        assertThat(addresses).hasSize(2);
        assertThat(addresses.get(0).get("status").asString()).isEqualTo("active");
        assertThat(addresses.get(1).get("status").asString()).as("舊地址保留為歷史").isEqualTo("retired");
        assertThat(count("select count(*) from custody.signing_address where institution_id = ? and retired_at is null", id)).isEqualTo(1);
        assertThat(count("select address_seq_next from custody.institution where id = ?", id)).isEqualTo(3);
        assertThat(app().queryForObject("select detail from custody.admin_log where seq > ? and action = 'ADDRESS_CHANGE'", String.class, logBase)).contains(oldAddress).contains("定期輪替");
    }

    @Test
    void anAddressChangeWhenTheHsmIsDownChangesNothing() throws Exception {
        JsonNode created = create();
        String id = created.get("id").asString();
        hsm.down = true;
        MvcResult r = send(body(post("/admin/institutions/" + id + "/address"), "{\"password\":\"" + PASSWORD + "\",\"assetsMigrated\":true}"));
        assertThat(status(r)).isEqualTo(503);
        assertThat(count("select count(*) from custody.signing_address where institution_id = ? and retired_at is null", id)).isEqualTo(1);
        assertThat(count("select address_seq_next from custody.institution where id = ?", id)).isEqualTo(2);
    }

    @Test
    void replacingTheCertificateChecksTheFingerprintIsNotUsedElsewhere() throws Exception {
        Seeded a = seed(), b = seed();
        String fp = hex(64).toUpperCase();
        MvcResult ok = send(body(post("/admin/institutions/" + a.institutionId() + "/client-cert"),
            "{\"password\":\"" + PASSWORD + "\",\"fingerprint\":\"" + fp + "\",\"expiresAt\":\"" + expiry() + "\",\"subject\":\"CN=new\"}"));
        assertThat(status(ok)).as(ok.getResponse().getContentAsString()).isEqualTo(200);
        assertThat(app().queryForObject("select cert_fingerprint from custody.institution where id = ?", String.class, a.institutionId())).as("冷卻期內還是舊的").isEqualTo(a.fingerprint());
        in = afterCooldown();
        assertThat(app().queryForObject("select cert_fingerprint from custody.institution where id = ?", String.class, a.institutionId())).isEqualTo(fp);
        MvcResult dup = send(body(post("/admin/institutions/" + b.institutionId() + "/client-cert"),
            "{\"password\":\"" + PASSWORD + "\",\"fingerprint\":\"" + fp + "\",\"expiresAt\":\"" + expiry() + "\"}"));
        assertThat(status(dup)).isEqualTo(409);
        assertThat(errorCode(dup)).isEqualTo("CERT_FINGERPRINT_IN_USE");
        assertThat(logRows("CLIENT_CERT_REPLACE", "ok")).as("申請一筆、生效一筆").isEqualTo(2);
    }

    @Test
    void theAllowlistTakesIpv4OrCidrUpTo20AndCanBeCleared() throws Exception {
        Seeded s = seed();
        String path = "/admin/institutions/" + s.institutionId() + "/ip-allowlist";
        MvcResult ok = send(body(put(path), "{\"password\":\"" + PASSWORD + "\",\"ips\":[\"203.0.113.10\",\"198.51.100.0/28\",\"203.0.113.10\"]}"));
        assertThat(status(ok)).as(ok.getResponse().getContentAsString()).isEqualTo(200);
        assertThat(body(ok).get("ipAllowlist")).as("重複的去掉").hasSize(2);
        assertThat(status(send(body(put(path), "{\"password\":\"" + PASSWORD + "\",\"ips\":[\"2001:db8::1\"]}")))).isEqualTo(400);
        assertThat(count("select count(*) from custody.institution_ip_allowlist where institution_id = ?", s.institutionId())).isEqualTo(2);
        assertThat(status(send(body(put(path), "{\"password\":\"" + PASSWORD + "\"}")))).as("沒帶 ips 不當成清空").isEqualTo(400);
        assertThat(status(send(body(put(path), "{\"password\":\"" + PASSWORD + "\",\"ips\":[\" \"]}")))).as("只有空白的項目也不當成清空").isEqualTo(400);
        assertThat(count("select count(*) from custody.institution_ip_allowlist where institution_id = ?", s.institutionId())).isEqualTo(2);
        assertThat(status(send(body(put(path), "{\"password\":\"" + PASSWORD + "\",\"ips\":[]}")))).as("明確送空陣列才清空").isEqualTo(200);
        assertThat(count("select count(*) from custody.institution_ip_allowlist where institution_id = ?", s.institutionId())).isZero();
    }

    @Test
    void regeneratingTheActivationCodeRevokesEveryKeySupersedesTheOldCodeAndReturnsTheNewOneOnce() throws Exception {
        Seeded s = seed();
        addKey(s, "grace");
        addActivationCode(s.institutionId(), "ACT-AAAA-BBBB-CCCC-DDDD", "pending", clock.instant());
        MvcResult r = send(body(post("/admin/institutions/" + s.institutionId() + "/activation-code"), pw(PASSWORD)));
        assertThat(status(r)).as(r.getResponse().getContentAsString()).isEqualTo(200);
        JsonNode out = body(r);
        assertThat(out.get("activationCode").asString()).matches("ACT-.*");
        assertThat(out.get("displayStatus").asString()).as("客戶回到待啟用").isEqualTo("pending");
        assertThat(count("select count(*) from custody.api_key where institution_id = ? and status <> 'revoked'", s.institutionId())).isZero();
        assertThat(count("select count(*) from custody.api_key where institution_id = ? and revoked_by = 'admin'", s.institutionId())).isEqualTo(2);
        assertThat(count("select count(*) from custody.activation_code where institution_id = ? and status = 'pending'", s.institutionId())).as("只有新的一組有效").isEqualTo(1);
        assertThat(count("select count(*) from custody.activation_code where institution_id = ? and status = 'superseded'", s.institutionId())).isEqualTo(1);
        assertThat(detail(s.institutionId()).toString()).doesNotContain(out.get("activationCode").asString());
    }

    @Test
    void revokingAKeyIsMarkedAsDoneByTheAdminAndCannotBeDoneTwiceOrForAnotherInstitution() throws Exception {
        Seeded s = seed(), other = seed();
        String base = "/admin/institutions/" + s.institutionId() + "/api-keys/";
        MvcResult ok = send(body(post(base + s.keyId() + "/revoke"), pw(PASSWORD)));
        assertThat(status(ok)).as(ok.getResponse().getContentAsString()).isEqualTo(200);
        assertThat(app().queryForObject("select revoked_by from custody.api_key where id = ?", String.class, s.keyId())).isEqualTo("admin");
        MvcResult again = send(body(post(base + s.keyId() + "/revoke"), pw(PASSWORD)));
        assertThat(status(again)).isEqualTo(409);
        assertThat(errorCode(again)).isEqualTo("KEY_ALREADY_REVOKED");
        assertThat(status(send(body(post(base + other.keyId() + "/revoke"), pw(PASSWORD))))).as("別家的 Key 當作不存在").isEqualTo(404);
        assertThat(statusOfKey(other.keyId())).isEqualTo("active");
    }

    @Test
    void aKeyWhoseGraceEndsRightNowIsStillUsableSoRegeneratingTheCodeRevokesIt() throws Exception {
        Seeded s = seed();
        Seeded old = addKey(s, "grace");
        app().update("update custody.api_key set grace_until = ? where id = ?", at(clock.instant()), old.keyId());
        MvcResult r = send(body(post("/admin/institutions/" + s.institutionId() + "/activation-code"), pw(PASSWORD)));
        assertThat(status(r)).as(r.getResponse().getContentAsString()).isEqualTo(200);
        assertThat(app().queryForObject("select revoked_by from custody.api_key where id = ?", String.class, old.keyId())).as("到期那一刻還算寬限中，跟登入檢查一致").isEqualTo("admin");
    }

    @Test
    void aKeyWhoseGracePeriodEndedCannotBeRevokedAgainByTheAdmin() throws Exception {
        Seeded s = seed();
        Seeded old = addKey(s, "grace-expired");
        MvcResult r = send(body(post("/admin/institutions/" + s.institutionId() + "/api-keys/" + old.keyId() + "/revoke"), pw(PASSWORD)));
        assertThat(status(r)).as(r.getResponse().getContentAsString()).isEqualTo(409);
        assertThat(errorCode(r)).isEqualTo("KEY_ALREADY_REVOKED");
        assertThat(statusOfKey(old.keyId())).as("資料列不被改成管理員撤銷").isEqualTo("grace");
    }

    String statusOfKey(String keyId) {
        return app().queryForObject("select status from custody.api_key where id = ?", String.class, keyId);
    }

    @Test
    void suspendingBlocksTheClientAndResumingAnAdminSuspensionKeepsTheKeys() throws Exception {
        Seeded s = seed();
        String path = "/admin/institutions/" + s.institutionId();
        MvcResult sus = send(body(post(path + "/suspend"), "{\"password\":\"" + PASSWORD + "\",\"reason\":\"對帳異常\"}"));
        assertThat(status(sus)).isEqualTo(200);
        assertThat(app().queryForMap("select status, suspended_by, suspend_reason from custody.institution where id = ?", s.institutionId()))
            .containsEntry("status", "suspended").containsEntry("suspended_by", "admin").containsEntry("suspend_reason", "對帳異常");
        assertError(mvc.perform(ping(s)).andReturn(), 403, "INSTITUTION_SUSPENDED");
        assertThat(status(send(body(post(path + "/suspend"), pw(PASSWORD))))).as("已經停用").isEqualTo(409);

        MvcResult res = send(body(post(path + "/resume"), pw(PASSWORD)));
        assertThat(status(res)).as(res.getResponse().getContentAsString()).isEqualTo(200);
        assertThat(body(res).has("activationCode")).as("管理員停用的預設不重發").isFalse();
        assertThat(statusOfKey(s.keyId())).as("原本的 API Key 繼續可用").isEqualTo("active");
        mvc.perform(ping(s)).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk());
        assertThat(status(send(body(post(path + "/resume"), pw(PASSWORD))))).as("沒有被停用").isEqualTo(409);
    }

    @Test
    void resumingASelfSuspendedClientRevokesEveryKeyAndReissuesByDefaultAndTheAdminCanOptOut() throws Exception {
        Seeded a = seed(), b = seed();
        for (Seeded s : List.of(a, b)) {
            app().update("update custody.institution set status = 'suspended', suspended_at = ?, suspended_by = 'institution', suspend_reason = '客戶自助凍結' where id = ?", at(clock.instant()), s.institutionId());
        }
        MvcResult def = send(body(post("/admin/institutions/" + a.institutionId() + "/resume"), pw(PASSWORD)));
        assertThat(status(def)).as(def.getResponse().getContentAsString()).isEqualTo(200);
        assertThat(body(def).get("activationCode").asString()).matches("ACT-.*");
        assertThat(statusOfKey(a.keyId())).as("預設一併撤銷").isEqualTo("revoked");
        assertThat(body(def).get("displayStatus").asString()).isEqualTo("pending");

        MvcResult optOut = send(body(post("/admin/institutions/" + b.institutionId() + "/resume"), "{\"password\":\"" + PASSWORD + "\",\"reissue\":false}"));
        assertThat(status(optOut)).isEqualTo(200);
        assertThat(body(optOut).has("activationCode")).isFalse();
        assertThat(statusOfKey(b.keyId())).as("取消選項，舊 API Key 繼續可用").isEqualTo("active");
        mvc.perform(ping(b)).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk());
    }

    @Test
    void twoSuspendsAtTheSameTimeLeaveOneWinner() throws Exception {
        Seeded s = seed();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            String path = "/admin/institutions/" + s.institutionId() + "/suspend";
            Future<Integer> x = pool.submit(() -> status(send(body(post(path), pw(PASSWORD)))));
            Future<Integer> y = pool.submit(() -> status(send(body(post(path), pw(PASSWORD)))));
            assertThat(List.of(x.get(30, TimeUnit.SECONDS), y.get(30, TimeUnit.SECONDS))).containsExactlyInAnyOrder(200, 409);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void aKeyAlreadyRegisteredToAnotherAddressIsNeverBoundToANewCustomer() throws Exception {
        String label = nextLabel();
        byte[] foreign = hsm.generateKey(label);   // 例如資料庫還原後編號重來，HSM 裡留著舊客戶的金鑰
        Seeded owner = seed();
        app().update("insert into custody.signing_address (id, institution_id, seq, hsm_key_label, address, public_key) values (?, ?, 1, ?, ?, ?)",
            "adr_" + hex(12), owner.institutionId(), "KM-SIGN-OLD-" + hex(6), Secp256k1.address(foreign), Secp256k1.toHex(foreign));
        int institutions = count("select count(*) from custody.institution");
        MvcResult r = send(body(post("/admin/institutions"), createJson("星河範例股份有限公司", taxId, hex(64).toUpperCase(), expiry(), "[]")));
        assertThat(status(r)).isEqualTo(409);
        assertThat(errorCode(r)).isEqualTo("HSM_KEY_ALREADY_REGISTERED");
        assertThat(count("select count(*) from custody.institution")).isEqualTo(institutions);
        // 這個編號的金鑰代號已經被占用：把編號讓給一家既有客戶，後面的測試才不會每次都撞到
        app().update("update custody.institution set code = ? where id = ?", label.replace("KM-SIGN-", "").replaceAll("-1$", ""), owner.institutionId());
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void twoKeysWithTheSameLabelInTheHsmAreReportedNotRetried(CapturedOutput output) throws Exception {
        String label = nextLabel();
        hsm.duplicateLabels.add(label);   // HSM 裡這個代號有兩把金鑰，不會自己好
        try {
            int institutions = count("select count(*) from custody.institution");
            MvcResult r = send(body(post("/admin/institutions"), createJson("星河範例股份有限公司", taxId, hex(64).toUpperCase(), expiry(), "[]")));
            assertThat(status(r)).isEqualTo(409);
            assertThat(errorCode(r)).isEqualTo("HSM_KEY_LABEL_DUPLICATE");
            assertThat(r.getResponse().getHeader("Retry-After")).isNull();
            assertThat(count("select count(*) from custody.institution")).isEqualTo(institutions);
            assertThat(output).contains("新增簽名地址失敗：HSM 有不只一把 HSM 金鑰代號 " + label + " 的金鑰");
        } finally {
            hsm.duplicateLabels.remove(label);
        }
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aPrivateKeyWithoutItsPublicKeyAsksToRetryAndLeavesTheLabelInTheLog(CapturedOutput output) throws Exception {
        String label = nextLabel();
        hsm.privateKeyOnlyLabels.add(label);   // 跟另一個請求同時在建時看到的一樣：查不到公鑰、產生時又說已有私鑰
        try {
            int institutions = count("select count(*) from custody.institution");
            MvcResult r = send(body(post("/admin/institutions"), createJson("星河範例股份有限公司", taxId, hex(64).toUpperCase(), expiry(), "[]")));
            assertThat(status(r)).isEqualTo(503);
            assertThat(errorCode(r)).isEqualTo("CONCURRENT_OPERATION");
            assertThat(r.getResponse().getHeader("Retry-After")).isEqualTo("5");
            assertThat(count("select count(*) from custody.institution")).isEqualTo(institutions);
            assertThat(output).contains("新增簽名地址暫時失敗，請稍後重試：HSM 已有 HSM 金鑰代號 " + label + " 的金鑰");
        } finally {
            hsm.privateKeyOnlyLabels.remove(label);
        }
    }

    @Test
    void twoCreatesAtTheSameTimeGetDifferentCodesAndTheirOwnKeys() throws Exception {
        int keys = hsm.generateCalls.get();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<MvcResult> a = pool.submit(() -> send(body(post("/admin/institutions"), createJson("甲公司", taxId, hex(64).toUpperCase(), expiry(), "[]"))));
            Future<MvcResult> b = pool.submit(() -> send(body(post("/admin/institutions"), createJson("乙公司", newTaxId(), hex(64).toUpperCase(), expiry(), "[]"))));
            MvcResult x = a.get(60, TimeUnit.SECONDS), y = b.get(60, TimeUnit.SECONDS);
            assertThat(status(x)).as(x.getResponse().getContentAsString()).isEqualTo(200);
            assertThat(status(y)).as(y.getResponse().getContentAsString()).isEqualTo(200);
            assertThat(body(x).get("code").asString()).isNotEqualTo(body(y).get("code").asString());
            assertThat(body(x).get("signingAddress").get("address").asString()).isNotEqualTo(body(y).get("signingAddress").get("address").asString());
        } finally {
            pool.shutdownNow();
        }
        assertThat(hsm.generateCalls.get()).as("各自一把，沒有多的").isEqualTo(keys + 2);
    }

    @Test
    void aWrongPasswordOnAnAddressChangeNeverTouchesTheHsm() throws Exception {
        String id = create().get("id").asString();
        int keys = hsm.generateCalls.get();
        MvcResult r = send(body(post("/admin/institutions/" + id + "/address"), "{\"password\":\"" + WRONG + "\",\"assetsMigrated\":true}"));
        assertThat(status(r)).isEqualTo(401);
        assertThat(hsm.generateCalls.get()).as("密碼驗錯就不向 HSM 要金鑰").isEqualTo(keys);
    }

    @Test
    void resumingAnAdminSuspensionCanStillAskForReissue() throws Exception {
        Seeded s = seed();
        String path = "/admin/institutions/" + s.institutionId();
        assertThat(status(send(body(post(path + "/suspend"), pw(PASSWORD))))).isEqualTo(200);
        MvcResult r = send(body(post(path + "/resume"), "{\"password\":\"" + PASSWORD + "\",\"reissue\":true}"));
        assertThat(status(r)).as(r.getResponse().getContentAsString()).isEqualTo(200);
        assertThat(body(r).get("activationCode").asString()).matches("ACT-.*");
        assertThat(statusOfKey(s.keyId())).isEqualTo("revoked");
    }

    @Test
    void aCertificateThatExpiresTodayIsAcceptedButYesterdayIsNot() throws Exception {
        assertThat(status(send(body(post("/admin/institutions"), createJson("星河", taxId, hex(64).toUpperCase(), today().toString(), "[]"))))).isEqualTo(200);
        assertThat(status(send(body(post("/admin/institutions"), createJson("星河", taxId, hex(64).toUpperCase(), today().minusDays(1).toString(), "[]"))))).isEqualTo(400);
    }

    @Test
    void aCertificateExpiryBeyondYear9999IsRejectedAsInvalidInput() throws Exception {
        MvcResult created = send(body(post("/admin/institutions"), createJson("星河", taxId, hex(64).toUpperCase(), "+10000-01-01", "[]")));
        assertThat(status(created)).as(created.getResponse().getContentAsString()).isEqualTo(400);
        assertThat(errorCode(created)).isEqualTo("INVALID_REQUEST");

        Seeded s = seed();
        for (String day : List.of("+10000-01-01", "+999999999-12-31")) {
            MvcResult replaced = send(body(post("/admin/institutions/" + s.institutionId() + "/client-cert"),
                "{\"password\":\"" + PASSWORD + "\",\"fingerprint\":\"" + hex(64).toUpperCase() + "\",\"expiresAt\":\"" + day + "\"}"));
            assertThat(status(replaced)).as(day + " " + replaced.getResponse().getContentAsString()).isEqualTo(400);
            assertThat(errorCode(replaced)).isEqualTo("INVALID_REQUEST");
        }
        assertThat(app().queryForObject("select cert_fingerprint from custody.institution where id = ?", String.class, s.institutionId())).isEqualTo(s.fingerprint());
    }

    @Test
    void phoneAndEmailMustBeAsciiSoTheyFitTheColumns() throws Exception {
        String fp = hex(64).toUpperCase();
        assertThat(status(send(body(post("/admin/institutions"), createJson("星河", taxId, fp, expiry(), "[]").replace("02-2345-6789", "０２－２３４５"))))).isEqualTo(400);
        assertThat(status(send(body(post("/admin/institutions"), createJson("星河", taxId, fp, expiry(), "[]").replace("it-ops@", "資訊@"))))).isEqualTo(400);
        assertThat(status(send(body(post("/admin/institutions"), createJson("星河", taxId, fp, expiry(), "[]").replace("02-2345-6789", "+886 2 2345-6789 #12"))))).isEqualTo(200);
    }

    @Test
    void customerTextWithANulCharacterIsRejectedAndNothingIsStored() throws Exception {
        String id = create().get("id").asString();
        String before = app().queryForObject("select name from custody.institution where id = ?", String.class, id);
        for (String[] c : new String[][] {{"name", "公司名稱"}, {"contactName", "聯絡人"}, {"contactEmail", "聯絡 Email "}, {"note", "備註"}}) {
            ObjectNode n = (ObjectNode) JSON.readTree(profile());
            n.put(c[0], "a\0" + n.get(c[0]).asString());
            n.put("password", PASSWORD);
            MvcResult r = send(body(patch("/admin/institutions/" + id), JSON.writeValueAsString(n)));
            assertThat(status(r)).as(c[0]).isEqualTo(400);
            assertThat(body(r).get("error").get("message").asString()).isEqualTo(c[1] + "不可含 NUL 字元。");
        }
        MvcResult suspend = send(body(post("/admin/institutions/" + id + "/suspend"), "{\"password\":\"" + PASSWORD + "\",\"reason\":\"a\\u0000b\"}"));
        assertThat(status(suspend)).isEqualTo(400);
        assertThat(body(suspend).get("error").get("message").asString()).isEqualTo("原因不可含 NUL 字元。");
        int keys = hsm.generateCalls.get();
        MvcResult address = send(body(post("/admin/institutions/" + id + "/address"), "{\"password\":\"" + PASSWORD + "\",\"reason\":\"a\\u0000b\",\"assetsMigrated\":true}"));
        assertThat(status(address)).isEqualTo(400);
        assertThat(body(address).get("error").get("message").asString()).isEqualTo("原因不可含 NUL 字元。");
        MvcResult cert = send(body(post("/admin/institutions/" + id + "/client-cert"),
            "{\"password\":\"" + PASSWORD + "\",\"fingerprint\":\"" + hex(64).toUpperCase() + "\",\"expiresAt\":\"" + expiry() + "\",\"subject\":\"CN=a\\u0000b\"}"));
        assertThat(status(cert)).isEqualTo(400);
        assertThat(body(cert).get("error").get("message").asString()).isEqualTo("憑證主體不可含 NUL 字元。");
        MvcResult created = send(body(post("/admin/institutions"), createJson("星河", newTaxId(), hex(64).toUpperCase(), expiry(), "[]").replace("CN=xinghe", "CN=a\\u0000b")));
        assertThat(status(created)).isEqualTo(400);
        assertThat(body(created).get("error").get("message").asString()).isEqualTo("憑證主體不可含 NUL 字元。");
        assertThat(hsm.generateCalls.get()).as("驗證沒過就不碰 HSM").isEqualTo(keys);
        assertThat(count("select count(*) from custody.pending_change where institution_id = ?", id)).as("沒有登記待生效的憑證更換").isZero();
        assertThat(count("select count(*) from custody.signing_address where institution_id = ?", id)).isEqualTo(1);
        Map<String, Object> row = app().queryForMap("select name, status from custody.institution where id = ?", id);
        assertThat(row).containsEntry("name", before).containsEntry("status", "active");
    }

    // 例子放在 src/test/resources/phone-examples.json，前端用 `npm run check:phone` 拿同一份檔案驗它的 PHONE；改規則時改那個檔。
    static final List<String> PHONES_OK = phoneExamples("accept");
    static final List<String> PHONES_BAD = phoneExamples("reject");

    static List<String> phoneExamples(String kind) {
        try (var in = AbstractInstitutionAdminTest.class.getResourceAsStream("/phone-examples.json")) {
            List<String> out = new ArrayList<>();
            for (JsonNode n : JSON.readTree(in).get(kind)) out.add(n.asString());
            return List.copyOf(out);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    String profile() {
        return "{\"name\":\"星河範例股份有限公司\",\"taxId\":\"" + taxId + "\",\"contactName\":\"林怡安\",\"contactEmail\":\"it-ops@xinghe.client.example\",\"note\":\"測試\"}";
    }

    /** 把 json 的 contactPhone 換成 phone（null 就拿掉），交給 JSON 函式庫跳脫 tab 之類的字元。 */
    String withPhone(String json, String phone) {
        ObjectNode n = (ObjectNode) JSON.readTree(json);
        if (phone == null) n.remove("contactPhone");
        else n.put("contactPhone", phone);
        return JSON.writeValueAsString(n);
    }

    String phoneOf(String id) {
        return app().queryForObject("select contact_phone from custody.institution where id = ?", String.class, id);
    }

    @Test
    void aPhoneOutsideTheFormatIsRefusedOnCreateAndNothingIsCreated() throws Exception {
        int institutions = count("select count(*) from custody.institution"), keys = hsm.generateCalls.get();
        for (String phone : PHONES_BAD) {
            MvcResult r = send(body(post("/admin/institutions"), withPhone(createJson("星河", taxId, hex(64).toUpperCase(), expiry(), "[]"), phone)));
            assertThat(status(r)).as(phone).isEqualTo(400);
            assertThat(errorCode(r)).as(phone).isEqualTo("INVALID_REQUEST");
        }
        assertThat(count("select count(*) from custody.institution")).isEqualTo(institutions);
        assertThat(hsm.generateCalls.get()).as("驗證沒過就不碰 HSM").isEqualTo(keys);
    }

    @Test
    void editingAcceptsEveryPhoneInsideTheFormatAndStoresItTrimmed() throws Exception {
        String id = create().get("id").asString();
        for (String phone : PHONES_OK) {
            MvcResult r = send(body(patch("/admin/institutions/" + id), withPhone(profile(), phone)));
            assertThat(status(r)).as(phone).isEqualTo(200);
            assertThat(body(r).get("contactPhone").asString()).as(phone).isEqualTo(phone.strip());
            assertThat(phoneOf(id)).as(phone).isEqualTo(phone.strip());
        }
    }

    @Test
    void editingRefusesAPhoneOutsideTheFormatAndKeepsTheOldOne() throws Exception {
        String id = create().get("id").asString();
        for (String phone : PHONES_BAD) {
            MvcResult r = send(body(patch("/admin/institutions/" + id), withPhone(profile(), phone)));
            assertThat(status(r)).as(phone).isEqualTo(400);
            assertThat(errorCode(r)).as(phone).isEqualTo("INVALID_REQUEST");
        }
        assertThat(phoneOf(id)).isEqualTo("02-2345-6789");
        assertThat(count("select count(*) from custody.admin_log where seq > ? and action = 'CUSTOMER_UPDATE'", logBase)).as("沒改成就沒有操作紀錄").isZero();
    }

    @Test
    void anEmptyPhoneStaysAllowedAndClearsTheStoredOne() throws Exception {
        String id = create().get("id").asString();
        for (String phone : new String[] {"", "   ", null}) {
            app().update("update custody.institution set contact_phone = '02-2345-6789' where id = ?", id);
            MvcResult r = send(body(patch("/admin/institutions/" + id), withPhone(profile(), phone)));
            assertThat(status(r)).as("[" + phone + "]").isEqualTo(200);
            assertThat(phoneOf(id)).as("[" + phone + "]").isNull();
        }
    }

    @Test
    void aStoredPhoneFromBeforeTheRuleIsStillListedAndOnlyRefusedWhenEdited() throws Exception {
        String id = create().get("id").asString();
        app().update("update custody.institution set contact_phone = ? where id = ?", "#123", id);   // 舊規則收、新規則不收
        assertThat(detail(id).get("contactPhone").asString()).isEqualTo("#123");
        MvcResult list = send(admin(get("/admin/institutions"), in));
        assertThat(status(list)).isEqualTo(200);
        List<String> listed = new ArrayList<>();
        for (JsonNode n : body(list).get("data")) if (n.get("id").asString().equals(id)) listed.add(n.get("contactPhone").asString());
        assertThat(listed).containsExactly("#123");
        assertThat(status(send(body(post("/admin/institutions/" + id + "/suspend"), pw(PASSWORD))))).as("其他操作不看電話").isEqualTo(200);

        assertThat(status(send(body(patch("/admin/institutions/" + id), withPhone(profile(), "#123"))))).isEqualTo(400);
        assertThat(phoneOf(id)).isEqualTo("#123");
        assertThat(status(send(body(patch("/admin/institutions/" + id), withPhone(profile(), "02-2345-6789"))))).isEqualTo(200);
        assertThat(phoneOf(id)).isEqualTo("02-2345-6789");
    }

    @Test
    void regeneratingDoesNotRelabelAKeyWhoseGracePeriodAlreadyEnded() throws Exception {
        Seeded s = seed();
        Seeded old = addKey(s, "grace-expired");
        MvcResult r = send(body(post("/admin/institutions/" + s.institutionId() + "/activation-code"), pw(PASSWORD)));
        assertThat(status(r)).isEqualTo(200);
        assertThat(app().queryForObject("select revoked_by from custody.api_key where id = ?", String.class, old.keyId())).as("本來就失效，不算管理員撤銷").isNull();
        assertThat(app().queryForObject("select detail from custody.admin_log where seq > ? and action = 'ACTIVATION_CODE_ISSUE'", String.class, logBase)).doesNotContain(old.hint());
        JsonNode keys = detail(s.institutionId()).get("apiKeys");
        for (JsonNode k : keys) assertThat(k.get("status").asString()).isEqualTo("revoked");
    }

    @Test
    void everyAdminEventMakesItsMailForTheTechnicalContactAndAWrongPasswordMakesNone() throws Exception {
        JsonNode created = create();
        String id = created.get("id").asString(), code = created.get("code").asString();
        String oldAddress = created.get("signingAddress").get("address").asString();
        String contact = "it-ops@xinghe.client.example";

        List<Map<String, Object>> made = mails(id, "institution-created");
        assertThat(made).hasSize(1);
        assertThat(mailTo(made.get(0).get("id"))).containsExactly(contact);
        assertThat((String) made.get(0).get("subject")).contains("星河範例股份有限公司");
        assertThat((String) made.get(0).get("body")).contains("林怡安", code).doesNotContain("{{", "https://");   // 不放文件網址

        assertThat(status(send(body(post("/admin/institutions/" + id + "/address"), "{\"password\":\"" + WRONG + "\",\"assetsMigrated\":true}")))).isEqualTo(401);
        assertThat(mails(id, "address-changed")).as("密碼閘門沒過，沒有信").isEmpty();
        JsonNode changed = body(send(body(post("/admin/institutions/" + id + "/address"), "{\"password\":\"" + PASSWORD + "\",\"reason\":\"輪替\",\"assetsMigrated\":true}")));
        List<Map<String, Object>> address = mails(id, "address-changed");
        assertThat(address).hasSize(1);
        assertThat((String) address.get(0).get("body")).contains(oldAddress, changed.get("addressChange").get("next").get("address").asString()).doesNotContain("{{");
        assertThat(mailTo(address.get(0).get("id"))).containsExactly(contact);

        String fp = hex(64).toUpperCase(), exp = expiry();
        assertThat(status(send(body(post("/admin/institutions/" + id + "/client-cert"), "{\"password\":\"" + PASSWORD + "\",\"fingerprint\":\"" + fp + "\",\"expiresAt\":\"" + exp + "\"}")))).isEqualTo(200);
        assertThat(mails(id, "cert-changed")).as("冷卻期過了才換，才寄").isEmpty();
        assertThat(mailTo(mails(id, "change-pending").get(0).get("id"))).containsExactly(contact);
        in = afterCooldown();
        List<Map<String, Object>> cert = mails(id, "cert-changed");
        assertThat(cert).hasSize(1);
        assertThat((String) cert.get(0).get("body")).contains(tw.bsos.hsmsigning.mail.MailService.formatFingerprint(fp), exp).doesNotContain("{{");

        Seeded withKey = addKey(id, code, fp, taxId, "active");
        assertThat(status(send(body(post("/admin/institutions/" + id + "/api-keys/" + withKey.keyId() + "/revoke"), pw(PASSWORD))))).isEqualTo(200);
        assertThat(status(send(body(post("/admin/institutions/" + id + "/activation-code"), pw(PASSWORD))))).isEqualTo(200);
        List<Map<String, Object>> revoked = mails(id, "key-revoked");
        assertThat(revoked).hasSize(2);
        assertThat(revoked).anyMatch(m -> ((String) m.get("body")).contains(withKey.hint()) && ((String) m.get("body")).contains("撤銷 API Key"));
        assertThat(revoked).anyMatch(m -> ((String) m.get("body")).contains("重新產生啟用碼"));
        revoked.forEach(m -> assertThat((String) m.get("body")).doesNotContain("{{"));

        assertThat(status(send(body(post("/admin/institutions/" + id + "/suspend"), "{\"password\":\"" + PASSWORD + "\",\"reason\":\"對帳異常\"}")))).isEqualTo(200);
        assertThat(status(send(body(post("/admin/institutions/" + id + "/resume"), pw(PASSWORD))))).isEqualTo(200);
        List<Map<String, Object>> state = mails(id, "institution-status");
        assertThat(state).hasSize(2);
        assertThat(state).anyMatch(m -> ((String) m.get("subject")).contains("停用") && ((String) m.get("body")).contains("對帳異常"));
        assertThat(state).anyMatch(m -> ((String) m.get("subject")).contains("恢復") && ((String) m.get("body")).contains("管理員恢復服務"));
    }

    @Test
    void resumingASelfSuspendedClientMakesTheStatusMailAndTheKeyMail() throws Exception {
        Seeded s = seed();
        app().update("update custody.institution set status = 'suspended', suspended_at = ?, suspended_by = 'institution', suspend_reason = '客戶自助凍結' where id = ?", at(clock.instant()), s.institutionId());
        assertThat(status(send(body(post("/admin/institutions/" + s.institutionId() + "/resume"), pw(PASSWORD))))).isEqualTo(200);
        assertThat(mails(s.institutionId(), "institution-status")).hasSize(1);
        List<Map<String, Object>> keys = mails(s.institutionId(), "key-revoked");
        assertThat(keys).as("恢復時預設一併撤銷 API Key 並重發啟用碼").hasSize(1);
        assertThat((String) keys.get(0).get("body")).contains(s.hint());
    }
}
