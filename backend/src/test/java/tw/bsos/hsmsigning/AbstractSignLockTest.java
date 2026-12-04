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

import org.bouncycastle.jcajce.provider.digest.Keccak;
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
import tw.bsos.hsmsigning.hsm.Secp256k1;
import tw.bsos.hsmsigning.hsm.TestSigner;

/**
 * 簽核鎖：客戶 API 的簽名檢查與查詢、後台的設定與規則、變更地址時的複製、通知信。
 * 同一組檢查對每個資料庫各跑一遍。簽核鎖私鑰用 Hardhat 公開的測試帳號，只能用於測試。
 */
abstract class AbstractSignLockTest extends AdminTestBase {
    static final TestSigner A = new TestSigner("0x59c6995e998f97a5a0044966f0945389dc9e86dae88c7a8412f4603b6b78690d");   // 0x7099…79c8
    static final TestSigner B = new TestSigner("0x5de4111afa1a4b94908f83103eb1f1706367c2e68ca870fc3fb9a804cdab365a");   // 0x3c44…93bc
    static final TestSigner C = new TestSigner("0x7c852118294e51e653712a81e05800f419141751be58f605c371e15141b007a6");   // 0x90f7…b906
    static final TestSigner OUTSIDER = new TestSigner("0x47e179ec197488593b187f80a00eb0da91f1b9d0b13f8733639f19c30a34926a");
    static final String CONTACT = "it-ops@lock.client.example";
    static final String WRONG = "Wrong-Pass-1234";

    @Autowired FakeHsm hsm;
    Cookie in;

    @BeforeEach
    void loginAdmin() throws Exception {
        hsm.down = false;
        hsm.beforeSign = () -> {};
        hsm.signCalls.set(0);
        seedBound();
        in = loginFully(PASSWORD);
    }

    /** 後台建立的一家客戶（HSM 裡有它的簽名金鑰）與它的一把使用中 API Key。 */
    record Customer(String id, String code, String address, Seeded client) {}

    Customer customer() throws Exception {
        String fp = hex(64).toUpperCase(), taxId = newTaxId();
        String json = "{\"name\":\"簽核鎖測試公司\",\"taxId\":\"" + taxId + "\",\"contactName\":\"林怡安\",\"contactEmail\":\"" + CONTACT + "\","
            + "\"ipAllowlist\":[],\"clientCert\":{\"fingerprint\":\"" + fp + "\",\"expiresAt\":\"" + clock.instant().plus(Duration.ofDays(365)).toString().substring(0, 10) + "\"}}";
        MvcResult r = send(req(post("/admin/institutions"), json));
        assertThat(status(r)).as(r.getResponse().getContentAsString()).isEqualTo(200);
        JsonNode out = body(r);
        String id = out.get("id").asString(), code = out.get("code").asString();
        return new Customer(id, code, out.get("signingAddress").get("address").asString(), addKey(id, code, fp, taxId, "active"));
    }

    MockHttpServletRequestBuilder req(MockHttpServletRequestBuilder b, String json) {
        return admin(b.contentType(MediaType.APPLICATION_JSON).content(json), in);
    }

    MvcResult send(MockHttpServletRequestBuilder b) throws Exception {
        return mvc.perform(b).andReturn();
    }

    JsonNode detail(String id) throws Exception {
        MvcResult r = send(admin(get("/admin/institutions/" + id), in));
        assertThat(status(r)).isEqualTo(200);
        return body(r);
    }

    /** 操作成功，而且回應就是緊接著查的單筆詳情。 */
    JsonNode okDetail(Customer c, MvcResult r) throws Exception {
        assertThat(status(r)).as(r.getResponse().getContentAsString()).isEqualTo(200);
        JsonNode out = body(r);
        assertThat(out).isEqualTo(detail(c.id()));
        return out;
    }

    void assertAdminError(MvcResult r, int status, String code) throws Exception {
        assertThat(status(r)).as(r.getResponse().getContentAsString()).isEqualTo(status);
        assertThat(errorCode(r)).as(r.getResponse().getContentAsString()).isEqualTo(code);
    }

    String binding(Customer c, String address, String lock) {
        return String.join("\n", "Key Manager sign-lock binding", "Customer: " + c.code(), "Address: " + address, "Lock: " + lock, "Nonce: " + hex(16));
    }

    String binding(Customer c, TestSigner lock) {
        return binding(c, currentAddress(c), lock.address());
    }

    String currentAddress(Customer c) {
        return app().queryForObject("select address from custody.signing_address where institution_id = ? and retired_at is null", String.class, c.id());
    }

    String addJson(String password, String lockAddress, String note, String challenge, String signature) {
        ObjectNode n = JSON.createObjectNode();
        n.put("password", password);
        n.put("lockAddress", lockAddress);
        if (note != null) n.put("note", note);
        n.put("challenge", challenge);
        n.put("signature", signature);
        return n.toString();
    }

    MvcResult addLock(Customer c, TestSigner lock, String note) throws Exception {
        String challenge = binding(c, lock);
        return send(req(post("/admin/institutions/" + c.id() + "/sign-lock/keys"), addJson(PASSWORD, lock.address(), note, challenge, lock.signText(challenge))));
    }

    MvcResult addLock(Customer c, String json) throws Exception {
        return send(req(post("/admin/institutions/" + c.id() + "/sign-lock/keys"), json));
    }

    MvcResult putLock(Customer c, String json) throws Exception {
        return send(req(put("/admin/institutions/" + c.id() + "/sign-lock"), json));
    }

    MvcResult putLock(Customer c, boolean required, int threshold) throws Exception {
        return putLock(c, "{\"password\":\"" + PASSWORD + "\",\"required\":" + required + ",\"threshold\":" + threshold + "}");
    }

    MvcResult removeLock(Customer c, String keyId, String password) throws Exception {
        return send(req(post("/admin/institutions/" + c.id() + "/sign-lock/keys/" + keyId + "/remove"), "{\"password\":\"" + password + "\"}"));
    }

    String keyIdOf(Customer c, TestSigner lock) throws Exception {
        for (JsonNode k : detail(c.id()).get("signLock").get("keys")) if (k.get("lockAddress").asString().equals(lock.address())) return k.get("id").asString();
        throw new AssertionError("沒有登記 " + lock.address());
    }

    /** 登記這些簽核鎖並開啟要求。 */
    void requireLock(Customer c, int threshold, TestSigner... locks) throws Exception {
        for (TestSigner l : locks) assertThat(status(addLock(c, l, null))).isEqualTo(200);
        assertThat(status(putLock(c, true, threshold))).isEqualTo(200);
    }

    static String digest(String seed) {
        return Secp256k1.toHex(new Keccak.Digest256().digest(seed.getBytes()));
    }

    /** 簽核鎖對「簽名地址 20 bytes＋摘要 32 bytes」的 personal_sign。 */
    static String approve(TestSigner lock, String address, String hash) {
        byte[] a = Secp256k1.fromHex(address), d = Secp256k1.fromHex(hash), m = new byte[52];
        System.arraycopy(a, 0, m, 0, 20);
        System.arraycopy(d, 0, m, 20, 32);
        return lock.signBytes(m);
    }

    MockHttpServletRequestBuilder sign(Customer c, String address, String hash, String key, List<String> approvals) {
        ObjectNode n = JSON.createObjectNode();
        n.put("address", address);
        n.put("hash", hash);
        if (approvals != null) {
            ArrayNode arr = n.putArray("approvals");
            approvals.forEach(arr::add);
        }
        return signRaw(c, n.toString(), key);
    }

    MockHttpServletRequestBuilder sign(Customer c, String hash, String key, List<String> approvals) {
        return sign(c, c.address(), hash, key, approvals);
    }

    MockHttpServletRequestBuilder signRaw(Customer c, String json, String key) {
        MockHttpServletRequestBuilder b = viaGateway(post("/v1/sign").contentType(MediaType.APPLICATION_JSON).content(json), c.client().secret(), c.client().fingerprint(), CLIENT_IP);
        if (key != null) b.header("Idempotency-Key", key);
        return b;
    }

    JsonNode clientGet(Customer c, String path) throws Exception {
        MvcResult r = send(viaGateway(get(path), c.client().secret(), c.client().fingerprint(), CLIENT_IP));
        assertThat(r.getResponse().getStatus()).as(r.getResponse().getContentAsString()).isEqualTo(200);
        return body(r);
    }

    JsonNode okSign(MockHttpServletRequestBuilder b) throws Exception {
        MvcResult r = send(b);
        assertThat(r.getResponse().getStatus()).as(r.getResponse().getContentAsString()).isEqualTo(200);
        return body(r);
    }

    List<String> strings(JsonNode array) {
        List<String> out = new ArrayList<>();
        array.forEach(n -> out.add(n.asString()));
        return out;
    }

    /** 客戶詳情裡未移除的簽核鎖位址（照回應的順序）。 */
    List<String> lockAddressesOf(JsonNode detail) {
        List<String> out = new ArrayList<>();
        detail.get("signLock").get("keys").forEach(k -> out.add(k.get("lockAddress").asString()));
        return out;
    }

    int signRequests(Customer c) {
        return app().queryForObject("select count(*) from custody.sign_request where institution_id = ?", Integer.class, c.id());
    }

    List<String> storedApprovals(String signRequestId) {
        return app().queryForList("select lock_address from custody.sign_request_approval where sign_request_id = ? order by lock_address", String.class, signRequestId);
    }

    static List<String> sorted(String... a) {
        return java.util.Arrays.stream(a).sorted().toList();
    }

    @Test
    void withoutSignLockApprovalsAreFormatCheckedButNotVerifiedOrStored() throws Exception {
        Customer c = customer();
        JsonNode lock = detail(c.id()).get("signLock");
        assertThat(lock.toString()).isEqualTo("{\"required\":false,\"threshold\":1,\"keys\":[],\"updatedAt\":null}");

        String hash = digest("plain");
        String unrecoverable = "0x" + "00".repeat(64) + "1b";   // 格式正確、還原不出簽名者：不要求時不還原，所以不報錯
        JsonNode out = okSign(sign(c, hash, null, List.of(approve(A, c.address(), hash), unrecoverable)));
        assertThat(out.get("approvedBy")).isEmpty();
        assertThat(storedApprovals(out.get("id").asString())).as("不記錄").isEmpty();
        assertThat(hsm.signCalls.get()).isEqualTo(1);
        assertThat(okSign(sign(c, digest("none"), null, null)).get("approvedBy")).isEmpty();

        // 格式一律檢查
        StringBuilder eleven = new StringBuilder("[");
        for (int i = 0; i < 11; i++) eleven.append(i == 0 ? "" : ",").append('"').append(unrecoverable).append('"');
        for (String bad : List.of("\"" + unrecoverable + "\"", "[\"0x1234\"]", "[123]", "{}", eleven + "]")) {
            MvcResult r = send(signRaw(c, "{\"address\":\"" + c.address() + "\",\"hash\":\"" + hash + "\",\"approvals\":" + bad + "}", null));
            assertError(r, 400, "INVALID_LOCK_SIGNATURE");
        }
        assertThat(hsm.signCalls.get()).isEqualTo(2);

        JsonNode addresses = clientGet(c, "/v1/addresses").get("data");
        assertThat(addresses.get(0).get("signLock").toString()).isEqualTo("{\"required\":false}");
    }

    @Test
    void whenRequiredASignNeedsEnoughDistinctRegisteredApprovals() throws Exception {
        Customer c = customer(), other = customer();
        requireLock(c, 2, A, B);
        String hash = digest("transfer 1");

        MvcResult none = send(sign(c, hash, null, null));
        assertError(none, 403, "LOCK_APPROVAL_INSUFFICIENT");
        assertThat(body(none).get("error").get("message").asString()).contains("需要 2 個簽核鎖簽名", "有效 0 個");
        Map<String, Object> log = logOf(none);
        assertThat(log.get("error_code")).isEqualTo("LOCK_APPROVAL_INSUFFICIENT");
        assertThat(((Number) log.get("http_status")).intValue()).isEqualTo(403);
        assertThat(log.get("institution_id")).isEqualTo(c.id());

        assertThat(body(send(sign(c, hash, null, List.of(approve(A, c.address(), hash))))).get("error").get("message").asString()).contains("有效 1 個");
        // 同一個人簽兩次（含 v 寫成 0／1 的同一個簽章）、沒登記的人：都不算
        String a = approve(A, c.address(), hash);
        String aAgain = a.substring(0, 130) + "%02x".formatted(Integer.parseInt(a.substring(130), 16) - 27);
        MvcResult dup = send(sign(c, hash, null, List.of(a, aAgain, a, approve(OUTSIDER, c.address(), hash))));
        assertError(dup, 403, "LOCK_APPROVAL_INSUFFICIENT");
        assertThat(body(dup).get("error").get("message").asString()).contains("有效 1 個");
        // 常見錯誤：把 52 bytes 的十六進位字串當文字簽
        String text = c.address() + hash.substring(2);
        assertThat(body(send(sign(c, hash, null, List.of(A.signText(text), B.signText(text))))).get("error").get("message").asString()).contains("有效 0 個");
        // 批准綁簽名地址：對別的地址簽的同一個摘要不算
        assertThat(body(send(sign(c, hash, null, List.of(approve(A, other.address(), hash), approve(B, other.address(), hash))))).get("error").get("message").asString())
            .contains("有效 0 個");
        // 批准綁摘要：對別的摘要簽的不算
        String otherHash = digest("transfer 2");
        assertThat(body(send(sign(c, hash, null, List.of(approve(A, c.address(), otherHash), approve(B, c.address(), otherHash))))).get("error").get("message").asString())
            .contains("有效 0 個");
        assertThat(hsm.signCalls.get()).as("沒送 HSM").isZero();
        assertThat(signRequests(c)).as("被簽核鎖擋下的不留簽名紀錄").isZero();

        // 要求簽核鎖時才還原：格式正確但還原不出簽名者回 400
        MvcResult unrecoverable = send(sign(c, hash, null, List.of(a, a.substring(0, 130) + "1d")));
        assertError(unrecoverable, 400, "INVALID_LOCK_SIGNATURE");
        assertThat(body(unrecoverable).get("error").get("message").asString()).contains("approvals[1]");

        MvcResult ok = send(sign(c, hash, null, List.of(approve(B, c.address(), hash), a, approve(OUTSIDER, c.address(), hash))));
        assertThat(ok.getResponse().getStatus()).as(ok.getResponse().getContentAsString()).isEqualTo(200);
        JsonNode signed = body(ok);
        assertThat(strings(signed.get("approvedBy"))).as("小寫、依位址排序").containsExactlyElementsOf(sorted(A.address(), B.address()));
        assertThat(signed.get("status").asString()).isEqualTo("signed");
        String id = signed.get("id").asString();
        assertThat(storedApprovals(id)).containsExactlyElementsOf(sorted(A.address(), B.address()));
        assertThat(hsm.signCalls.get()).isEqualTo(1);
        Map<String, Object> okLog = logOf(ok);
        assertThat((String) okLog.get("summary")).contains("（簽核鎖 2 個）");
        assertThat((String) okLog.get("request_body")).as("呼叫紀錄留下送來的簽核鎖簽名").contains(a);

        assertThat(strings(clientGet(c, "/v1/sign-requests/" + id).get("approvedBy"))).containsExactlyElementsOf(sorted(A.address(), B.address()));
        JsonNode list = clientGet(c, "/v1/sign-requests").get("data");
        assertThat(list).hasSize(1);
        assertThat(strings(list.get(0).get("approvedBy"))).containsExactlyElementsOf(sorted(A.address(), B.address()));
        assertThat(clientGet(other, "/v1/sign-requests").get("data")).isEmpty();
    }

    @Test
    void theCallLogKeepsAtMostTenApprovals() throws Exception {
        Customer c = customer();
        String hash = digest("log");
        String sig = approve(A, c.address(), hash);
        List<String> many = new ArrayList<>();
        for (int i = 0; i < 11; i++) many.add(sig);
        MvcResult r = send(sign(c, hash, null, many));
        assertError(r, 400, "INVALID_LOCK_SIGNATURE");
        JsonNode logged = JSON.readTree((String) logOf(r).get("request_body")).get("body").get("approvals");
        assertThat(logged).hasSize(11);
        assertThat(logged.get(10).asString()).isEqualTo("…");
    }

    @Test
    void idempotencyTreatsApprovalsAsContentAndReplaysBeforeTheLockCheck() throws Exception {
        Customer c = customer();
        requireLock(c, 2, A, B, C);
        String hash = digest("idem");
        String a = approve(A, c.address(), hash), b = approve(B, c.address(), hash), cc = approve(C, c.address(), hash);

        JsonNode first = okSign(sign(c, hash, "k-lock", List.of(a, b)));
        JsonNode again = okSign(sign(c, hash, "k-lock", List.of(b.toUpperCase().replace("0X", "0x"), a)));
        assertThat(again.get("replayed").asBoolean()).as("順序、大小寫不同算相同內容").isTrue();
        assertThat(again.get("id").asString()).isEqualTo(first.get("id").asString());
        assertThat(strings(again.get("approvedBy"))).containsExactlyElementsOf(sorted(A.address(), B.address()));
        assertError(send(sign(c, hash, "k-lock", List.of(a, cc))), 409, "IDEMPOTENCY_CONFLICT");
        assertError(send(sign(c, hash, "k-lock", null)), 409, "IDEMPOTENCY_CONFLICT");
        assertThat(hsm.signCalls.get()).isEqualTo(1);

        // 冪等代號在簽核鎖門檻之前：門檻調高後，同鍵同內容仍回原結果
        assertThat(status(putLock(c, true, 3))).isEqualTo(200);
        assertThat(okSign(sign(c, hash, "k-lock", List.of(a, b))).get("replayed").asBoolean()).isTrue();

        // 被簽核鎖擋下不占住代號：補齊批准後同一個代號簽得成
        String hash2 = digest("idem 2");
        assertError(send(sign(c, hash2, "k-short", List.of(approve(A, c.address(), hash2)))), 403, "LOCK_APPROVAL_INSUFFICIENT");
        JsonNode filled = okSign(sign(c, hash2, "k-short", List.of(approve(A, c.address(), hash2), approve(B, c.address(), hash2), approve(C, c.address(), hash2))));
        assertThat(filled.has("replayed")).isFalse();
        assertThat(hsm.signCalls.get()).isEqualTo(2);

        // 沒有要求簽核鎖的地址：approvals 仍是請求內容的一部分
        Customer plain = customer();
        String hash3 = digest("plain idem");
        okSign(sign(plain, hash3, "k-plain", null));
        assertError(send(sign(plain, hash3, "k-plain", List.of(approve(A, plain.address(), hash3)))), 409, "IDEMPOTENCY_CONFLICT");
        assertThat(okSign(sign(plain, hash3, "k-plain", List.of())).get("replayed").asBoolean()).as("空陣列等於沒附").isTrue();
    }

    @Test
    void anHsmFailureAfterTheLockCheckRecordsWhoApprovedTheAttempt() throws Exception {
        Customer c = customer();
        requireLock(c, 1, A);
        String hash = digest("hsm down");
        hsm.down = true;
        assertError(send(sign(c, hash, null, List.of(approve(A, c.address(), hash)))), 503, "HSM_UNAVAILABLE");
        hsm.down = false;
        JsonNode rejected = clientGet(c, "/v1/sign-requests?status=rejected").get("data");
        assertThat(rejected).hasSize(1);
        assertThat(strings(rejected.get(0).get("approvedBy"))).containsExactly(A.address());
    }

    @Test
    void addressesShowTheLockInBindingOrder() throws Exception {
        Customer c = customer();
        assertThat(status(addLock(c, B, "覆核"))).isEqualTo(200);
        advance(Duration.ofSeconds(5));
        assertThat(status(addLock(c, A, "經辦"))).isEqualTo(200);
        assertThat(clientGet(c, "/v1/addresses").get("data").get(0).get("signLock").toString()).as("登記了但沒開啟").isEqualTo("{\"required\":false}");
        assertThat(status(putLock(c, true, 2))).isEqualTo(200);
        JsonNode lock = clientGet(c, "/v1/addresses").get("data").get(0).get("signLock");
        assertThat(lock.get("required").asBoolean()).isTrue();
        assertThat(lock.get("threshold").asInt()).isEqualTo(2);
        assertThat(strings(lock.get("lockAddresses"))).containsExactly(B.address(), A.address());
        assertThat(lockAddressesOf(detail(c.id()))).as("後台也依登記時間排序").containsExactly(B.address(), A.address());
    }

    @Test
    void addingALockKeyNeedsAValidProofAndThePasswordAndMakesAMail() throws Exception {
        Customer c = customer();
        String challenge = binding(c, A);
        String checksum = "0x70997970C51812dc3A010C7d01b50e0d17dc79C8";
        JsonNode out = okDetail(c, addLock(c, addJson(PASSWORD, checksum, " 經辦 ", challenge, A.signText(challenge))));
        JsonNode lock = out.get("signLock");
        assertThat(lock.get("required").asBoolean()).isFalse();
        assertThat(lock.get("threshold").asInt()).isEqualTo(1);
        assertThat(lock.get("keys")).hasSize(1);
        JsonNode key = lock.get("keys").get(0);
        assertThat(key.get("id").asString()).startsWith("slk_");
        assertThat(key.get("lockAddress").asString()).as("一律小寫").isEqualTo(A.address());
        assertThat(key.get("note").asString()).isEqualTo("經辦");
        assertThat(Instant.parse(key.get("boundAt").asString())).isEqualTo(clock.instant());
        assertThat(Instant.parse(lock.get("updatedAt").asString())).isEqualTo(clock.instant());
        assertThat(logRows("SIGN_LOCK_KEY_ADD", "ok")).isEqualTo(1);
        assertThat(app().queryForObject("select detail from custody.admin_log where seq > ? and action = 'SIGN_LOCK_KEY_ADD'", String.class, logBase))
            .contains(A.address(), "經辦", c.address().substring(0, 6));
        assertThat(app().queryForMap("select proof_message, proof_signature from custody.sign_lock_key where id = ?", key.get("id").asString()))
            .as("持有證明留著，事後可以重驗").containsEntry("proof_message", challenge).containsEntry("proof_signature", A.signText(challenge));
        JsonNode logs = body(send(admin(get("/admin/admin-logs?institutionId=" + c.id() + "&action=SIGN_LOCK_KEY_ADD"), in))).get("data");
        assertThat(logs.get(0).get("action").get("label").asString()).isEqualTo("新增簽核鎖位址");

        List<Map<String, Object>> made = mails(c.id(), "sign-lock-changed");
        assertThat(made).hasSize(1);
        assertThat(mailTo(made.get(0).get("id"))).containsExactly(CONTACT);
        assertThat((String) made.get(0).get("subject")).isEqualTo("【簽名服務】簽核鎖設定變更（簽核鎖測試公司）");
        assertThat((String) made.get(0).get("body")).contains("新增簽核鎖位址 " + A.address() + "（經辦）", c.address(), "若貴公司未曾提出此需求，請立即與服務窗口聯繫。")
            .doesNotContain("{{");

        // 沒通過的都在密碼閘門之前擋下：不計入鎖定、不留紀錄、沒有信
        String fresh = binding(c, B);
        String sig = B.signText(fresh);
        assertAdminError(addLock(c, addJson(PASSWORD, "0x1234", null, fresh, sig)), 400, "INVALID_LOCK_ADDRESS");
        assertAdminError(addLock(c, addJson(PASSWORD, B.address(), "備".repeat(41), fresh, sig)), 400, "INVALID_REQUEST");
        assertAdminError(addLock(c, addJson(PASSWORD, B.address(), null, fresh, OUTSIDER.signText(fresh))), 400, "LOCK_PROOF_INVALID");
        assertAdminError(addLock(c, addJson(PASSWORD, C.address(), null, fresh, sig)), 400, "LOCK_PROOF_INVALID");   // Lock 那一行不是這次要新增的
        assertAdminError(addLock(c, addJson(PASSWORD, B.address(), null, fresh + "\n", B.signText(fresh + "\n"))), 400, "LOCK_PROOF_INVALID");
        String withDeadline = fresh + "\nDeadline: 2026-11-20T03:10:00Z";   // 多帶一行期限的綁定文字不收
        assertAdminError(addLock(c, addJson(PASSWORD, B.address(), null, withDeadline, B.signText(withDeadline))), 400, "LOCK_PROOF_INVALID");
        Customer other = customer();
        String elsewhere = binding(other, B);
        assertAdminError(addLock(c, addJson(PASSWORD, B.address(), null, elsewhere, B.signText(elsewhere))), 400, "LOCK_PROOF_INVALID");
        assertThat(logRows("SIGN_LOCK_KEY_ADD", "failed")).isZero();
        assertThat(mails(c.id(), "sign-lock-changed")).hasSize(1);

        MvcResult wrong = addLock(c, addJson(WRONG, B.address(), null, fresh, sig));
        assertAdminError(wrong, 401, "PASSWORD_INVALID");
        assertThat(logRows("SIGN_LOCK_KEY_ADD", "failed")).isEqualTo(1);
        assertThat(detail(c.id()).get("signLock").get("keys")).hasSize(1);

        // 同一個位址不重複；用過的綁定文字作廢（移除後也不能拿舊的那段再登記）
        assertAdminError(addLock(c, A, null), 409, "LOCK_KEY_ALREADY_REGISTERED");
        okDetail(c, removeLock(c, key.get("id").asString(), PASSWORD));
        MvcResult reused = addLock(c, addJson(PASSWORD, A.address(), null, challenge, A.signText(challenge)));
        assertAdminError(reused, 400, "LOCK_PROOF_INVALID");
        assertThat(body(reused).get("error").get("message").asString()).contains("使用過");
        assertThat(status(addLock(c, A, "經辦"))).isEqualTo(200);
        assertThat(count("select count(*) from custody.sign_lock_key where address = ? and lock_address = ?", c.address(), A.address()))
            .as("移除只標記時間，不刪列").isEqualTo(2);
    }

    @Test
    void anAddressTakesAtMostTwentyLockKeys() throws Exception {
        Customer c = customer();
        for (int i = 0; i < 20; i++) assertThat(status(addLock(c, TestSigner.random(), null))).isEqualTo(200);
        assertAdminError(addLock(c, TestSigner.random(), null), 409, "LOCK_THRESHOLD_INVALID");
        assertThat(detail(c.id()).get("signLock").get("keys")).hasSize(20);
        // 門檻最多 10：一筆請求最多附 10 個簽核鎖簽名，再高就永遠簽不過
        assertAdminError(putLock(c, true, 11), 409, "LOCK_THRESHOLD_INVALID");
        assertAdminError(putLock(c, false, 11), 409, "LOCK_THRESHOLD_INVALID");
        assertThat(status(putLock(c, true, 10))).isEqualTo(200);
    }

    @Test
    void requiredThresholdAndRemovalFollowTheRules() throws Exception {
        Customer c = customer();
        assertAdminError(putLock(c, false, 1), 409, "INVALID_STATE");
        assertAdminError(putLock(c, true, 1), 409, "LOCK_THRESHOLD_INVALID");   // 沒有位址不能開啟
        assertAdminError(putLock(c, false, 2), 409, "LOCK_THRESHOLD_INVALID");
        for (String bad : List.of("\"required\":\"yes\",\"threshold\":1", "\"threshold\":1", "\"required\":true", "\"required\":true,\"threshold\":0",
            "\"required\":true,\"threshold\":-1", "\"required\":true,\"threshold\":1.5", "\"required\":true,\"threshold\":\"2\"", "\"required\":null,\"threshold\":1")) {
            assertAdminError(putLock(c, "{\"password\":\"" + PASSWORD + "\"," + bad + "}"), 400, "INVALID_REQUEST");
        }

        assertThat(status(addLock(c, A, "經辦"))).isEqualTo(200);
        assertThat(status(addLock(c, B, "覆核"))).isEqualTo(200);
        int mailsBefore = mails(c.id(), "sign-lock-changed").size();

        assertAdminError(putLock(c, "{\"password\":\"" + WRONG + "\",\"required\":true,\"threshold\":2}"), 401, "PASSWORD_INVALID");
        assertThat(logRows("SIGN_LOCK_ENABLE", "failed")).as("密碼驗錯記成這次主要的動作").isEqualTo(1);

        JsonNode on = okDetail(c, putLock(c, true, 2)).get("signLock");
        assertThat(on.get("required").asBoolean()).isTrue();
        assertThat(on.get("threshold").asInt()).isEqualTo(2);
        assertThat(logRows("SIGN_LOCK_ENABLE", "ok")).as("既開啟又改門檻記兩筆").isEqualTo(1);
        assertThat(logRows("SIGN_LOCK_THRESHOLD", "ok")).isEqualTo(1);
        assertThat(app().queryForObject("select detail from custody.admin_log where seq > ? and action = 'SIGN_LOCK_THRESHOLD'", String.class, logBase)).startsWith("1 → 2");
        List<Map<String, Object>> made = mails(c.id(), "sign-lock-changed");
        assertThat(made).as("通知信一個操作一封").hasSize(mailsBefore + 1);
        assertThat(made.stream().map(m -> (String) m.get("body")).toList()).anyMatch(b -> b.contains("開啟簽核鎖，門檻 2"));

        assertAdminError(putLock(c, true, 3), 409, "LOCK_THRESHOLD_INVALID");
        assertAdminError(putLock(c, true, 2), 409, "INVALID_STATE");
        assertAdminError(removeLock(c, keyIdOf(c, A), PASSWORD), 409, "LOCK_THRESHOLD_INVALID");   // 移除後少於門檻
        assertAdminError(removeLock(c, "slk_nope", PASSWORD), 404, "LOCK_KEY_NOT_FOUND");
        assertAdminError(removeLock(c, keyIdOf(c, A), WRONG), 401, "PASSWORD_INVALID");
        assertThat(logRows("SIGN_LOCK_KEY_REMOVE", "failed")).isEqualTo(1);

        okDetail(c, putLock(c, true, 1));
        assertThat(logRows("SIGN_LOCK_THRESHOLD", "ok")).isEqualTo(2);
        assertThat(lockAddressesOf(okDetail(c, removeLock(c, keyIdOf(c, A), PASSWORD)))).containsExactly(B.address());
        assertThat(logRows("SIGN_LOCK_KEY_REMOVE", "ok")).isEqualTo(1);

        JsonNode off = okDetail(c, putLock(c, false, 1)).get("signLock");
        assertThat(off.get("required").asBoolean()).isFalse();
        assertThat(logRows("SIGN_LOCK_DISABLE", "ok")).isEqualTo(1);
        okDetail(c, removeLock(c, keyIdOf(c, B), PASSWORD));   // 不要求時可以移除到 0 個
        assertThat(detail(c.id()).get("signLock").get("keys")).isEmpty();

        List<String> bodies = mails(c.id(), "sign-lock-changed").stream().map(m -> (String) m.get("body")).toList();
        assertThat(bodies).hasSize(mailsBefore + 5);
        assertThat(bodies).anyMatch(b -> b.contains("調整簽核鎖門檻：2 → 1"));
        assertThat(bodies).anyMatch(b -> b.contains("移除簽核鎖位址 " + A.address() + "（經辦）"));
        assertThat(bodies).anyMatch(b -> b.contains("關閉簽核鎖"));
        bodies.forEach(b -> assertThat(b).doesNotContain("{{"));

        // 關閉後照現行流程簽名
        String hash = digest("after off");
        assertThat(okSign(sign(c, hash, null, null)).get("approvedBy")).isEmpty();
    }

    @Test
    void changingTheAddressCopiesTheLockToTheNewAddressAndKeepsTheOldOne() throws Exception {
        Customer c = customer();
        assertThat(status(addLock(c, A, "經辦"))).isEqualTo(200);
        advance(Duration.ofSeconds(5));
        assertThat(status(addLock(c, B, "覆核"))).isEqualTo(200);
        assertThat(status(putLock(c, true, 2))).isEqualTo(200);
        JsonNode before = detail(c.id()).get("signLock");

        MvcResult changed = send(req(post("/admin/institutions/" + c.id() + "/address"), "{\"password\":\"" + PASSWORD + "\",\"reason\":\"輪替\",\"assetsMigrated\":true}"));
        assertThat(status(changed)).as(changed.getResponse().getContentAsString()).isEqualTo(200);
        String next = body(changed).get("addressChange").get("next").get("address").asString();
        JsonNode after = body(changed).get("signLock");
        assertThat(after.get("required").asBoolean()).isTrue();
        assertThat(after.get("threshold").asInt()).isEqualTo(2);
        assertThat(after.get("keys")).hasSize(2);
        for (int i = 0; i < 2; i++) {
            JsonNode was = before.get("keys").get(i), now = after.get("keys").get(i);
            assertThat(now.get("lockAddress")).isEqualTo(was.get("lockAddress"));
            assertThat(now.get("note")).isEqualTo(was.get("note"));
            assertThat(now.get("boundAt")).as("登記時間照舊").isEqualTo(was.get("boundAt"));
            assertThat(now.get("id")).isNotEqualTo(was.get("id"));
        }
        assertThat(app().queryForObject("select detail from custody.admin_log where seq > ? and action = 'ADDRESS_CHANGE'", String.class, logBase))
            .contains("簽核鎖設定（要求，門檻 2、2 個位址）複製到新地址");

        JsonNode addresses = clientGet(c, "/v1/addresses").get("data");
        assertThat(addresses).hasSize(2);
        for (JsonNode a : addresses) {
            assertThat(a.get("signLock").get("required").asBoolean()).as(a.get("status").asString() + " 的設定保留").isTrue();
            assertThat(strings(a.get("signLock").get("lockAddresses"))).containsExactly(A.address(), B.address());
        }

        // 新地址的批准要對新地址簽；舊地址停止簽名
        String hash = digest("after change");
        Customer moved = new Customer(c.id(), c.code(), next, c.client());
        assertError(send(sign(moved, hash, null, List.of(approve(A, c.address(), hash), approve(B, c.address(), hash)))), 403, "LOCK_APPROVAL_INSUFFICIENT");
        assertThat(strings(okSign(sign(moved, hash, null, List.of(approve(A, next, hash), approve(B, next, hash)))).get("approvedBy")))
            .containsExactlyElementsOf(sorted(A.address(), B.address()));
        assertError(send(sign(c, hash, null, List.of(approve(A, c.address(), hash), approve(B, c.address(), hash)))), 410, "ADDRESS_RETIRED");

        // 之後的操作只動新地址：舊地址的設定不變
        assertThat(status(putLock(moved, true, 1))).isEqualTo(200);
        assertThat(app().queryForObject("select threshold from custody.address_sign_lock where address = ?", Integer.class, c.address())).isEqualTo(2);
    }

    int count(String sql, Object... args) {
        return app().queryForObject(sql, Integer.class, args);
    }
}
