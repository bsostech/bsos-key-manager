package tw.bsos.hsmsigning.mail;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
public class MailStore {
    public record Template(String id, String subject, String body, boolean enabled, boolean toInstitutionContact, Instant lastSentAt, Instant updatedAt) {}

    public record InstitutionInfo(String id, String code, String name, String contactName, String contactEmail) {}

    /** denied：回 401、403 的次數（認得出是這家客戶，但身分或授權沒過），不含 INSTITUTION_SUSPENDED。 */
    public record CallStats(String institutionId, long total, long serverErrors, long denied) {}

    public record ErrorCount(String errorCode, long count) {}

    public record CertRow(String institutionId, String fingerprint, Instant expiresAt) {}

    private final JdbcClient jdbc;

    MailStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    void seed(MailType type) {
        jdbc.sql("""
            insert into custody.mail_notification (id, subject, body, enabled, to_institution_contact)
            select :id, :subject, :body, :enabled, :contact
            where not exists (select 1 from custody.mail_notification where id = :id)""")
            .param("id", type.id()).param("subject", type.subject()).param("body", type.body()).param("enabled", true)
            .param("contact", type.defaultToInstitutionContact()).update();
    }

    public Template find(String id) {
        return jdbc.sql("select id, subject, body, enabled, to_institution_contact, last_sent_at, updated_at from custody.mail_notification where id = :id")
            .param("id", id).query(MailStore::template).optional().orElse(null);
    }

    public List<Template> list() {
        return jdbc.sql("select id, subject, body, enabled, to_institution_contact, last_sent_at, updated_at from custody.mail_notification").query(MailStore::template).list();
    }

    public List<String> recipients(String notificationId) {
        return jdbc.sql("select email from custody.mail_notification_recipient where notification_id = :id order by email")
            .param("id", notificationId).query(String.class).list();
    }

    public void updateTemplate(String id, String subject, String body, boolean enabled, boolean toInstitutionContact, Instant now) {
        jdbc.sql("""
            update custody.mail_notification set subject = :subject, body = :body, enabled = :enabled, to_institution_contact = :contact, updated_at = :now
            where id = :id""")
            .param("subject", subject).param("body", body).param("enabled", enabled).param("contact", toInstitutionContact).param("now", utc(now)).param("id", id).update();
    }

    public void replaceRecipients(String id, List<String> emails) {
        jdbc.sql("delete from custody.mail_notification_recipient where notification_id = :id").param("id", id).update();
        for (String email : emails) {
            jdbc.sql("insert into custody.mail_notification_recipient (notification_id, email) values (:id, :email)").param("id", id).param("email", email).update();
        }
    }

    void insertMessage(String id, String notificationId, String institutionId, String dedupeKey, String subject, String body, Instant now, List<String> recipients) {
        jdbc.sql("""
            insert into custody.mail_message (id, notification_id, institution_id, dedupe_key, subject, body, created_at)
            values (:id, :nid, :iid, :key, :subject, :body, :now)""")
            .param("id", id).param("nid", notificationId).param("iid", institutionId).param("key", dedupeKey)
            .param("subject", subject).param("body", body).param("now", utc(now)).update();
        for (String email : recipients) {
            jdbc.sql("insert into custody.mail_message_recipient (message_id, email) values (:id, :email)").param("id", id).param("email", email).update();
        }
        jdbc.sql("update custody.mail_notification set last_sent_at = :now where id = :id").param("now", utc(now)).param("id", notificationId).update();
    }

    /** 聯絡 Email 改掉後，舊信箱在冷卻期內繼續收安全相關的通知信：還沒到期的舊信箱，依改掉的時間排序。 */
    List<String> previousContacts(String institutionId, Instant now) {
        return jdbc.sql("""
            select email from custody.institution_previous_contact
            where institution_id = :id and notify_until > :now order by changed_at, email""")
            .param("id", institutionId).param("now", utc(now)).query(String.class).list();
    }

    InstitutionInfo institution(String id) {
        return jdbc.sql("select id, code, name, contact_name, contact_email from custody.institution where id = :id").param("id", id)
            .query((rs, n) -> new InstitutionInfo(rs.getString("id"), rs.getString("code"), rs.getString("name"), rs.getString("contact_name"), rs.getString("contact_email")))
            .optional().orElse(null);
    }

    List<CallStats> callStats(Instant from, Instant to) {
        return jdbc.sql("""
            select c.institution_id, count(*) as total,
                   sum(case when c.http_status >= 500 then 1 else 0 end) as server_errors,
                   sum(case when c.http_status in (401, 403) and c.error_code <> 'INSTITUTION_SUSPENDED' then 1 else 0 end) as denied
            from custody.call_log c
            join custody.institution i on i.id = c.institution_id
            where c.logged_at >= :from and c.logged_at < :to and i.status = 'active'
            group by c.institution_id""")
            .param("from", utc(from)).param("to", utc(to))
            .query((rs, n) -> new CallStats(rs.getString("institution_id"), rs.getLong("total"), rs.getLong("server_errors"), rs.getLong("denied"))).list();
    }

    List<ErrorCount> errorCounts(String institutionId, Instant from, Instant to) {
        return jdbc.sql("""
            select error_code, count(*) as n from custody.call_log
            where institution_id = :id and logged_at >= :from and logged_at < :to and error_code is not null
            group by error_code order by n desc, error_code""")
            .param("id", institutionId).param("from", utc(from)).param("to", utc(to))
            .query((rs, n) -> new ErrorCount(rs.getString("error_code"), rs.getLong("n"))).list();
    }

    List<CertRow> activeInstitutionCerts() {
        return jdbc.sql("select id, cert_fingerprint, cert_expires_at from custody.institution where status = 'active'")
            .query((rs, n) -> new CertRow(rs.getString("id"), rs.getString("cert_fingerprint"), instant(rs, "cert_expires_at"))).list();
    }

    Map<String, String> healthLevels() {
        Map<String, String> levels = new LinkedHashMap<>();
        jdbc.sql("select item_key, level from custody.system_health_level").query((rs, n) -> levels.put(rs.getString("item_key"), rs.getString("level"))).list();
        return levels;
    }

    void saveHealthLevel(String key, String level, Instant now) {
        int updated = jdbc.sql("update custody.system_health_level set level = :level, updated_at = :now where item_key = :key")
            .param("level", level).param("now", utc(now)).param("key", key).update();
        if (updated == 0) {
            jdbc.sql("insert into custody.system_health_level (item_key, level, updated_at) values (:key, :level, :now)")
                .param("key", key).param("level", level).param("now", utc(now)).update();
        }
    }

    private static Template template(ResultSet rs, int n) throws SQLException {
        return new Template(rs.getString("id"), rs.getString("subject"), rs.getString("body"), rs.getBoolean("enabled"), rs.getBoolean("to_institution_contact"),
            instant(rs, "last_sent_at"), instant(rs, "updated_at"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }

    private static OffsetDateTime utc(Instant t) {
        return OffsetDateTime.ofInstant(t, ZoneOffset.UTC);
    }
}
