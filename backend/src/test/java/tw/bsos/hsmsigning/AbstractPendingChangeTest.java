package tw.bsos.hsmsigning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import jakarta.servlet.http.Cookie;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import tw.bsos.hsmsigning.hsm.FakeHsm;
import tw.bsos.hsmsigning.hsm.TestSigner;

/**
 * 冷卻期：換憑證、重發啟用碼、關閉簽核鎖、移除簽核鎖位址先通知客戶，冷卻期（測試用預設 24 小時）過了才生效；
 * 客戶可以用目前的憑證（加上每一個簽核鎖的簽名）提早同意；管理員可以取消。同一組檢查對每個資料庫各跑一遍。
 */
abstract class AbstractPendingChangeTest extends AdminTestBase {
    static final TestSigner A = new TestSigner("0x59c6995e998f97a5a0044966f0945389dc9e86dae88c7a8412f4603b6b78690d");
    static final TestSigner B = new TestSigner("0x5de4111afa1a4b94908f83103eb1f1706367c2e68ca870fc3fb9a804cdab365a");
    static final String CONTACT = "it-ops@cooldown.client.example";

    @Autowired FakeHsm hsm;
    Cookie in;

    @BeforeEach
    void loginAdmin() throws Exception {
        hsm.down = false;
        hsm.beforeSign = () -> {};
        seedBound();
        in = loginFully(PASSWORD);
    }

    record Customer(String id, String code, String address, Seeded client) {}

    Customer customer() throws Exception {
        return customer(hex(64).toUpperCase());
    }

    Customer customer(String fp) throws Exception {
        String taxId = newTaxId();
        String json = "{\"name\":\"冷卻期測試公司\",\"taxId\":\"" + taxId + "\",\"contactName\":\"林怡安\",\"contactEmail\":\"" + CONTACT + "\","
            + "\"ipAllowlist\":[],\"clientCert\":{\"fingerprint\":\"" + fp + "\",\"expiresAt\":\"" + clock.instant().plus(Duration.ofDays(365)).toString().substring(0, 10) + "\"}}";
        MvcResult r = adminPost("/admin/institutions", json);
        assertThat(status(r)).as(r.getResponse().getContentAsString()).isEqualTo(200);
        JsonNode out = body(r);
        String id = out.get("id").asString(), code = out.get("code").asString();
        return new Customer(id, code, out.get("signingAddress").get("address").asString(), addKey(id, code, fp, taxId, "active"));
    }

    MvcResult adminPost(String path, String json) throws Exception {
        return mvc.perform(admin(post(path).contentType(MediaType.APPLICATION_JSON).content(json), in)).andReturn();
    }

    MvcResult adminPut(String path, String json) throws Exception {
        return mvc.perform(admin(put(path).contentType(MediaType.APPLICATION_JSON).content(json), in)).andReturn();
    }

    JsonNode detail(String id) throws Exception {
        return body(mvc.perform(admin(get("/admin/institutions/" + id), in)).andReturn());
    }

    JsonNode ok(MvcResult r) throws Exception {
        assertThat(status(r)).as(r.getResponse().getContentAsString()).isEqualTo(200);
        return body(r);
    }

    MvcResult replaceCert(Customer c, String fingerprint) throws Exception {
        return adminPost("/admin/institutions/" + c.id() + "/client-cert",
            "{\"password\":\"" + PASSWORD + "\",\"fingerprint\":\"" + fingerprint + "\",\"expiresAt\":\"" + clock.instant().plus(Duration.ofDays(300)).toString().substring(0, 10) + "\"}");
    }

    void addLock(Customer c, TestSigner lock) throws Exception {
        addLock(c, lock, null);
    }

    void addLock(Customer c, TestSigner lock, String note) throws Exception {
        String challenge = String.join("\n", "Key Manager sign-lock binding", "Customer: " + c.code(), "Address: " + c.address(), "Lock: " + lock.address(), "Nonce: " + hex(16));
        ObjectNode n = JSON.createObjectNode().put("password", PASSWORD).put("lockAddress", lock.address()).put("challenge", challenge).put("signature", lock.signText(challenge));
        if (note != null) n.put("note", note);
        ok(adminPost("/admin/institutions/" + c.id() + "/sign-lock/keys", n.toString()));
    }

    String keyIdOf(Customer c, TestSigner lock) throws Exception {
        for (JsonNode k : detail(c.id()).get("signLock").get("keys")) if (k.get("lockAddress").asString().equals(lock.address())) return k.get("id").asString();
        throw new AssertionError("沒有登記 " + lock.address());
    }

    /** 客戶端憑證（指紋）打 GET /v1/pending-changes，不帶 API Key。 */
    MvcResult listChanges(String fingerprint) throws Exception {
        return mvc.perform(viaGateway(get("/v1/pending-changes"), null, fingerprint, CLIENT_IP)).andReturn();
    }

    MvcResult approveChange(String fingerprint, String changeId, List<String> approvals) throws Exception {
        ObjectNode n = JSON.createObjectNode();
        if (approvals != null) {
            ArrayNode arr = n.putArray("approvals");
            approvals.forEach(arr::add);
        }
        return mvc.perform(viaGateway(post("/v1/pending-changes/" + changeId + "/approve").contentType(MediaType.APPLICATION_JSON).content(n.toString()),
            null, fingerprint, CLIENT_IP)).andReturn();
    }

    MockHttpServletRequestBuilder activate(String fingerprint, String code, String taxId) {
        return viaGateway(post("/v1/activate").contentType(MediaType.APPLICATION_JSON).content("{\"activationCode\":\"" + code + "\",\"taxId\":\"" + taxId + "\"}"),
            null, fingerprint, CLIENT_IP);
    }

    String certOf(Customer c) {
        return app().queryForObject("select cert_fingerprint from custody.institution where id = ?", String.class, c.id());
    }

    String changeStatus(String changeId) {
        return app().queryForObject("select status from custody.pending_change where id = ?", String.class, changeId);
    }

    /** 結案時寫下的結束原因代碼；還沒結案是 null。 */
    String closeReason(String changeId) {
        return app().queryForObject("select close_reason from custody.pending_change where id = ?", String.class, changeId);
    }

    /** 提早同意要簽的文字：標頭、客戶編號、變更編號，接著是變更內容（details）。 */
    static String approvalMessage(Customer c, String changeId, String... details) {
        return "Key Manager change approval\nCustomer: " + c.code() + "\nChange: " + changeId + (details.length == 0 ? "" : "\n" + String.join("\n", details));
    }

    static String[] certDetails(String fingerprint) {
        return new String[] {"Action: replace client certificate", "New certificate SHA-256: " + fingerprint};
    }

    String onlyPending(JsonNode detail, String kind) {
        JsonNode list = detail.get("pendingChanges");
        assertThat(list).hasSize(1);
        assertThat(list.get(0).get("kind").asString()).isEqualTo(kind);
        return list.get(0).get("id").asString();
    }

    @Test
    void aCertificateReplacementWaitsForTheCooldownAndThenTakesEffect() throws Exception {
        Customer c = customer();
        String oldFp = c.client().fingerprint(), newFp = hex(64).toUpperCase();
        JsonNode out = ok(replaceCert(c, newFp));
        String changeId = onlyPending(out, "cert-replace");
        JsonNode pending = out.get("pendingChanges").get(0);
        assertThat(Instant.parse(pending.get("effectiveAt").asString())).isEqualTo(clock.instant().plus(Duration.ofHours(24)));
        assertThat(pending.get("approvalMessage").asString()).as("同意文字帶新憑證的完整指紋").isEqualTo(approvalMessage(c, changeId, certDetails(newFp)));
        assertThat(out.get("clientCert").get("fingerprint").asString()).as("冷卻期內還是舊的").isEqualTo(oldFp);
        assertThat(certOf(c)).isEqualTo(oldFp);

        List<Map<String, Object>> notice = mails(c.id(), "change-pending");
        assertThat(notice).hasSize(1);
        assertThat(mailTo(notice.get(0).get("id"))).containsExactly(CONTACT);
        assertThat((String) notice.get(0).get("body")).contains(changeId, "POST /v1/pending-changes/" + changeId + "/approve").doesNotContain("{{");
        assertThat(mails(c.id(), "cert-changed")).isEmpty();
        assertThat(app().queryForObject("select detail from custody.admin_log where seq > ? and action = 'CLIENT_CERT_REPLACE'", String.class, logBase))
            .startsWith("待生效（冷卻期 24 小時，").contains(changeId);

        // 冷卻期內：舊憑證照常、新憑證連不上
        assertThat(status(mvc.perform(ping(c.client())).andReturn())).isEqualTo(200);
        Seeded withNew = new Seeded(c.id(), c.code(), c.client().keyId(), c.client().secret(), c.client().hint(), newFp, c.client().taxId());
        assertError(mvc.perform(ping(withNew)).andReturn(), 403, "CLIENT_CERT_MISMATCH");
        assertError(adminPost("/admin/institutions/" + c.id() + "/client-cert", "{\"password\":\"" + PASSWORD + "\",\"fingerprint\":\"" + hex(64).toUpperCase()
            + "\",\"expiresAt\":\"2027-12-31\"}"), 409, "CHANGE_PENDING");

        // 還差一秒：排程不套用
        advance(Duration.ofHours(24).minusSeconds(1));
        pendingChanges.applyDue();
        assertThat(changeStatus(changeId)).isEqualTo("pending");
        assertThat(certOf(c)).isEqualTo(oldFp);

        advance(Duration.ofSeconds(1));
        pendingChanges.applyDue();
        assertThat(certOf(c)).isEqualTo(newFp);
        assertThat(changeStatus(changeId)).isEqualTo("applied");
        assertThat(app().queryForObject("select closed_by from custody.pending_change where id = ?", String.class, changeId)).isEqualTo("system");
        assertThat(closeReason(changeId)).isEqualTo("cooldown-elapsed");
        assertThat(mails(c.id(), "cert-changed")).hasSize(1);
        assertThat(app().queryForObject("select count(*) from custody.admin_log where seq > ? and action = 'CLIENT_CERT_REPLACE' and admin = 'system' and result = 'ok'",
            Integer.class, logBase)).isEqualTo(1);
        assertError(mvc.perform(ping(c.client())).andReturn(), 403, "CLIENT_CERT_MISMATCH");
        assertThat(status(mvc.perform(ping(withNew)).andReturn())).isEqualTo(200);
        pendingChanges.applyDue();
        assertThat(mails(c.id(), "cert-changed")).as("套用過不再套用").hasSize(1);
        in = loginFully(PASSWORD);
        assertThat(detail(c.id()).get("pendingChanges")).isEmpty();
    }

    @Test
    void withoutASignLockTheCustomerApprovesEarlyWithTheCurrentCertificate() throws Exception {
        Customer c = customer(), other = customer();
        String oldFp = c.client().fingerprint(), newFp = hex(64).toUpperCase();
        String changeId = onlyPending(ok(replaceCert(c, newFp)), "cert-replace");

        JsonNode listed = ok(listChanges(oldFp));
        assertThat(listed.get("data")).hasSize(1);
        JsonNode item = listed.get("data").get(0);
        assertThat(item.get("id").asString()).isEqualTo(changeId);
        assertThat(item.get("approval").get("signLockRequired").asBoolean()).isFalse();
        assertThat(item.get("approval").get("message").asString()).isEqualTo(approvalMessage(c, changeId, certDetails(newFp)));
        assertThat(ok(listChanges(other.client().fingerprint())).get("data")).as("別家看不到").isEmpty();

        assertError(approveChange(newFp, changeId, null), 403, "CLIENT_CERT_MISMATCH");
        assertError(approveChange(null, changeId, null), 403, "CLIENT_CERT_REQUIRED");
        assertError(approveChange(other.client().fingerprint(), changeId, null), 404, "CHANGE_NOT_FOUND");
        assertThat(certOf(c)).isEqualTo(oldFp);

        MvcResult approved = approveChange(oldFp, changeId, null);
        JsonNode body = ok(approved);
        assertThat(body.get("status").asString()).isEqualTo("applied");
        assertThat(certOf(c)).as("同意後立即生效").isEqualTo(newFp);
        assertThat(app().queryForObject("select closed_by from custody.pending_change where id = ?", String.class, changeId)).isEqualTo("institution");
        Map<String, Object> log = logOf(approved);
        assertThat(log.get("endpoint")).isEqualTo("POST /v1/pending-changes/{id}/approve");
        assertThat(log.get("institution_id")).isEqualTo(c.id());
        assertThat(log.get("api_key_id")).isNull();
        assertThat(app().queryForObject("select detail from custody.admin_log where seq > ? and action = 'CLIENT_CERT_REPLACE' and admin = 'system'", String.class, logBase))
            .contains("客戶提早同意");

        assertError(approveChange(newFp, changeId, null), 409, "CHANGE_NOT_PENDING");
        advance(Duration.ofHours(25));
        pendingChanges.applyDue();
        assertThat(mails(c.id(), "cert-changed")).as("同意時寄過一次，不再套用").hasSize(1);
    }

    @Test
    void withASignLockEveryLockMustSignTheChangeIncludingTheOneBeingRemoved() throws Exception {
        Customer c = customer();
        addLock(c, A);
        addLock(c, B);
        ok(adminPut("/admin/institutions/" + c.id() + "/sign-lock", "{\"password\":\"" + PASSWORD + "\",\"required\":true}"));
        String fp = c.client().fingerprint();

        // 移除 B 走冷卻期；同意要 A 與 B（要移除的那一個也算）都簽
        String keyB = keyIdOf(c, B);
        JsonNode removing = ok(adminPost("/admin/institutions/" + c.id() + "/sign-lock/keys/" + keyB + "/remove", pw()));
        String changeId = onlyPending(removing, "sign-lock-key-remove");
        JsonNode pendingView = removing.get("pendingChanges").get(0);
        assertThat(pendingView.get("address").asString()).as("後台靠 address 與 targetId 標出哪一把在等移除").isEqualTo(c.address());
        assertThat(pendingView.get("targetId").asString()).isEqualTo(keyB);
        JsonNode approval = ok(listChanges(fp)).get("data").get(0).get("approval");
        assertThat(approval.get("signLockRequired").asBoolean()).isTrue();
        assertThat(strings(approval.get("lockAddresses"))).containsExactlyInAnyOrder(A.address(), B.address());

        String message = approvalMessage(c, changeId, "Action: remove sign lock address", "Signing address: " + c.address(), "Sign lock address: " + B.address());
        assertThat(ok(listChanges(fp)).get("data").get(0).get("approval").get("message").asString()).as("同意文字寫明要移除哪一把").isEqualTo(message);
        assertError(approveChange(fp, changeId, null), 403, "LOCK_APPROVAL_INSUFFICIENT");
        // 只簽客戶編號與變更編號、沒有變更內容的文字不算
        String withoutContent = approvalMessage(c, changeId);
        assertError(approveChange(fp, changeId, List.of(A.signText(withoutContent), B.signText(withoutContent))), 403, "LOCK_APPROVAL_INSUFFICIENT");
        assertError(approveChange(fp, changeId, List.of(A.signText(message))), 403, "LOCK_APPROVAL_INSUFFICIENT");
        String otherChange = approvalMessage(c, "chg_other");
        assertError(approveChange(fp, changeId, List.of(A.signText(message), B.signText(otherChange))), 403, "LOCK_APPROVAL_INSUFFICIENT");
        assertError(approveChange(fp, changeId, List.of("0x" + "00".repeat(65))), 400, "INVALID_LOCK_SIGNATURE");
        assertThat(changeStatus(changeId)).isEqualTo("pending");
        assertThat(detail(c.id()).get("signLock").get("keys")).hasSize(2);

        assertThat(ok(approveChange(fp, changeId, List.of(B.signText(message), A.signText(message)))).get("status").asString()).isEqualTo("applied");
        List<String> left = new ArrayList<>();
        for (JsonNode k : detail(c.id()).get("signLock").get("keys")) left.add(k.get("lockAddress").asString());
        assertThat(left).containsExactly(A.address());
        assertThat(mails(c.id(), "sign-lock-changed").stream().map(m -> (String) m.get("body")).toList()).anyMatch(b -> b.contains("移除簽核鎖位址 " + B.address()));

        // 關閉簽核鎖：同意要留下的 A 簽；簽核鎖私鑰遺失就只能等冷卻期
        String disable = onlyPending(ok(adminPut("/admin/institutions/" + c.id() + "/sign-lock", "{\"password\":\"" + PASSWORD + "\",\"required\":false}")), "sign-lock-disable");
        String disableMessage = approvalMessage(c, disable, "Action: turn off sign lock", "Signing address: " + c.address());
        assertThat(ok(listChanges(fp)).get("data").get(0).get("approval").get("message").asString()).isEqualTo(disableMessage);
        assertError(approveChange(fp, disable, List.of(B.signText(disableMessage))), 403, "LOCK_APPROVAL_INSUFFICIENT");
        assertThat(detail(c.id()).get("signLock").get("required").asBoolean()).isTrue();
        in = afterCooldown();
        assertThat(detail(c.id()).get("signLock").get("required").asBoolean()).isFalse();
        assertThat(changeStatus(disable)).isEqualTo("applied");
    }

    @Test
    void theNoteOfASignLockAddressReachesTheCustomerButNotTheCallLog() throws Exception {
        Customer c = customer();
        addLock(c, A, "王小明（財務主管）");
        String fp = c.client().fingerprint();
        String changeId = onlyPending(ok(adminPost("/admin/institutions/" + c.id() + "/sign-lock/keys/" + keyIdOf(c, A) + "/remove", pw())), "sign-lock-key-remove");

        MvcResult listed = listChanges(fp), approved = approveChange(fp, changeId, null);
        for (MvcResult r : List.of(listed, approved)) {
            assertThat(r.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8)).as("回給客戶的不變").contains("王小明（財務主管）");
            assertThat((String) logOf(r).get("response_body")).contains("移除簽核鎖位址 " + A.address() + "（已遮罩）", changeId);
            assertThat(logOf(r).toString()).doesNotContain("王小明").doesNotContain("財務主管");
            JsonNode shown = ok(mvc.perform(admin(get("/admin/call-logs/" + r.getResponse().getHeader("X-Request-Id")), in)).andReturn());
            assertThat(shown.get("responseBody").asString()).as("後台看到的也是遮過的").contains("（已遮罩）").doesNotContain("王小明");
        }
        assertThat(ok(approved).get("status").asString()).isEqualTo("applied");
    }

    @Test
    void theAdministratorCancelsAPendingChangeWithThePassword() throws Exception {
        Customer c = customer();
        String oldFp = c.client().fingerprint();
        String changeId = onlyPending(ok(replaceCert(c, hex(64).toUpperCase())), "cert-replace");
        String path = "/admin/institutions/" + c.id() + "/pending-changes/" + changeId + "/cancel";

        assertThat(status(adminPost(path, "{}"))).as("沒帶密碼").isEqualTo(400);
        MvcResult wrong = adminPost(path, "{\"password\":\"Wrong-Pass-1234\"}");
        assertThat(status(wrong)).isEqualTo(401);
        assertThat(logRows("PENDING_CHANGE_CANCEL", "failed")).isEqualTo(1);
        assertThat(status(adminPost("/admin/institutions/" + customer().id() + "/pending-changes/" + changeId + "/cancel", pw()))).as("別家的").isEqualTo(404);

        JsonNode out = ok(adminPost(path, pw()));
        assertThat(out.get("pendingChanges")).isEmpty();
        assertThat(changeStatus(changeId)).isEqualTo("cancelled");
        assertThat(logRows("PENDING_CHANGE_CANCEL", "ok")).isEqualTo(1);
        List<Map<String, Object>> notApplied = mails(c.id(), "change-not-applied");
        assertThat(notApplied).as("取消要通知客戶").hasSize(1);
        assertThat(mailTo(notApplied.get(0).get("id"))).containsExactly(CONTACT);
        assertThat((String) notApplied.get(0).get("body")).contains(changeId, "取消", "服務窗口取消了這筆變更").doesNotContain("{{");
        MvcResult again = adminPost(path, pw());
        assertThat(status(again)).isEqualTo(409);
        assertThat(errorCode(again)).isEqualTo("CHANGE_NOT_PENDING");

        assertError(approveChange(oldFp, changeId, null), 409, "CHANGE_NOT_PENDING");
        advance(Duration.ofHours(25));
        pendingChanges.applyDue();
        assertThat(changeStatus(changeId)).isEqualTo("cancelled");
        assertThat(certOf(c)).as("取消的不會生效").isEqualTo(oldFp);
        assertThat(mails(c.id(), "cert-changed")).isEmpty();
        assertThat(mails(c.id(), "change-not-applied")).hasSize(1);
    }

    @Test
    void reissuingRevokesTheOldKeysAtOnceButTheNewCodeWaitsForTheCooldownOrTheCustomer() throws Exception {
        Customer c = customer();
        String fp = c.client().fingerprint(), taxId = c.client().taxId();
        assertThat(status(mvc.perform(ping(c.client())).andReturn())).isEqualTo(200);

        JsonNode out = ok(adminPost("/admin/institutions/" + c.id() + "/activation-code", pw()));
        String code = out.get("activationCode").asString();
        Instant usableFrom = Instant.parse(out.get("activationUsableFrom").asString());
        assertThat(usableFrom).isEqualTo(clock.instant().plus(Duration.ofHours(24)));
        assertThat(Instant.parse(out.get("activationExpiresAt").asString())).as("效期從能用的時間起算").isEqualTo(usableFrom.plus(Duration.ofHours(72)));
        String changeId = onlyPending(out, "activation-reissue");
        assertThat(out.get("pendingChanges").get(0).get("approvalMessage").asString())
            .isEqualTo(approvalMessage(c, changeId, "Action: reissue activation code", "New activation code ends with: " + code.substring(code.length() - 4)));
        assertError(mvc.perform(ping(c.client())).andReturn(), 401, "KEY_REVOKED");   // 撤銷舊 Key 立即生效
        assertThat(mails(c.id(), "key-revoked")).hasSize(1);
        assertThat(mails(c.id(), "change-pending")).hasSize(1);

        assertError(mvc.perform(activate(fp, code, taxId)).andReturn(), 409, "ACTIVATION_CODE_NOT_YET_VALID");
        assertThat(app().queryForObject("select status from custody.activation_code where institution_id = ? and status = 'pending'", String.class, c.id())).isEqualTo("pending");

        // 客戶提早同意（沒有 API Key，只用憑證）：啟用碼從現在起可用
        advance(Duration.ofHours(1));
        assertThat(ok(approveChange(fp, changeId, null)).get("status").asString()).isEqualTo("applied");
        MvcResult activated = mvc.perform(activate(fp, code, taxId)).andReturn();
        assertThat(status(activated)).as(activated.getResponse().getContentAsString()).isEqualTo(200);
        in = loginFully(PASSWORD);
        List<String> statuses = new ArrayList<>();
        for (JsonNode a : detail(c.id()).get("activationCodes")) statuses.add(a.get("status").asString());
        assertThat(statuses).as("新增客戶時那組被重發取代，重發的那組已啟用").containsExactlyInAnyOrder("superseded", "activated");

        // 再重發一次、不同意：時間到了自己可以用；重發第二次時前一筆待生效的重發結案
        JsonNode second = ok(adminPost("/admin/institutions/" + c.id() + "/activation-code", pw()));
        String secondId = onlyPending(second, "activation-reissue");
        JsonNode third = ok(adminPost("/admin/institutions/" + c.id() + "/activation-code", pw()));
        assertThat(onlyPending(third, "activation-reissue")).isNotEqualTo(secondId);
        assertThat(changeStatus(secondId)).isEqualTo("cancelled");
        assertThat(app().queryForList("select detail from custody.admin_log where seq > ? and action = 'PENDING_CHANGE_CANCEL' and result = 'ok'", String.class, logBase))
            .as("被取代的那筆自動取消，也要留操作紀錄").singleElement().asString().contains(secondId, "被新的啟用碼取代");
        List<Map<String, Object>> superseded = mails(c.id(), "change-not-applied");
        assertThat(superseded).hasSize(1);
        assertThat((String) superseded.get(0).get("body")).contains(secondId, "被新的啟用碼取代");
        assertError(mvc.perform(activate(fp, second.get("activationCode").asString(), taxId)).andReturn(), 400, "INVALID_ACTIVATION_CODE");
        advance(Duration.ofHours(24).plusSeconds(1));
        pendingChanges.applyDue();
        assertThat(changeStatus(onlyPending(third, "activation-reissue"))).isEqualTo("applied");
        assertThat(status(mvc.perform(activate(fp, third.get("activationCode").asString(), taxId)).andReturn())).isEqualTo(200);
    }

    @Test
    void activatingRightAfterTheCooldownBeforeTheSchedulerRunsClosesTheReissueAsApplied() throws Exception {
        Customer c = customer();
        String fp = c.client().fingerprint(), taxId = c.client().taxId();
        JsonNode out = ok(adminPost("/admin/institutions/" + c.id() + "/activation-code", pw()));
        String code = out.get("activationCode").asString();
        String changeId = onlyPending(out, "activation-reissue");

        // 冷卻期剛過、排程還沒輪到（每 30 秒一輪）：客戶照通知信上的時間先啟用
        advance(Duration.ofHours(24).plusSeconds(1));
        MvcResult activated = mvc.perform(activate(fp, code, taxId)).andReturn();
        assertThat(status(activated)).as(activated.getResponse().getContentAsString()).isEqualTo(200);
        assertThat(changeStatus(changeId)).as("在啟用的同一個交易裡結案").isEqualTo("applied");
        assertThat(app().queryForObject("select closed_by from custody.pending_change where id = ?", String.class, changeId)).isEqualTo("system");
        assertThat(app().queryForObject("select count(*) from custody.admin_log where seq > ? and action = 'ACTIVATION_CODE_ISSUE' and admin = 'system' and result = 'ok'",
            Integer.class, logBase)).as("跟排程套用時一樣留一筆生效的操作紀錄").isEqualTo(1);

        // 排程之後才跑：沒有東西要套用，不會結案成失敗，也不寄「變更未生效通知」給剛啟用成功的客戶
        assertThat(pendingChanges.applyDue()).isZero();
        assertThat(changeStatus(changeId)).isEqualTo("applied");
        assertThat(mails(c.id(), "change-not-applied")).isEmpty();
        assertThat(app().queryForObject("select count(*) from custody.admin_log where seq > ? and admin = 'system' and result = 'failed'", Integer.class, logBase)).isZero();

        // 管理員在這之後才按取消：已經生效，不能取消，也不會記成「啟用碼作廢」
        in = loginFully(PASSWORD);
        assertError(adminPost("/admin/institutions/" + c.id() + "/pending-changes/" + changeId + "/cancel", pw()), 409, "CHANGE_NOT_PENDING");
    }

    @Test
    void resumingWithAReissueTakesTheSamePathAndACancelledReissueVoidsTheCode() throws Exception {
        Customer c = customer();
        String fp = c.client().fingerprint(), taxId = c.client().taxId();
        ok(adminPost("/admin/institutions/" + c.id() + "/suspend", pw()));
        JsonNode resumed = ok(adminPost("/admin/institutions/" + c.id() + "/resume", "{\"password\":\"" + PASSWORD + "\",\"reissue\":true}"));
        String code = resumed.get("activationCode").asString();
        String changeId = onlyPending(resumed, "activation-reissue");
        assertError(mvc.perform(ping(c.client())).andReturn(), 401, "KEY_REVOKED");
        assertError(mvc.perform(activate(fp, code, taxId)).andReturn(), 409, "ACTIVATION_CODE_NOT_YET_VALID");

        ok(adminPost("/admin/institutions/" + c.id() + "/pending-changes/" + changeId + "/cancel", pw()));
        assertThat(app().queryForObject("select count(*) from custody.activation_code where institution_id = ? and status = 'pending'", Integer.class, c.id()))
            .as("取消重發會作廢那組啟用碼").isZero();
        assertThat((String) mails(c.id(), "change-not-applied").get(0).get("body")).contains(changeId, "這組啟用碼已作廢");
        advance(Duration.ofHours(25));
        assertError(mvc.perform(activate(fp, code, taxId)).andReturn(), 400, "INVALID_ACTIVATION_CODE");
        assertError(mvc.perform(ping(c.client())).andReturn(), 401, "KEY_REVOKED");
    }

    @Test
    void aSignLockChangeForAnAddressThatWasReplacedFailsAtOnceInsteadOfApplying() throws Exception {
        Customer c = customer();
        addLock(c, A);
        addLock(c, B);
        ok(adminPut("/admin/institutions/" + c.id() + "/sign-lock", "{\"password\":\"" + PASSWORD + "\",\"required\":true}"));
        String removeB = onlyPending(ok(adminPost("/admin/institutions/" + c.id() + "/sign-lock/keys/" + keyIdOf(c, B) + "/remove", pw())), "sign-lock-key-remove");
        JsonNode disabled = ok(adminPut("/admin/institutions/" + c.id() + "/sign-lock", "{\"password\":\"" + PASSWORD + "\",\"required\":false}"));
        String changeId = disabled.get("pendingChanges").valueStream().filter(p -> p.get("kind").asString().equals("sign-lock-disable")).findFirst().orElseThrow()
            .get("id").asString();
        JsonNode moved = ok(adminPost("/admin/institutions/" + c.id() + "/address", "{\"password\":\"" + PASSWORD + "\",\"reason\":\"輪替\",\"assetsMigrated\":true}"));
        String next = moved.get("addressChange").get("next").get("address").asString();

        // 換地址的同一個交易就結案，不等冷卻期結束
        assertThat(moved.get("pendingChanges")).as("舊地址的簽核鎖變更不留在待生效清單").isEmpty();
        assertThat(changeStatus(changeId)).isEqualTo("failed");
        assertThat(changeStatus(removeB)).isEqualTo("failed");
        assertThat(mails(c.id(), "change-not-applied")).hasSize(2);

        in = afterCooldown();
        assertThat(changeStatus(changeId)).isEqualTo("failed");
        assertThat(app().queryForObject("select close_note from custody.pending_change where id = ?", String.class, changeId)).isEqualTo("簽名地址已變更");
        assertThat(closeReason(changeId)).isEqualTo("address-changed");
        assertThat(closeReason(removeB)).isEqualTo("address-changed");
        assertThat(app().queryForObject("select required from custody.address_sign_lock where address = ?", Boolean.class, next)).as("新地址照樣要求").isTrue();
        assertThat(app().queryForObject("select count(*) from custody.admin_log where seq > ? and action = 'SIGN_LOCK_DISABLE' and admin = 'system' and result = 'failed'",
            Integer.class, logBase)).isEqualTo(1);
        assertThat(changeStatus(removeB)).isEqualTo("failed");
        assertThat(app().queryForObject("select count(*) from custody.sign_lock_key where address = ? and removed_at is null", Integer.class, c.address()))
            .as("舊地址的簽核鎖位址沒被移除").isEqualTo(2);

        // 兩筆都沒生效：各寄一封「變更未生效通知」，寫明原因
        List<Map<String, Object>> notApplied = mails(c.id(), "change-not-applied");
        assertThat(notApplied).hasSize(2);
        assertThat(notApplied.stream().map(m -> (String) m.get("body")).toList())
            .allMatch(b -> b.contains("結案") && b.contains("簽名地址已變更"))
            .anyMatch(b -> b.contains(changeId)).anyMatch(b -> b.contains(removeB));
        assertThat(mailTo(notApplied.get(0).get("id"))).containsExactly(CONTACT);

        // 舊的那筆已經結案，新地址可以馬上申請關閉簽核鎖，不會被 409 CHANGE_PENDING 擋住
        JsonNode again = ok(adminPut("/admin/institutions/" + c.id() + "/sign-lock", "{\"password\":\"" + PASSWORD + "\",\"required\":false}"));
        assertThat(again.get("pendingChanges").get(0).get("address").asString()).isEqualTo(next);
    }

    @Test
    void theOldContactEmailAlsoGetsThePendingNoticeDuringTheCooldown() throws Exception {
        // 先改聯絡 Email、再發動變更：舊信箱在冷卻期內照樣收到待生效變更通知，原本的聯絡人來得及發現
        Customer c = customer();
        String taxId = c.client().taxId(), fresh = "attacker@elsewhere.example";
        MvcResult edited = mvc.perform(admin(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch("/admin/institutions/" + c.id())
            .contentType(MediaType.APPLICATION_JSON).content("{\"password\":\"" + PASSWORD + "\",\"name\":\"冷卻期測試公司\",\"taxId\":\"" + taxId
                + "\",\"contactName\":\"林怡安\",\"contactEmail\":\"" + fresh + "\"}"), in)).andReturn();
        ok(edited);
        String changeId = onlyPending(ok(replaceCert(c, hex(64).toUpperCase())), "cert-replace");
        assertThat(mailTo(mails(c.id(), "change-pending").get(0).get("id"))).containsExactlyInAnyOrder(CONTACT, fresh);
        ok(adminPost("/admin/institutions/" + c.id() + "/pending-changes/" + changeId + "/cancel", pw()));
        assertThat(mailTo(mails(c.id(), "change-not-applied").get(0).get("id"))).as("取消的通知也寄給舊信箱").containsExactlyInAnyOrder(CONTACT, fresh);
    }

    @Test
    void endedChangesListHowEachChangeEndedNewestFirst() throws Exception {
        Customer c = customer();
        String fp = c.client().fingerprint();
        String path = "/admin/institutions/" + c.id();
        assertThat(ok(mvc.perform(admin(get(path + "/ended-changes"), in)).andReturn()).get("data")).as("還沒有結束的").isEmpty();

        // 被取代：再重發一次啟用碼，上一次的重發自動取消
        String superseded = onlyPending(ok(adminPost(path + "/activation-code", pw())), "activation-reissue");
        advance(Duration.ofMinutes(1));
        String cancelled = onlyPending(ok(adminPost(path + "/activation-code", pw())), "activation-reissue");
        // 管理員取消
        advance(Duration.ofMinutes(1));
        ok(adminPost(path + "/pending-changes/" + cancelled + "/cancel", pw()));
        // 客戶提早同意
        advance(Duration.ofMinutes(1));
        String approved = onlyPending(ok(replaceCert(c, hex(64).toUpperCase())), "cert-replace");
        assertThat(ok(approveChange(fp, approved, null)).get("status").asString()).isEqualTo("applied");
        String newFp = certOf(c);
        // 簽名地址已更換：舊地址上的移除簽核鎖位址當下結案為失敗
        addLock(c, A);
        addLock(c, B);
        advance(Duration.ofMinutes(1));
        String addressChanged = onlyPending(ok(adminPost(path + "/sign-lock/keys/" + keyIdOf(c, B) + "/remove", pw())), "sign-lock-key-remove");
        ok(adminPost(path + "/address", "{\"password\":\"" + PASSWORD + "\",\"reason\":\"輪替\",\"assetsMigrated\":true}"));
        // 套用失敗：冷卻期內新憑證被登記到另一家客戶；同時有一筆重發啟用碼照冷卻期生效
        advance(Duration.ofMinutes(1));
        String taken = hex(64).toUpperCase();
        String applyFailed = onlyPending(ok(replaceCert(c, taken)), "cert-replace");
        String elapsed = ok(adminPost(path + "/activation-code", pw())).get("pendingChanges").valueStream()
            .filter(p -> p.get("kind").asString().equals("activation-reissue")).findFirst().orElseThrow().get("id").asString();
        customer(taken);
        in = afterCooldown();
        assertThat(certOf(c)).isEqualTo(newFp);

        JsonNode list = ok(mvc.perform(admin(get(path + "/ended-changes"), in)).andReturn()).get("data");
        Map<String, String> reasons = new java.util.LinkedHashMap<>();
        list.forEach(n -> reasons.put(n.get("id").asString(), n.get("status").asString() + "/" + n.get("reason").asString()));
        assertThat(reasons).containsOnly(
            Map.entry(superseded, "cancelled/superseded"), Map.entry(cancelled, "cancelled/admin-cancelled"),
            Map.entry(approved, "applied/institution-approved"), Map.entry(addressChanged, "failed/address-changed"),
            Map.entry(applyFailed, "failed/cert-fingerprint-in-use"), Map.entry(elapsed, "applied/cooldown-elapsed"));
        List<Instant> closed = new ArrayList<>();
        list.forEach(n -> closed.add(Instant.parse(n.get("closedAt").asString())));
        assertThat(closed).as("結束時間新的在前").isSortedAccordingTo(java.util.Comparator.reverseOrder());
        JsonNode failed = list.valueStream().filter(n -> n.get("id").asString().equals(applyFailed)).findFirst().orElseThrow();
        assertThat(failed.get("kind").asString()).isEqualTo("cert-replace");
        assertThat(failed.get("note").asString()).isEqualTo("新憑證的指紋已登記在另一家客戶");
        assertThat(failed.get("closedBy").asString()).isEqualTo("system");
        assertThat(failed.get("requestedBy").asString()).isNotBlank();
        assertThat(Instant.parse(failed.get("requestedAt").asString())).isBefore(Instant.parse(failed.get("closedAt").asString()));
        JsonNode admin = list.valueStream().filter(n -> n.get("id").asString().equals(cancelled)).findFirst().orElseThrow();
        assertThat(admin.get("closedBy").asString()).as("取消的管理員").isEqualTo(admin.get("requestedBy").asString());
        assertThat(ok(mvc.perform(admin(get(path + "/ended-changes"), in)).andReturn()).get("data")).hasSize(6);

        assertError(mvc.perform(admin(get("/admin/institutions/no-such-id/ended-changes"), in)).andReturn(), 404, "INSTITUTION_NOT_FOUND");
        assertThat(status(mvc.perform(admin(get(path + "/ended-changes"), null)).andReturn())).as("要登入").isEqualTo(401);
    }

    // 套用時不成立的條件各有自己的代碼（簽名地址已變更、新憑證已登記在別家另見上面兩個測試）。
    // 有些條件照後台的檢查碰不到（例如同一把簽核鎖位址不能重複申請移除），直接改資料庫造出來，只驗結案寫下的代碼與說明。

    @Test
    void aReissueWhoseCodeWasVoidedFailsWithItsOwnReason() throws Exception {
        Customer c = customer();
        JsonNode out = ok(adminPost("/admin/institutions/" + c.id() + "/activation-code", pw()));
        String changeId = onlyPending(out, "activation-reissue");
        app().update("update custody.activation_code set status = 'superseded' where institution_id = ? and status = 'pending'", c.id());
        in = afterCooldown();
        assertFailed(changeId, "activation-code-unusable", "啟用碼已作廢或已使用");
    }

    @Test
    void removingASignLockAddressThatIsAlreadyGoneFailsWithItsOwnReason() throws Exception {
        Customer c = customer();
        addLock(c, A);
        addLock(c, B);
        String keyB = keyIdOf(c, B);
        String changeId = onlyPending(ok(adminPost("/admin/institutions/" + c.id() + "/sign-lock/keys/" + keyB + "/remove", pw())), "sign-lock-key-remove");
        app().update("update custody.sign_lock_key set removed_at = ? where id = ?", at(clock.instant()), keyB);
        in = afterCooldown();
        assertFailed(changeId, "lock-key-already-removed", "簽核鎖位址已移除");
    }

    @Test
    void removingTheLastSignLockAddressAfterTheLockWasTurnedOnFailsWithItsOwnReason() throws Exception {
        // 簽核鎖還沒開時兩把都申請移除，之後才開啟：先到期的那把照常移除，後到期的那把會讓簽核鎖一個都不剩
        Customer c = customer();
        addLock(c, A);
        addLock(c, B);
        String path = "/admin/institutions/" + c.id();
        String removeA = onlyPending(ok(adminPost(path + "/sign-lock/keys/" + keyIdOf(c, A) + "/remove", pw())), "sign-lock-key-remove");
        advance(Duration.ofMinutes(1));
        ok(adminPost(path + "/sign-lock/keys/" + keyIdOf(c, B) + "/remove", pw()));
        String removeB = detail(c.id()).get("pendingChanges").valueStream().map(n -> n.get("id").asString()).filter(id -> !id.equals(removeA)).findFirst().orElseThrow();
        ok(adminPut(path + "/sign-lock", "{\"password\":\"" + PASSWORD + "\",\"required\":true}"));
        in = afterCooldown();
        assertThat(changeStatus(removeA)).isEqualTo("applied");
        assertThat(closeReason(removeA)).isEqualTo("cooldown-elapsed");
        assertFailed(removeB, "lock-key-last-required", "簽名地址要求簽核鎖，至少要留一個簽核鎖位址");
    }

    @Test
    void aSignLockChangeThatFindsTheAddressChangedWhenAppliedFailsWithTheSameReason() throws Exception {
        // 變更地址時就會當下結案（上面的測試）；套用時還有同一道檢查，萬一沒在變更地址時結案也一樣記成 address-changed
        Customer c = customer();
        addLock(c, A);
        ok(adminPut("/admin/institutions/" + c.id() + "/sign-lock", "{\"password\":\"" + PASSWORD + "\",\"required\":true}"));
        String changeId = onlyPending(ok(adminPut("/admin/institutions/" + c.id() + "/sign-lock", "{\"password\":\"" + PASSWORD + "\",\"required\":false}")),
            "sign-lock-disable");
        app().update("update custody.signing_address set retired_at = ? where institution_id = ? and retired_at is null", at(clock.instant()), c.id());
        in = afterCooldown();
        assertFailed(changeId, "address-changed", "簽名地址已變更");
    }

    @Test
    void aChangeTheAdministratorCancelsIsStoredAsAdminCancelled() throws Exception {
        Customer c = customer();
        String changeId = onlyPending(ok(replaceCert(c, hex(64).toUpperCase())), "cert-replace");
        ok(adminPost("/admin/institutions/" + c.id() + "/pending-changes/" + changeId + "/cancel", pw()));
        assertThat(changeStatus(changeId)).isEqualTo("cancelled");
        assertThat(closeReason(changeId)).isEqualTo("admin-cancelled");
    }

    @Test
    void theDatabaseRequiresAReasonExactlyWhenAChangeIsClosed() throws Exception {
        Customer c = customer();
        String closed = onlyPending(ok(replaceCert(c, hex(64).toUpperCase())), "cert-replace");
        ok(adminPost("/admin/institutions/" + c.id() + "/pending-changes/" + closed + "/cancel", pw()));
        String pending = onlyPending(ok(replaceCert(c, hex(64).toUpperCase())), "cert-replace");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> app().update("update custody.pending_change set close_reason = null where id = ?", closed))
            .as("結案的沒有原因").isInstanceOf(org.springframework.dao.DataAccessException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> app().update("update custody.pending_change set close_reason = 'admin-cancelled' where id = ?", pending))
            .as("還在等的不能有原因").isInstanceOf(org.springframework.dao.DataAccessException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> app().update("update custody.pending_change set close_reason = 'apply-failed' where id = ?", closed))
            .as("不認得的代碼").isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThat(closeReason(closed)).isEqualTo("admin-cancelled");
        assertThat(closeReason(pending)).isNull();
    }

    @Test
    void aFailureWhenTheCustomerApprovesKeepsTheConditionAsTheReason() throws Exception {
        // 客戶提早同意時條件不成立：結案為失敗，代碼是不成立的條件（不是 institution-approved），closed_by 是 institution
        Customer c = customer();
        String taken = hex(64).toUpperCase();
        String changeId = onlyPending(ok(replaceCert(c, taken)), "cert-replace");
        customer(taken);
        assertThat(ok(approveChange(c.client().fingerprint(), changeId, null)).get("status").asString()).isEqualTo("failed");
        assertFailed(changeId, "cert-fingerprint-in-use", "新憑證的指紋已登記在另一家客戶");
        assertThat(app().queryForObject("select closed_by from custody.pending_change where id = ?", String.class, changeId)).isEqualTo("institution");
    }

    void assertFailed(String changeId, String reason, String note) throws Exception {
        assertThat(changeStatus(changeId)).isEqualTo("failed");
        assertThat(closeReason(changeId)).isEqualTo(reason);
        assertThat(app().queryForObject("select close_note from custody.pending_change where id = ?", String.class, changeId)).isEqualTo(note);
    }

    String pw() {
        return "{\"password\":\"" + PASSWORD + "\"}";
    }

    List<String> strings(JsonNode array) {
        List<String> out = new ArrayList<>();
        array.forEach(n -> out.add(n.asString()));
        return out;
    }
}
