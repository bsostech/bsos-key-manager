package tw.bsos.hsmsigning.change;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * 待生效的變更（pending_change）。只新增與結案：內容與生效時間寫入後不改（應用程式帳號只有結案欄位的 UPDATE）。
 * 結案只從 pending 轉出，條件寫在 UPDATE 裡，兩個實例同時結案同一筆時只有一個成功。
 */
@Component
public class PendingChangeStore {
    public static final String CERT_REPLACE = "cert-replace";
    public static final String ACTIVATION_REISSUE = "activation-reissue";
    public static final String SIGN_LOCK_DISABLE = "sign-lock-disable";
    public static final String SIGN_LOCK_KEY_REMOVE = "sign-lock-key-remove";

    public record Change(String id, String institutionId, String kind, String status, String summary, String address, String targetId,
                         String certFingerprint, String certSubject, Instant certExpiresAt, String requestedBy, Instant requestedAt, Instant effectiveAt,
                         Instant closedAt, String closedBy, String closeReason, String closeNote, String approvalMessage) {
        public boolean pending() {
            return status.equals("pending");
        }
    }

    private static final String COLUMNS = """
        select id, institution_id, kind, status, summary, address, target_id, cert_fingerprint, cert_subject, cert_expires_at,
               requested_by, requested_at, effective_at, closed_at, closed_by, close_reason, close_note, approval_message from custody.pending_change""";
    private static final RowMapper<Change> ROW = PendingChangeStore::change;

    private final JdbcClient jdbc;

    PendingChangeStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(Change c) {
        jdbc.sql("""
            insert into custody.pending_change (id, institution_id, kind, status, summary, address, target_id, cert_fingerprint, cert_subject,
              cert_expires_at, requested_by, requested_at, effective_at, approval_message)
            values (:id, :inst, :kind, 'pending', :summary, :address, :target, :fp, :subject, :expires, :by, :at, :effective, :message)""")
            .param("id", c.id()).param("inst", c.institutionId()).param("kind", c.kind()).param("summary", c.summary())
            .param("address", c.address()).param("target", c.targetId()).param("fp", c.certFingerprint()).param("subject", c.certSubject())
            .param("expires", utc(c.certExpiresAt())).param("by", c.requestedBy()).param("at", utc(c.requestedAt())).param("effective", utc(c.effectiveAt()))
            .param("message", c.approvalMessage()).update();
    }

    public Change find(String id) {
        return jdbc.sql(COLUMNS + " where id = :id").param("id", id).query(ROW).optional().orElse(null);
    }

    /** 這家客戶還在等生效的變更，依生效時間排序。 */
    public List<Change> pending(String institutionId) {
        return jdbc.sql(COLUMNS + " where institution_id = :id and status = 'pending' order by effective_at, id").param("id", institutionId).query(ROW).list();
    }

    /** 這家客戶已結束（生效、取消、失敗）的變更，結束時間新的在前。 */
    public List<Change> ended(String institutionId) {
        return jdbc.sql(COLUMNS + " where institution_id = :id and status <> 'pending' order by closed_at desc, id desc").param("id", institutionId).query(ROW).list();
    }

    /** 生效時間已到、還沒結案的變更（排程用）。 */
    public List<Change> due(Instant now, int limit) {
        return jdbc.sql(COLUMNS + " where status = 'pending' and effective_at <= :now order by effective_at, id offset 0 rows fetch next :limit rows only")
            .param("now", utc(now)).param("limit", limit).query(ROW).list();
    }

    /** 結案；reason 是結束原因的代碼（見 PendingChangeService 的 REASON_*）。這筆已經不是 pending（另一個實例剛結案）時回 false。 */
    public boolean close(String id, String status, String reason, Instant at, String by, String note) {
        return jdbc.sql("""
            update custody.pending_change set status = :status, close_reason = :reason, closed_at = :at, closed_by = :by, close_note = :note
            where id = :id and status = 'pending'""")
            .param("status", status).param("reason", reason).param("at", utc(at)).param("by", by).param("note", note).param("id", id).update() == 1;
    }

    /** 客戶目前使用中的簽名地址；沒有時為 null。 */
    public String activeAddress(String institutionId) {
        return jdbc.sql("select address from custody.signing_address where institution_id = :id and retired_at is null")
            .param("id", institutionId).query(String.class).optional().orElse(null);
    }

    private static Change change(ResultSet rs, int n) throws SQLException {
        return new Change(rs.getString("id"), rs.getString("institution_id"), rs.getString("kind"), rs.getString("status"), rs.getString("summary"),
            rs.getString("address"), rs.getString("target_id"), rs.getString("cert_fingerprint"), rs.getString("cert_subject"), instant(rs, "cert_expires_at"),
            rs.getString("requested_by"), instant(rs, "requested_at"), instant(rs, "effective_at"), instant(rs, "closed_at"), rs.getString("closed_by"),
            rs.getString("close_reason"), rs.getString("close_note"), rs.getString("approval_message"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }

    private static OffsetDateTime utc(Instant t) {
        return t == null ? null : OffsetDateTime.ofInstant(t, ZoneOffset.UTC);
    }
}
