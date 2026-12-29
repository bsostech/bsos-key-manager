package tw.bsos.hsmsigning.api;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** 客戶 API 用到的資料庫存取，全部手寫 SQL（兩家資料庫共用，語法差異只在 {@link RateLimiter}）。 */
@Component
class ApiStore {
    record KeyRow(String id, String institutionId, String status, Instant graceUntil, String hint, Instant lastUsedAt) {}

    /** 不帶後台登記的到期日：客戶 API 不拿它決定放不放行，憑證效期看憑證本身。 */
    record InstitutionRow(String id, String code, String taxId, String status, String certFingerprint) {}

    record KeyDetail(String id, String hint, String status, Instant createdAt, String createdBy, Instant graceUntil, Instant revokedAt, Instant lastUsedAt) {}

    /** usableFrom：重發的啟用碼在冷卻期過了才能用（null＝產生當下就能用）；72 小時的效期從能用的時間起算。 */
    record ActivationRow(String id, String codeHash, String hint, String status, Instant createdAt, Instant usableFrom) {
        Instant validFrom() {
            return usableFrom == null ? createdAt : usableFrom;
        }
    }

    record CallLogEntry(String requestId, String institutionId, String apiKeyId, String method, String path, String endpoint,
                        int httpStatus, String errorCode, String errorMessage, int latencyMs, String ip, String reference, String summary,
                        String requestBody, String responseBody) {}

    private static final String INSTITUTION = "select id, code, tax_id, status, cert_fingerprint from custody.institution";
    private static final RowMapper<InstitutionRow> INSTITUTION_ROW = (rs, n) -> new InstitutionRow(rs.getString("id"), rs.getString("code"),
        rs.getString("tax_id"), rs.getString("status"), rs.getString("cert_fingerprint"));
    private static final String KEY_DETAIL = "select id, hint, status, created_at, created_by, grace_until, revoked_at, last_used_at from custody.api_key";
    private static final RowMapper<KeyDetail> KEY_DETAIL_ROW = (rs, n) -> new KeyDetail(rs.getString("id"), rs.getString("hint"), rs.getString("status"),
        instant(rs, "created_at"), rs.getString("created_by"), instant(rs, "grace_until"), instant(rs, "revoked_at"), instant(rs, "last_used_at"));

    private final JdbcClient jdbc;

    ApiStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    KeyRow findKeyByHash(String keyHash) {
        return jdbc.sql("select id, institution_id, status, grace_until, hint, last_used_at from custody.api_key where key_hash = :hash")
            .param("hash", keyHash)
            .query((rs, n) -> new KeyRow(rs.getString("id"), rs.getString("institution_id"), rs.getString("status"),
                instant(rs, "grace_until"), rs.getString("hint"), instant(rs, "last_used_at")))
            .optional().orElse(null);
    }

    InstitutionRow findInstitution(String id) {
        return jdbc.sql(INSTITUTION + " where id = :id").param("id", id).query(INSTITUTION_ROW).optional().orElse(null);
    }

    /** 啟用時用客戶端憑證指紋找客戶（指紋有唯一索引）。 */
    InstitutionRow findInstitutionByFingerprint(String fingerprint) {
        return jdbc.sql(INSTITUTION + " where cert_fingerprint = :fp").param("fp", fingerprint).query(INSTITUTION_ROW).optional().orElse(null);
    }

    List<String> allowlist(String institutionId) {
        return jdbc.sql("select cidr from custody.institution_ip_allowlist where institution_id = :id")
            .param("id", institutionId).query(String.class).list();
    }

    List<ActivationRow> activationCandidates(String institutionId, int limit) {
        return jdbc.sql("""
            select id, code_hash, hint, status, created_at, usable_from from custody.activation_code where institution_id = :id
            order by case when status = 'pending' then 0 else 1 end, created_at desc
            offset 0 rows fetch next :limit rows only""")
            .param("id", institutionId).param("limit", limit)
            .query((rs, n) -> new ActivationRow(rs.getString("id"), rs.getString("code_hash"), rs.getString("hint"), rs.getString("status"), instant(rs, "created_at"), instant(rs, "usable_from")))
            .list();
    }

    ActivationRow findActivationCode(String id) {
        return jdbc.sql("select id, code_hash, hint, status, created_at, usable_from from custody.activation_code where id = :id").param("id", id)
            .query((rs, n) -> new ActivationRow(rs.getString("id"), rs.getString("code_hash"), rs.getString("hint"), rs.getString("status"), instant(rs, "created_at"), instant(rs, "usable_from")))
            .optional().orElse(null);
    }

    void markActivated(String id, Instant at, String ip, String apiKeyId) {
        jdbc.sql("update custody.activation_code set status = 'activated', activated_at = :at, activated_ip = :ip, api_key_id = :key where id = :id")
            .param("at", utc(at)).param("ip", ip).param("key", apiKeyId).param("id", id).update();
    }

    void insertApiKey(String id, String institutionId, String keyHash, String hint, String createdBy) {
        jdbc.sql("insert into custody.api_key (id, institution_id, key_hash, hint, status, created_by) values (:id, :inst, :hash, :hint, 'active', :by)")
            .param("id", id).param("inst", institutionId).param("hash", keyHash).param("hint", hint).param("by", createdBy).update();
    }

    List<KeyDetail> keysOf(String institutionId) {
        return jdbc.sql(KEY_DETAIL + " where institution_id = :id order by created_at desc, id").param("id", institutionId).query(KEY_DETAIL_ROW).list();
    }

    KeyDetail findKey(String institutionId, String keyId) {
        return jdbc.sql(KEY_DETAIL + " where institution_id = :inst and id = :id").param("inst", institutionId).param("id", keyId).query(KEY_DETAIL_ROW).optional().orElse(null);
    }

    boolean hasOtherActiveKey(String institutionId, String exceptKeyId) {
        return jdbc.sql("select count(*) from custody.api_key where institution_id = :inst and status = 'active' and id <> :id")
            .param("inst", institutionId).param("id", exceptKeyId).query(Integer.class).single() > 0;
    }

    /** 除了 exceptKeyId 之外，還有沒有寬限期還沒過的 Key（過期的資料列仍是 grace，要比時間）。 */
    boolean hasOtherGraceKey(String institutionId, String exceptKeyId, Instant now) {
        // 寬限期還沒結束（規則見 ApiKeyGrace）
        return jdbc.sql("select count(*) from custody.api_key where institution_id = :inst and status = 'grace' and grace_until >= :now and id <> :id")
            .param("inst", institutionId).param("now", utc(now)).param("id", exceptKeyId).query(Integer.class).single() > 0;
    }

    /** 撤銷這家客戶其他的 Key；寬限期已結束的不動（規則見 ApiKeyGrace），撤銷時間維持寬限到期那一刻。 */
    void revokeOthers(String institutionId, String exceptKeyId, Instant at) {
        jdbc.sql("""
            update custody.api_key set status = 'revoked', grace_until = null, revoked_at = :at, revoked_by = 'system'
            where institution_id = :inst and id <> :id and status in ('active', 'grace')
              and not (status = 'grace' and grace_until < :at)""")
            .param("at", utc(at)).param("inst", institutionId).param("id", exceptKeyId).update();
    }

    void graceKey(String keyId, Instant until) {
        jdbc.sql("update custody.api_key set status = 'grace', grace_until = :until where id = :id").param("until", utc(until)).param("id", keyId).update();
    }

    void revokeKey(String keyId, Instant at, String by) {
        jdbc.sql("update custody.api_key set status = 'revoked', grace_until = null, revoked_at = :at, revoked_by = :by where id = :id")
            .param("at", utc(at)).param("by", by).param("id", keyId).update();
    }

    record AddressView(String id, String address, String publicKey, Instant createdAt, Instant retiredAt) {}

    List<AddressView> addressesOf(String institutionId) {
        return jdbc.sql("""
            select id, address, public_key, created_at, retired_at from custody.signing_address where institution_id = :inst
            order by case when retired_at is null then 0 else 1 end, created_at desc, id desc""")
            .param("inst", institutionId)
            .query((rs, n) -> new AddressView(rs.getString("id"), rs.getString("address"), rs.getString("public_key"),
                instant(rs, "created_at"), instant(rs, "retired_at")))
            .list();
    }

    boolean suspendByInstitution(String institutionId, Instant at, String reason) {
        return jdbc.sql("""
            update custody.institution set status = 'suspended', suspended_at = :at, suspended_by = 'institution',
              suspend_reason = :reason, updated_at = :at where id = :id and status = 'active'""")
            .param("at", utc(at)).param("reason", reason).param("id", institutionId).update() == 1;
    }

    /** 只在上次使用早於 before 時才更新，避免每次呼叫都寫。 */
    void touchLastUsed(String keyId, Instant at, Instant before) {
        jdbc.sql("update custody.api_key set last_used_at = :at where id = :id and (last_used_at is null or last_used_at < :before)")
            .param("at", utc(at)).param("id", keyId).param("before", utc(before)).update();
    }

    /** 呼叫紀錄唯一的寫入點：文字欄位一律先換掉 API Key 與啟用碼明文再截短（{@link CallLogMask#secrets}）。 */
    void insertCallLog(CallLogEntry e) {
        jdbc.sql("""
            insert into custody.call_log (request_id, institution_id, api_key_id, method, path, endpoint, http_status,
              error_code, error_message, latency_ms, ip, reference, summary, request_body, response_body)
            values (:requestId, :institutionId, :apiKeyId, :method, :path, :endpoint, :httpStatus,
              :errorCode, :errorMessage, :latencyMs, :ip, :reference, :summary, :requestBody, :responseBody)""")
            .param("requestId", e.requestId()).param("institutionId", e.institutionId()).param("apiKeyId", e.apiKeyId())
            .param("method", cut(e.method(), 8)).param("path", cut(CallLogMask.secrets(e.path()), 1000)).param("endpoint", cut(CallLogMask.secrets(e.endpoint()), 64))
            .param("httpStatus", e.httpStatus()).param("errorCode", e.errorCode()).param("errorMessage", cut(CallLogMask.secrets(e.errorMessage()), 500))
            .param("latencyMs", e.latencyMs()).param("ip", cut(e.ip(), 45)).param("reference", cut(CallLogMask.secrets(e.reference()), 64)).param("summary", cut(CallLogMask.secrets(e.summary()), 300))
            .param("requestBody", CallLogMask.secrets(e.requestBody())).param("responseBody", CallLogMask.secrets(e.responseBody()))
            .update();
    }

    static OffsetDateTime utc(Instant t) {
        return OffsetDateTime.ofInstant(t, ZoneOffset.UTC);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }

    private static String cut(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }
}
