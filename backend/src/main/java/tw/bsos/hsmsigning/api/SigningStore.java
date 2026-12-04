package tw.bsos.hsmsigning.api;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import tw.bsos.hsmsigning.db.DbVendor;

/** 簽名用到的資料庫存取，全部手寫 SQL。兩家資料庫語法不同的只有「搶冪等代號」。 */
@Component
class SigningStore {
    record AddressRow(String address, String hsmKeyLabel, String publicKey, boolean retired) {}

    /** approvalsHash：第一次請求的 approvals 指紋（沒有附為 null），同一個代號的內容比對用。 */
    record IdempotencyRow(String signRequestId, Instant createdAt, String approvalsHash) {}

    record SignRow(String id, String address, String digest, String reference, String idempotencyKey, String status,
                   String signatureHex, String errorCode, String errorMessage, int latencyMs, Instant createdAt) {}

    record Filters(Instant from, Instant to, String address, String status, String reference) {}

    record Page(List<SignRow> rows, int total) {}

    private static final String SIGN_COLUMNS = "id, address, digest, reference, idempotency_key, status, signature_hex, error_code, error_message, latency_ms, created_at";
    private static final RowMapper<SignRow> SIGN_ROW = (rs, n) -> new SignRow(rs.getString("id"), rs.getString("address"), rs.getString("digest"),
        rs.getString("reference"), rs.getString("idempotency_key"), rs.getString("status"), rs.getString("signature_hex"),
        rs.getString("error_code"), rs.getString("error_message"), rs.getInt("latency_ms"), instant(rs, "created_at"));

    private final JdbcClient jdbc;
    private final DbVendor vendor;

    SigningStore(JdbcClient jdbc, DbVendor vendor) {
        this.jdbc = jdbc;
        this.vendor = vendor;
    }

    AddressRow findAddress(String institutionId, String address) {
        return jdbc.sql("select address, hsm_key_label, public_key, retired_at from custody.signing_address where institution_id = :inst and address = :address")
            .param("inst", institutionId).param("address", address)
            .query((rs, n) -> new AddressRow(rs.getString("address"), rs.getString("hsm_key_label"), rs.getString("public_key"), rs.getObject("retired_at") != null))
            .optional().orElse(null);
    }

    /**
     * 搶冪等代號。回 true 表示搶到；false 表示這個代號已經有一列（另一個請求已提交）。
     * 另一個請求還沒提交時，這句會等到對方提交或回滾。PostgreSQL 在交易裡撞到重複主鍵會讓整個交易作廢，
     * 所以用「撞到就什麼都不做」；SQL Server 接住重複主鍵的錯誤後交易仍可繼續。lockTimeoutMs 為等鎖的上限。
     */
    boolean reserve(String institutionId, String key, String signRequestId, String approvalsHash, int lockTimeoutMs) {
        switch (vendor) {
            case POSTGRESQL -> {
                jdbc.sql("set local lock_timeout = '" + lockTimeoutMs + "ms'").update();
                return jdbc.sql("""
                    insert into custody.sign_idempotency (institution_id, idempotency_key, sign_request_id, approvals_hash) values (:inst, :key, :id, :approvals)
                    on conflict (institution_id, idempotency_key) do nothing""")
                    .param("inst", institutionId).param("key", key).param("id", signRequestId).param("approvals", approvalsHash).update() == 1;
            }
            default -> {
                try {
                    jdbc.sql("set lock_timeout " + lockTimeoutMs + "; insert into custody.sign_idempotency (institution_id, idempotency_key, sign_request_id, approvals_hash) values (:inst, :key, :id, :approvals)")
                        .param("inst", institutionId).param("key", key).param("id", signRequestId).param("approvals", approvalsHash).update();
                    return true;
                } catch (DuplicateKeyException e) {
                    return false;
                }
            }
        }
    }

    IdempotencyRow findIdempotency(String institutionId, String key) {
        return jdbc.sql("select sign_request_id, created_at, approvals_hash from custody.sign_idempotency where institution_id = :inst and idempotency_key = :key")
            .param("inst", institutionId).param("key", key)
            .query((rs, n) -> new IdempotencyRow(rs.getString("sign_request_id"), instant(rs, "created_at"), rs.getString("approvals_hash"))).optional().orElse(null);
    }

    /** 只刪過期的那一列：兩個請求同時遇到過期的列，不會把對方剛插進去的新列刪掉。 */
    void deleteExpired(String institutionId, String key, Instant cutoff) {
        jdbc.sql("delete from custody.sign_idempotency where institution_id = :inst and idempotency_key = :key and created_at < :cutoff")
            .param("inst", institutionId).param("key", key).param("cutoff", ApiStore.utc(cutoff)).update();
    }

    SignRow findSignRequest(String institutionId, String id) {
        return jdbc.sql("select " + SIGN_COLUMNS + " from custody.sign_request where institution_id = :inst and id = :id")
            .param("inst", institutionId).param("id", id).query(SIGN_ROW).optional().orElse(null);
    }

    void insertSigned(String id, String requestId, String institutionId, String apiKeyId, String address, String digest, String reference,
                      String idempotencyKey, String signatureHex, int latencyMs) {
        jdbc.sql("""
            insert into custody.sign_request (id, request_id, institution_id, api_key_id, address, digest, reference, idempotency_key,
              status, signature_hex, latency_ms)
            values (:id, :requestId, :inst, :keyId, :address, :digest, :reference, :idem, 'signed', :sig, :latency)""")
            .param("id", id).param("requestId", requestId).param("inst", institutionId).param("keyId", apiKeyId).param("address", address)
            .param("digest", digest).param("reference", reference).param("idem", idempotencyKey).param("sig", signatureHex).param("latency", latencyMs)
            .update();
    }

    void insertRejected(String id, String requestId, String institutionId, String apiKeyId, String address, String digest, String reference,
                        String idempotencyKey, String errorCode, String errorMessage, int latencyMs) {
        jdbc.sql("""
            insert into custody.sign_request (id, request_id, institution_id, api_key_id, address, digest, reference, idempotency_key,
              status, error_code, error_message, latency_ms)
            values (:id, :requestId, :inst, :keyId, :address, :digest, :reference, :idem, 'rejected', :code, :message, :latency)""")
            .param("id", id).param("requestId", requestId).param("inst", institutionId).param("keyId", apiKeyId).param("address", address)
            .param("digest", digest).param("reference", reference).param("idem", idempotencyKey).param("code", errorCode)
            .param("message", cut(errorMessage, 500)).param("latency", latencyMs).update();
    }

    Page list(String institutionId, Filters f, int page, int pageSize) {
        StringBuilder where = new StringBuilder(" where institution_id = :inst");
        if (f.from() != null) where.append(" and created_at >= :from");
        if (f.to() != null) where.append(" and created_at <= :to");
        if (f.address() != null) where.append(" and address = :address");
        if (f.status() != null) where.append(" and status = :status");
        if (f.reference() != null) where.append(" and reference = :reference");

        var count = jdbc.sql("select count(*) from custody.sign_request" + where).param("inst", institutionId);
        var rows = jdbc.sql("select " + SIGN_COLUMNS + " from custody.sign_request" + where
            + " order by created_at desc, id desc offset :offset rows fetch next :size rows only")
            .param("inst", institutionId).param("offset", (page - 1) * pageSize).param("size", pageSize);
        if (f.from() != null) { count = count.param("from", ApiStore.utc(f.from())); rows = rows.param("from", ApiStore.utc(f.from())); }
        if (f.to() != null) { count = count.param("to", ApiStore.utc(f.to())); rows = rows.param("to", ApiStore.utc(f.to())); }
        if (f.address() != null) { count = count.param("address", f.address()); rows = rows.param("address", f.address()); }
        if (f.status() != null) { count = count.param("status", f.status()); rows = rows.param("status", f.status()); }
        if (f.reference() != null) { count = count.param("reference", f.reference()); rows = rows.param("reference", f.reference()); }
        return new Page(new ArrayList<>(rows.query(SIGN_ROW).list()), count.query(Integer.class).single());
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }

    private static String cut(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }
}
