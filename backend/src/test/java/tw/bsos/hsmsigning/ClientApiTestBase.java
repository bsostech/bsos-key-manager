package tw.bsos.hsmsigning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import tw.bsos.hsmsigning.api.KeyHash;
import tw.bsos.hsmsigning.security.ActivationCodes;
import tw.bsos.hsmsigning.security.Argon2idHasher;
import tw.bsos.hsmsigning.support.MutableClock;
import tw.bsos.hsmsigning.support.TestDb;

abstract class ClientApiTestBase {
    static final String GATEWAY_SECRET = "test-gateway-secret";
    static final String CLIENT_IP = "203.0.113.7";

    @Autowired MockMvc mvc;
    @Autowired MutableClock clock;
    @Autowired Argon2idHasher hasher;

    @BeforeEach
    void resetClock() {
        clock.set(Instant.parse("2026-10-30T10:00:30Z"));
    }

    abstract TestDb db();

    static void gatewayProperties(DynamicPropertyRegistry r) {
        tw.bsos.hsmsigning.support.TestProperties.adminKey(r);
        tw.bsos.hsmsigning.support.TestProperties.exportLimit(r);
        r.add("custody.gateway.trusted-sources", () -> "127.0.0.1/32");
        r.add("custody.gateway.shared-secret", () -> GATEWAY_SECRET);
        // 測試用的慢雜湊調輕，避免每個案例都要等；鎖逾時調短，CONCURRENT_OPERATION 的案例才不用等 5 秒
        r.add("custody.argon2.memory-kb", () -> "1024");
        r.add("custody.argon2.iterations", () -> "1");
        r.add("custody.sql.lock-timeout-ms", () -> "500");
        r.add("custody.signing.idempotency-wait-ms", () -> "500");
    }

    JdbcTemplate app() {
        return new JdbcTemplate(db().dataSource(TestDb.APP));
    }

    record Seeded(String institutionId, String code, String keyId, String secret, String hint, String fingerprint, String taxId) {}

    static String hex(int length) {
        StringBuilder sb = new StringBuilder();
        while (sb.length() < length) sb.append(UUID.randomUUID().toString().replace("-", ""));
        return sb.substring(0, length);
    }

    @FunctionalInterface
    interface Action {
        void run() throws Exception;
    }

    void withoutCallLog(Action action) throws Exception {
        JdbcTemplate owner = new JdbcTemplate(db().dataSource(TestDb.OWNER));
        owner.execute(db().isSqlServer() ? "exec sp_rename 'custody.call_log', 'call_log_x'" : "alter table custody.call_log rename to call_log_x");
        try {
            action.run();
        } finally {
            owner.execute(db().isSqlServer() ? "exec sp_rename 'custody.call_log_x', 'call_log'" : "alter table custody.call_log_x rename to call_log");
        }
    }

    private static final AtomicInteger TAX_ID_SEQ = new AtomicInteger();

    /**
     * 一個還沒用過、通過檢核的統一編號。統一編號不可重複，而測試共用一個資料庫、不清客戶，所以每家客戶各用一個。
     * 前 7 碼照流水號遞增（第 7 碼固定 0，避開檢核對 7 的放寬），第 8 碼補到加權和能被 5 整除。
     */
    static String newTaxId() {
        String head = String.valueOf(1_000_000 + TAX_ID_SEQ.incrementAndGet() * 10);
        int[] weights = {1, 2, 1, 2, 1, 2, 4};
        int sum = 0;
        for (int i = 0; i < 7; i++) {
            int p = (head.charAt(i) - '0') * weights[i];
            sum += p / 10 + p % 10;
        }
        return head + (5 - sum % 5) % 5;
    }

    Seeded seedWithoutKey() {
        return seedWithoutKey(hex(64).toUpperCase());
    }

    Seeded seedWithoutKey(String fingerprint) {
        String id = "inst-" + hex(12);
        String code = "T" + hex(8);
        String taxId = newTaxId();
        app().update("""
            insert into custody.institution (id, code, name, tax_id, contact_name, contact_email, status,
              cert_fingerprint, cert_expires_at, cert_registered_at)
            values (?, ?, '測試客戶', ?, '王小明', 'tech@client.example', 'active', ?, ?, ?)""",
            id, code, taxId, fingerprint, at(clock.instant().plusSeconds(90 * 86_400L)), at(clock.instant()));
        return new Seeded(id, code, null, null, null, fingerprint, taxId);
    }

    Seeded seed() {
        Seeded s = seedWithoutKey();
        return addKey(s, "active");
    }


    /** 放一組啟用碼；status 為 pending、activated、superseded，createdAt 決定有沒有過期。 */
    void addActivationCode(String institutionId, String plain, String status, Instant createdAt) {
        String apiKeyId = null;
        if (status.equals("activated")) apiKeyId = addKey(institutionId, "x", "x", "x", "revoked").keyId();
        app().update("""
            insert into custody.activation_code (id, institution_id, code_hash, hint, status, created_by, created_at, activated_at, api_key_id)
            values (?, ?, ?, ?, ?, 'admin', ?, ?, ?)""",
            "act_" + hex(12), institutionId, hasher.hash(ActivationCodes.normalize(plain)), ActivationCodes.hint(plain), status, at(createdAt),
            status.equals("activated") ? at(createdAt.plusSeconds(60)) : null, apiKeyId);
    }

    Seeded addKey(Seeded s, String status) {
        return addKey(s.institutionId(), s.code(), s.fingerprint(), s.taxId(), status);
    }

    Seeded addKey(String institutionId, String code, String fingerprint, String taxId, String status) {
        String keyId = "key_" + hex(12);
        String secret = "ak_live_" + hex(32);
        String hint = "ak_live_" + secret.substring(8, 12) + "…" + secret.substring(secret.length() - 4);
        app().update("insert into custody.api_key (id, institution_id, key_hash, hint, status, created_by) values (?, ?, ?, ?, 'active', 'activation')",
            keyId, institutionId, KeyHash.of(secret), hint);
        if (!status.equals("active")) setKeyStatus(keyId, status);
        return new Seeded(institutionId, code, keyId, secret, hint, fingerprint, taxId);
    }

    void setKeyStatus(String keyId, String status) {
        if (status.equals("revoked")) {
            app().update("update custody.api_key set status = 'revoked', revoked_at = ?, revoked_by = 'admin' where id = ?", at(clock.instant()), keyId);
        } else if (status.equals("grace")) {
            app().update("update custody.api_key set status = 'grace', grace_until = ? where id = ?", at(clock.instant().plusSeconds(3600)), keyId);
        } else if (status.equals("grace-expired")) {
            app().update("update custody.api_key set status = 'grace', grace_until = ? where id = ?", at(clock.instant().minusSeconds(60)), keyId);
        }
    }

    static OffsetDateTime at(Instant t) {
        return OffsetDateTime.ofInstant(t, ZoneOffset.UTC);
    }

    MockHttpServletRequestBuilder ping(Seeded s) {
        return viaGateway(get("/v1/ping"), s.secret(), s.fingerprint(), CLIENT_IP);
    }

    MockHttpServletRequestBuilder viaGateway(MockHttpServletRequestBuilder b, String apiKey, String fingerprint, String clientIp) {
        b.header("X-Gateway-Secret", GATEWAY_SECRET).header("X-Forwarded-For", clientIp);
        if (apiKey != null) b.header("X-API-Key", apiKey);
        if (fingerprint != null) b.header("client_cert_sha256_fingerprint", fingerprint);
        return b;
    }

    List<Map<String, Object>> mails(String institutionId, String type) {
        return app().queryForList("select id, subject, body from custody.mail_message where institution_id = ? and notification_id = ?", institutionId, type);
    }

    List<String> mailTo(Object messageId) {
        return app().queryForList("select email from custody.mail_message_recipient where message_id = ? order by email", String.class, messageId);
    }

    Map<String, Object> logOf(MvcResult result) {
        String requestId = result.getResponse().getHeader("X-Request-Id");
        assertThat(requestId).as("每個回應都有 X-Request-Id").startsWith("req_");
        return app().queryForMap("select * from custody.call_log where request_id = ?", requestId);
    }

    void assertError(MvcResult r, int status, String code) throws Exception {
        assertThat(r.getResponse().getStatus()).as(r.getResponse().getContentAsString()).isEqualTo(status);
        assertThat(r.getResponse().getContentAsString()).contains("\"code\":\"" + code + "\"");
        assertThat(r.getResponse().getContentAsString()).contains(r.getResponse().getHeader("X-Request-Id"));
    }

}
