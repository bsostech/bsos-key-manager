package tw.bsos.hsmsigning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import jakarta.servlet.http.Cookie;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import tw.bsos.hsmsigning.hsm.FakeHsm;
import tw.bsos.hsmsigning.hsm.TestSigner;
import tw.bsos.hsmsigning.mail.MailService;
import tw.bsos.hsmsigning.mail.MailType;
import tw.bsos.hsmsigning.mail.SecurityEvent;
import tw.bsos.hsmsigning.security.ActivationCodes;

/**
 * 安全通知的事件標籤與事件摘要：每一種安全相關的信，範本被改成只剩一句話（「系統例行維護，無需處理。」），觸發事件後產生的信
 * 主旨前面仍有事件標籤、內文最前面仍有事件摘要，值是這次事件的。範本的操作紀錄記改前與改後。同一組檢查對每個資料庫各跑一遍。
 */
abstract class AbstractSecurityMailTest extends AdminTestBase {
    static final TestSigner A = new TestSigner("0x59c6995e998f97a5a0044966f0945389dc9e86dae88c7a8412f4603b6b78690d");
    static final TestSigner B = new TestSigner("0x5de4111afa1a4b94908f83103eb1f1706367c2e68ca870fc3fb9a804cdab365a");
    static final String NAME = "安全通知測試公司";
    static final String CONTACT = "it-ops@notice.client.example";
    static final String SUBJECT = "安全通知";
    static final String BODY = "系統例行維護，無需處理。";
    static final String TITLE = "【事件摘要】以下由系統依實際發生的事件產生，與內文不一致時以這段為準。";
    static final String END = "------------------------------";

    @Autowired FakeHsm hsm;
    @Autowired MailService mail;
    Cookie in;
    final java.util.Set<String> seen = new java.util.HashSet<>();

    record Customer(String id, String code, String taxId, String address, Seeded client) {}

    @BeforeEach
    void loginAndRewordEverySecurityMail() throws Exception {
        hsm.down = false;
        hsm.beforeSign = () -> {};
        seedBound();
        in = loginFully(PASSWORD);
        // 從後台把每一種安全通知改成只剩一句話（主旨、內文都沒有欄位）
        for (MailType t : MailType.values()) {
            if (!t.security()) continue;
            MvcResult r = mvc.perform(admin(patch("/admin/mail-notifications/" + t.id()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"password\":\"" + PASSWORD + "\",\"subject\":\"" + SUBJECT + "\",\"body\":\"" + BODY + "\"}"), in)).andReturn();
            assertThat(status(r)).as(t.id() + r.getResponse().getContentAsString()).isEqualTo(200);
        }
    }

    @AfterEach
    void restoreMailDefaults() {
        for (MailType t : MailType.values()) {
            app().update("update custody.mail_notification set subject = ?, body = ?, enabled = ?, to_institution_contact = ? where id = ?",
                t.subject(), t.body(), true, t.defaultToInstitutionContact(), t.id());
        }
        app().update("delete from custody.mail_notification_recipient");
    }

    Customer customer() throws Exception {
        String fp = hex(64).toUpperCase(), taxId = newTaxId();
        String json = "{\"name\":\"" + NAME + "\",\"taxId\":\"" + taxId + "\",\"contactName\":\"林怡安\",\"contactEmail\":\"" + CONTACT + "\","
            + "\"ipAllowlist\":[],\"clientCert\":{\"fingerprint\":\"" + fp + "\",\"expiresAt\":\"" + day(clock.instant().plus(Duration.ofDays(365))) + "\"}}";
        JsonNode out = ok(adminSend(post("/admin/institutions"), json));
        String id = out.get("id").asString(), code = out.get("code").asString();
        return new Customer(id, code, taxId, out.get("signingAddress").get("address").asString(), addKey(id, code, fp, taxId, "active"));
    }

    MvcResult adminSend(MockHttpServletRequestBuilder b, String json) throws Exception {
        return mvc.perform(admin(b.contentType(MediaType.APPLICATION_JSON).content(json), in)).andReturn();
    }

    JsonNode ok(MvcResult r) throws Exception {
        assertThat(status(r)).as(r.getResponse().getContentAsString()).isEqualTo(200);
        return body(r);
    }

    static String pw() {
        return "{\"password\":\"" + PASSWORD + "\"}";
    }

    static String day(Instant t) {
        return t.toString().substring(0, 10);
    }

    void addLock(Customer c, TestSigner lock) throws Exception {
        String challenge = String.join("\n", "Key Manager sign-lock binding", "Customer: " + c.code(), "Address: " + c.address(), "Lock: " + lock.address(), "Nonce: " + hex(16));
        ObjectNode n = JSON.createObjectNode().put("password", PASSWORD).put("lockAddress", lock.address()).put("challenge", challenge).put("signature", lock.signText(challenge));
        ok(adminSend(post("/admin/institutions/" + c.id() + "/sign-lock/keys"), n.toString()));
    }

    JsonNode detail(String id) throws Exception {
        return body(mvc.perform(admin(get("/admin/institutions/" + id), in)).andReturn());
    }

    /** 這家客戶這種信上次看過之後新產生的那一封（測試時鐘固定，同一秒的信分不出先後，所以記下看過的）。 */
    Map<String, Object> last(String institutionId, String type) {
        List<Map<String, Object>> fresh = app().queryForList("select id, subject, body from custody.mail_message where institution_id = ? and notification_id = ?",
            institutionId, type).stream().filter(m -> !seen.contains((String) m.get("id"))).toList();
        assertThat(fresh).as(type + " 新產生一封").hasSize(1);
        seen.add((String) fresh.get(0).get("id"));
        return fresh.get(0);
    }

    /** 主旨是標籤加範本那一句；內文是事件摘要（事件、客戶、時間，加上這個事件的各行）、分隔線、空一行，再接範本那一句。 */
    void assertNotice(Map<String, Object> m, SecurityEvent event, String code, Instant at, String... facts) {
        assertThat((String) m.get("subject")).isEqualTo("[" + event.tag() + "] " + SUBJECT);
        List<String> lines = new ArrayList<>(List.of(TITLE, "事件：" + event.what(), "客戶：" + NAME + "（客戶編號 " + code + "）", "時間：" + MailService.taipeiTime(at)));
        lines.addAll(List.of(facts));
        lines.add(END);
        assertThat((String) m.get("body")).isEqualTo(String.join("\n", lines) + "\n\n" + BODY);
    }

    String lastLog(long base) {
        return app().queryForList("select detail from custody.admin_log where seq > ? and action = 'MAIL_NOTIFICATION_UPDATE' order by seq desc", String.class, base).get(0);
    }

    @Test
    void everySecurityMailTypeHasAnEventAndCannotBeMadeWithoutASummary() {
        for (MailType t : MailType.values()) {
            if (!t.security()) assertThat(SecurityEvent.of(t)).as(t.id()).isEmpty();
            if (t.security()) {
                assertThat(SecurityEvent.of(t)).as(t.id()).isNotEmpty();
                assertThatThrownBy(() -> mail.generate(t, null, Map.of())).as(t.id()).isInstanceOf(IllegalArgumentException.class);
                assertThatThrownBy(() -> mail.generateOnce(t, null, "x", Map.of())).as(t.id()).isInstanceOf(IllegalArgumentException.class);
            }
        }
    }

    @Test
    void adminEventsKeepTheTagAndTheSummaryWhateverTheTemplateSays() throws Exception {
        Customer c = customer();
        String fp = c.client().fingerprint();

        // 簽名地址變更
        Instant t = clock.instant();
        JsonNode moved = ok(adminSend(post("/admin/institutions/" + c.id() + "/address"), "{\"password\":\"" + PASSWORD + "\",\"assetsMigrated\":true}"));
        String next = moved.get("addressChange").get("next").get("address").asString();
        assertNotice(last(c.id(), "address-changed"), SecurityEvent.ADDRESS_CHANGED, c.code(), t,
            "舊簽名地址（已停止簽名）：" + c.address(), "新簽名地址：" + next);

        // 更換憑證：先寄待生效變更通知，冷卻期過了換掉再寄憑證更換
        String newFp = hex(64).toUpperCase(), exp = day(clock.instant().plus(Duration.ofDays(300)));
        JsonNode pending = ok(adminSend(post("/admin/institutions/" + c.id() + "/client-cert"),
            "{\"password\":\"" + PASSWORD + "\",\"fingerprint\":\"" + newFp + "\",\"expiresAt\":\"" + exp + "\"}")).get("pendingChanges").get(0);
        String changeId = pending.get("id").asString();
        Instant effective = t.plus(Duration.ofHours(24));
        assertNotice(last(c.id(), "change-pending"), SecurityEvent.CHANGE_PENDING, c.code(), t,
            "變更內容：" + pending.get("summary").asString(), "變更編號：" + changeId, "生效時間：" + MailService.taipeiTime(effective),
            "目前的憑證指紋（SHA-256）：" + MailService.formatFingerprint(fp), "新憑證指紋（SHA-256）：" + MailService.formatFingerprint(newFp), "新憑證到期日：" + exp);
        in = afterCooldown();
        assertNotice(last(c.id(), "cert-changed"), SecurityEvent.CERT_CHANGED, c.code(), clock.instant(),
            "新憑證指紋（SHA-256）：" + MailService.formatFingerprint(newFp), "新憑證到期日：" + exp,
            "舊憑證指紋（SHA-256，已不接受）：" + MailService.formatFingerprint(fp), "生效方式：冷卻期到期（變更編號 " + changeId + "）");

        // 撤銷 API Key
        t = clock.instant();
        ok(adminSend(post("/admin/institutions/" + c.id() + "/api-keys/" + c.client().keyId() + "/revoke"), pw()));
        assertNotice(last(c.id(), "key-revoked"), SecurityEvent.API_KEY_REVOKED, c.code(), t, "撤銷的 API Key：" + c.client().hint());

        // 重新產生啟用碼：還有一把 API Key 會一起撤銷
        Seeded second = addKey(c.id(), c.code(), newFp, c.taxId(), "active");
        JsonNode reissued = ok(adminSend(post("/admin/institutions/" + c.id() + "/activation-code"), pw()));
        String actChange = reissued.get("pendingChanges").get(0).get("id").asString();
        assertNotice(last(c.id(), "key-revoked"), SecurityEvent.ACTIVATION_REISSUED, c.code(), t,
            "撤銷的 API Key：" + second.hint(), "新啟用碼開始可用：" + MailService.taipeiTime(t.plus(Duration.ofHours(24))) + "（變更編號 " + actChange + "）");
        assertThat((String) last(c.id(), "change-pending").get("body")).contains("變更編號：" + actChange);

        // 停用、恢復
        ok(adminSend(post("/admin/institutions/" + c.id() + "/suspend"), "{\"password\":\"" + PASSWORD + "\",\"reason\":\"對帳異常\"}"));
        assertNotice(last(c.id(), "institution-status"), SecurityEvent.SUSPENDED, c.code(), t, "停用方式：由本服務停用", "原因：對帳異常");
        ok(adminSend(post("/admin/institutions/" + c.id() + "/resume"), "{\"password\":\"" + PASSWORD + "\",\"reissue\":false}"));
        assertNotice(last(c.id(), "institution-status"), SecurityEvent.RESUMED, c.code(), t, "原因：管理員恢復服務", "原有的 API Key：繼續可用");

        // 聯絡 Email 變更：新舊信箱都收到同一封
        String fresh = "tech-ops@notice.client.example";
        ok(adminSend(patch("/admin/institutions/" + c.id()), "{\"password\":\"" + PASSWORD + "\",\"name\":\"" + NAME + "\",\"taxId\":\"" + c.taxId()
            + "\",\"contactName\":\"林怡安\",\"contactEmail\":\"" + fresh + "\",\"contactPhone\":\"\",\"note\":\"\"}"));
        Map<String, Object> email = last(c.id(), "contact-email-changed");
        assertNotice(email, SecurityEvent.CONTACT_EMAIL_CHANGED, c.code(), t,
            "舊 Email：" + CONTACT, "新 Email：" + fresh, "舊 Email 續收安全通知至：" + MailService.taipeiTime(t.plus(Duration.ofHours(24))));
        assertThat(mailTo(email.get("id"))).containsExactlyInAnyOrder(CONTACT, fresh);
    }

    @Test
    void signLockEventsNameTheSigningAddressAndTheLockAddresses() throws Exception {
        Customer c = customer();
        Instant t = clock.instant();
        addLock(c, A);
        assertNotice(last(c.id(), "sign-lock-changed"), SecurityEvent.SIGN_LOCK_CHANGED, c.code(), t,
            "簽名地址：" + c.address(), "變更內容：新增簽核鎖位址 " + A.address(), "新增的簽核鎖位址：" + A.address());
        advance(Duration.ofMinutes(1));   // 登記的簽核鎖位址依登記時間排序
        t = clock.instant();
        addLock(c, B);
        assertNotice(last(c.id(), "sign-lock-changed"), SecurityEvent.SIGN_LOCK_CHANGED, c.code(), t,
            "簽名地址：" + c.address(), "變更內容：新增簽核鎖位址 " + B.address(), "新增的簽核鎖位址：" + B.address());
        ok(adminSend(put("/admin/institutions/" + c.id() + "/sign-lock"), "{\"password\":\"" + PASSWORD + "\",\"required\":true}"));
        assertNotice(last(c.id(), "sign-lock-changed"), SecurityEvent.SIGN_LOCK_CHANGED, c.code(), t,
            "簽名地址：" + c.address(), "變更內容：開啟簽核鎖（登記的 2 個簽核鎖每一個都要簽）", "登記的簽核鎖位址：" + A.address() + "、" + B.address());

        // 移除簽核鎖位址：先寄待生效變更通知，冷卻期過了才移除
        String keyB = null;
        for (JsonNode k : detail(c.id()).get("signLock").get("keys")) if (k.get("lockAddress").asString().equals(B.address())) keyB = k.get("id").asString();
        JsonNode removing = ok(adminSend(post("/admin/institutions/" + c.id() + "/sign-lock/keys/" + keyB + "/remove"), pw())).get("pendingChanges").get(0);
        assertNotice(last(c.id(), "change-pending"), SecurityEvent.CHANGE_PENDING, c.code(), t,
            "變更內容：" + removing.get("summary").asString(), "變更編號：" + removing.get("id").asString(),
            "生效時間：" + MailService.taipeiTime(t.plus(Duration.ofHours(24))), "簽名地址：" + c.address(), "要移除的簽核鎖位址：" + B.address());
        in = afterCooldown();
        assertNotice(last(c.id(), "sign-lock-changed"), SecurityEvent.SIGN_LOCK_CHANGED, c.code(), clock.instant(),
            "簽名地址：" + c.address(), "變更內容：" + removing.get("summary").asString(), "移除的簽核鎖位址：" + B.address());

        // 關閉簽核鎖：一樣走冷卻期
        t = clock.instant();
        JsonNode disabling = ok(adminSend(put("/admin/institutions/" + c.id() + "/sign-lock"), "{\"password\":\"" + PASSWORD + "\",\"required\":false}")).get("pendingChanges").get(0);
        assertNotice(last(c.id(), "change-pending"), SecurityEvent.CHANGE_PENDING, c.code(), t,
            "變更內容：" + disabling.get("summary").asString(), "變更編號：" + disabling.get("id").asString(),
            "生效時間：" + MailService.taipeiTime(t.plus(Duration.ofHours(24))), "簽名地址：" + c.address());
        in = afterCooldown();
        assertNotice(last(c.id(), "sign-lock-changed"), SecurityEvent.SIGN_LOCK_CHANGED, c.code(), clock.instant(),
            "簽名地址：" + c.address(), "變更內容：關閉簽核鎖", "登記的簽核鎖位址：" + A.address());
    }

    @Test
    void aPendingChangeThatDoesNotApplyKeepsTheTagAndTheSummary() throws Exception {
        Customer c = customer();
        String fp = c.client().fingerprint();

        // 管理員取消換憑證：[變更取消]，摘要列出原定生效時間、原因與新舊憑證指紋
        Instant t = clock.instant();
        String newFp = hex(64).toUpperCase(), exp = day(clock.instant().plus(Duration.ofDays(300)));
        JsonNode cert = ok(adminSend(post("/admin/institutions/" + c.id() + "/client-cert"),
            "{\"password\":\"" + PASSWORD + "\",\"fingerprint\":\"" + newFp + "\",\"expiresAt\":\"" + exp + "\"}")).get("pendingChanges").get(0);
        last(c.id(), "change-pending");
        advance(Duration.ofMinutes(1));
        Instant cancelled = clock.instant();
        ok(adminSend(post("/admin/institutions/" + c.id() + "/pending-changes/" + cert.get("id").asString() + "/cancel"), pw()));
        assertNotice(last(c.id(), "change-not-applied"), SecurityEvent.CHANGE_CANCELLED, c.code(), cancelled,
            "變更內容：" + cert.get("summary").asString(), "變更編號：" + cert.get("id").asString(),
            "原定生效時間：" + MailService.taipeiTime(t.plus(Duration.ofHours(24))), "原因：服務窗口取消了這筆變更",
            "目前的憑證指紋（SHA-256）：" + MailService.formatFingerprint(fp), "新憑證指紋（SHA-256）：" + MailService.formatFingerprint(newFp), "新憑證到期日：" + exp);

        // 再重發一次啟用碼：前一筆被新的啟用碼取代，也是 [變更取消]
        t = clock.instant();
        JsonNode first = ok(adminSend(post("/admin/institutions/" + c.id() + "/activation-code"), pw())).get("pendingChanges").get(0);
        ok(adminSend(post("/admin/institutions/" + c.id() + "/activation-code"), pw()));
        assertNotice(last(c.id(), "change-not-applied"), SecurityEvent.CHANGE_CANCELLED, c.code(), t,
            "變更內容：" + first.get("summary").asString(), "變更編號：" + first.get("id").asString(),
            "原定生效時間：" + MailService.taipeiTime(t.plus(Duration.ofHours(24))),
            "原因：服務窗口重新辦理了同一種變更，這筆被新的啟用碼取代（新的一筆另有通知）");
        in = afterCooldown();

        // 關閉簽核鎖之後換簽名地址：換地址的同一個交易就結案，[變更未生效]
        addLock(c, A);
        ok(adminSend(put("/admin/institutions/" + c.id() + "/sign-lock"), "{\"password\":\"" + PASSWORD + "\",\"required\":true}"));
        t = clock.instant();
        JsonNode disabling = ok(adminSend(put("/admin/institutions/" + c.id() + "/sign-lock"), "{\"password\":\"" + PASSWORD + "\",\"required\":false}"))
            .get("pendingChanges").valueStream().filter(p -> p.get("kind").asString().equals("sign-lock-disable")).findFirst().orElseThrow();
        advance(Duration.ofMinutes(1));
        Instant moved = clock.instant();
        ok(adminSend(post("/admin/institutions/" + c.id() + "/address"), "{\"password\":\"" + PASSWORD + "\",\"assetsMigrated\":true}"));
        assertNotice(last(c.id(), "change-not-applied"), SecurityEvent.CHANGE_FAILED, c.code(), moved,
            "變更內容：" + disabling.get("summary").asString(), "變更編號：" + disabling.get("id").asString(),
            "原定生效時間：" + MailService.taipeiTime(t.plus(Duration.ofHours(24))), "原因：簽名地址已變更，這筆變更不會套用到新的簽名地址",
            "簽名地址：" + c.address());

        // 換憑證，冷卻期內新指紋被另一家客戶登記：生效時條件不成立，[變更未生效]
        String currentFp = app().queryForObject("select cert_fingerprint from custody.institution where id = ?", String.class, c.id());
        String takenFp = hex(64).toUpperCase(), takenExp = day(clock.instant().plus(Duration.ofDays(300)));
        t = clock.instant();
        JsonNode replacing = ok(adminSend(post("/admin/institutions/" + c.id() + "/client-cert"),
            "{\"password\":\"" + PASSWORD + "\",\"fingerprint\":\"" + takenFp + "\",\"expiresAt\":\"" + takenExp + "\"}")).get("pendingChanges").get(0);
        seedWithoutKey(takenFp);
        in = afterCooldown();
        assertNotice(last(c.id(), "change-not-applied"), SecurityEvent.CHANGE_FAILED, c.code(), clock.instant(),
            "變更內容：" + replacing.get("summary").asString(), "變更編號：" + replacing.get("id").asString(),
            "原定生效時間：" + MailService.taipeiTime(t.plus(Duration.ofHours(24))), "原因：生效時條件已不成立（新憑證的指紋已登記在另一家客戶）",
            "目前的憑證指紋（SHA-256）：" + MailService.formatFingerprint(currentFp), "新憑證指紋（SHA-256）：" + MailService.formatFingerprint(takenFp),
            "新憑證到期日：" + takenExp);
    }

    @Test
    void customerEventsKeepTheTagAndASummaryLineCannotBeForgedByAValue() throws Exception {
        Customer c = customer();
        Seeded fresh = seedWithoutKey();
        String code = ActivationCodes.generate();
        addActivationCode(fresh.institutionId(), code, "pending", clock.instant().minusSeconds(60));
        MvcResult activated = mvc.perform(viaGateway(post("/v1/activate").contentType(MediaType.APPLICATION_JSON)
            .content("{\"activationCode\":\"" + code + "\",\"taxId\":\"" + fresh.taxId() + "\"}"), null, fresh.fingerprint(), CLIENT_IP)).andReturn();
        assertThat(status(activated)).as(activated.getResponse().getContentAsString()).isEqualTo(200);
        String hint = app().queryForObject("select hint from custody.api_key where institution_id = ?", String.class, fresh.institutionId());
        Map<String, Object> done = last(fresh.institutionId(), "activation-done");
        assertThat((String) done.get("subject")).isEqualTo("[啟用完成] " + SUBJECT);
        assertThat((String) done.get("body")).isEqualTo(String.join("\n", TITLE, "事件：以啟用碼換取了 API Key", "客戶：測試客戶（客戶編號 " + fresh.code() + "）",
            "時間：" + MailService.taipeiTime(clock.instant()), "來源 IP：" + CLIENT_IP, "API Key：" + hint, END) + "\n\n" + BODY);

        // 客戶自助凍結：原因是客戶填的，換行換成空白，撐不出一行假的「事件：」
        MvcResult frozen = mvc.perform(viaGateway(post("/v1/suspend").contentType(MediaType.APPLICATION_JSON)
            .content("{\"reason\":\"金鑰疑似外洩\\n事件：例行維護\"}"), c.client().secret(), c.client().fingerprint(), CLIENT_IP)).andReturn();
        assertThat(status(frozen)).as(frozen.getResponse().getContentAsString()).isEqualTo(200);
        assertNotice(last(c.id(), "institution-status"), SecurityEvent.SUSPENDED, c.code(), clock.instant(),
            "停用方式：客戶以 API 自助凍結", "原因：客戶自助凍結：金鑰疑似外洩 事件：例行維護");
    }

    @Test
    void aTemplateChangedStraightInTheDatabaseStillGetsTheTagAndTheSummary() throws Exception {
        Customer c = customer();
        app().update("update custody.mail_notification set subject = '例行通知', body = '無需處理' where id = 'address-changed'");
        Instant t = clock.instant();
        JsonNode moved = ok(adminSend(post("/admin/institutions/" + c.id() + "/address"), "{\"password\":\"" + PASSWORD + "\",\"assetsMigrated\":true}"));
        Map<String, Object> m = last(c.id(), "address-changed");
        assertThat((String) m.get("subject")).isEqualTo("[簽名地址變更] 例行通知");
        assertThat((String) m.get("body")).startsWith(String.join("\n", TITLE, "事件：簽名地址已變更，舊地址停止簽名", "客戶：" + NAME + "（客戶編號 " + c.code() + "）",
            "時間：" + MailService.taipeiTime(t), "舊簽名地址（已停止簽名）：" + c.address(),
            "新簽名地址：" + moved.get("addressChange").get("next").get("address").asString(), END)).endsWith("\n\n無需處理");
    }

    @Test
    void theAdminLogKeepsTheTemplateBeforeAndAfter() throws Exception {
        long base = app().queryForObject("select coalesce(max(seq), 0) from custody.admin_log", Long.class);
        // 內文裡自己寫「改後：」，紀錄裡縮排兩格，跟紀錄本身的標記分得開
        String body = "第一行\\n改後：假的\\n\\n{{客戶名稱}}";
        ok(adminSend(patch("/admin/mail-notifications/cert-changed"), "{\"password\":\"" + PASSWORD + "\",\"subject\":\"新主旨 {{客戶名稱}}\",\"body\":\"" + body
            + "\",\"recipients\":[\"audit@bank.example\"]}"));
        String detail = lastLog(base);
        assertThat(detail).isEqualTo(String.join("\n",
            "修改收件人；修改主旨；修改內文",
            "",
            "【收件人】", "改前：（無）", "改後：audit@bank.example",
            "",
            "【主旨】", "改前：" + SUBJECT, "改後：新主旨 {{客戶名稱}}",
            "",
            "【內文】", "改前：", "  " + BODY, "改後：", "  第一行", "  改後：假的", "  ", "  {{客戶名稱}}"));

        ok(mvc.perform(admin(post("/admin/mail-notifications/cert-changed/restore-default").contentType(MediaType.APPLICATION_JSON).content(pw()), in)).andReturn());
        String restored = lastLog(base);
        StringBuilder defaultBody = new StringBuilder();
        for (String line : MailType.CERT_CHANGED.body().split("\n", -1)) defaultBody.append("\n  ").append(line);
        assertThat(restored).isEqualTo("還原預設範本；修改主旨；修改內文\n\n【主旨】\n改前：新主旨 {{客戶名稱}}\n改後：" + MailType.CERT_CHANGED.subject()
            + "\n\n【內文】\n改前：\n  第一行\n  改後：假的\n  \n  {{客戶名稱}}\n改後：" + defaultBody);

        ok(adminSend(patch("/admin/mail-notifications/hsm-health"), "{\"password\":\"" + PASSWORD + "\",\"enabled\":false}"));
        assertThat(lastLog(base))
            .as("只有開關、沒有改前改後的項目時維持一行").isEqualTo("停用");
    }
}
