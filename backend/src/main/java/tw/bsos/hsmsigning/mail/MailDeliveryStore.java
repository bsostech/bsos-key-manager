package tw.bsos.hsmsigning.mail;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import tw.bsos.hsmsigning.db.DbVendor;

/**
 * mail_delivery：每封信的每個收件人一列。寫回結果都帶認領時的 attempts 當條件：認領逾期、被別的實例重新認領後，
 * 原本那個實例晚到的寫回對不上次數，不會蓋掉新的結果。
 */
@Component
public class MailDeliveryStore {
    public record Claimed(String messageId, String email, int attempts, Instant createdAt) {}

    public record Content(String subject, String body) {}

    public record Row(String messageId, String email, String notificationId, String institutionId, String subject, String status, int attempts,
                      Instant nextAttemptAt, Instant leaseUntil, String lastError, Instant sentAt, Instant failedAt, Instant createdAt) {}

    public record Filters(String notificationId, String status, Instant from, Instant to) {}

    public record Page(List<Row> rows, long total) {}

    public record Pending(long count, Instant oldestCreatedAt) {}

    private final JdbcClient jdbc;
    private final DbVendor vendor;

    MailDeliveryStore(JdbcClient jdbc, DbVendor vendor) {
        this.jdbc = jdbc;
        this.vendor = vendor;
    }

    void insert(String messageId, List<String> emails, Instant now) {
        for (String email : emails) {
            jdbc.sql("""
                insert into custody.mail_delivery (message_id, email, status, attempts, next_attempt_at, created_at)
                values (:id, :email, 'pending', 0, :now, :now)""")
                .param("id", messageId).param("email", email).param("now", utc(now)).update();
        }
    }

    /**
     * 認領一批到期、沒有被別人認領中的信（最早到期的先）：次數加 1、認領到期時間設成 leaseUntil。單一敘述，被別人鎖住的列直接跳過。
     * SQL Server 不能透過 CTE 更新：那算更新衍生的物件，欄位層級的 UPDATE 授權不適用，所以更新基底表、用子查詢挑列。
     */
    public List<Claimed> claim(Instant now, Instant leaseUntil, int limit) {
        String sql = vendor == DbVendor.SQLSERVER ? """
            update d set attempts = d.attempts + 1, lease_until = :lease
            output inserted.message_id, inserted.email, inserted.attempts, inserted.created_at
            from custody.mail_delivery d
            join (select top (:limit) message_id, email from custody.mail_delivery with (updlock, readpast, rowlock)
                  where status = 'pending' and next_attempt_at <= :now and (lease_until is null or lease_until <= :now)
                  order by next_attempt_at) c on c.message_id = d.message_id and c.email = d.email""" : """
            with c as (
              select message_id, email from custody.mail_delivery
              where status = 'pending' and next_attempt_at <= :now and (lease_until is null or lease_until <= :now)
              order by next_attempt_at
              limit :limit
              for update skip locked)
            update custody.mail_delivery d set attempts = d.attempts + 1, lease_until = :lease
            from c where d.message_id = c.message_id and d.email = c.email
            returning d.message_id, d.email, d.attempts, d.created_at""";
        return jdbc.sql(sql).param("limit", limit).param("lease", utc(leaseUntil)).param("now", utc(now))
            .query((rs, n) -> new Claimed(rs.getString("message_id"), rs.getString("email"), rs.getInt("attempts"), instant(rs, "created_at"))).list();
    }

    Content content(String messageId) {
        return jdbc.sql("select subject, body from custody.mail_message where id = :id").param("id", messageId)
            .query((rs, n) -> new Content(rs.getString("subject"), rs.getString("body"))).single();
    }

    public boolean markSent(Claimed c, Instant now) {
        return jdbc.sql("""
            update custody.mail_delivery set status = 'sent', sent_at = :now, lease_until = null, last_error = null
            where message_id = :id and email = :email and attempts = :attempts and status = 'pending'""")
            .param("now", utc(now)).param("id", c.messageId()).param("email", c.email()).param("attempts", c.attempts()).update() == 1;
    }

    public boolean markRetry(Claimed c, Instant next, String error) {
        return jdbc.sql("""
            update custody.mail_delivery set next_attempt_at = :next, lease_until = null, last_error = :error
            where message_id = :id and email = :email and attempts = :attempts and status = 'pending'""")
            .param("next", utc(next)).param("error", error).param("id", c.messageId()).param("email", c.email()).param("attempts", c.attempts()).update() == 1;
    }

    public boolean markFailed(Claimed c, Instant now, String error) {
        return jdbc.sql("""
            update custody.mail_delivery set status = 'failed', failed_at = :now, lease_until = null, last_error = :error
            where message_id = :id and email = :email and attempts = :attempts and status = 'pending'""")
            .param("now", utc(now)).param("error", error).param("id", c.messageId()).param("email", c.email()).param("attempts", c.attempts()).update() == 1;
    }

    public Pending pending() {
        return jdbc.sql("select count(*) as n, min(created_at) as oldest from custody.mail_delivery where status = 'pending'")
            .query((rs, n) -> new Pending(rs.getLong("n"), instant(rs, "oldest"))).single();
    }

    public record LastFailure(Instant at, String error) {}

    /** 最近一次寄出的時間；沒有寄出過是 null。 */
    public Instant lastSentAt() {
        return jdbc.sql("""
            select sent_at from custody.mail_delivery where status = 'sent'
            order by sent_at desc offset 0 rows fetch next 1 rows only""")
            .query((rs, n) -> instant(rs, "sent_at")).optional().orElse(null);
    }

    /** 最近一次失敗（時間與錯誤）；沒有失敗過是 null。 */
    public LastFailure lastFailure() {
        return jdbc.sql("""
            select failed_at, last_error from custody.mail_delivery where status = 'failed'
            order by failed_at desc offset 0 rows fetch next 1 rows only""")
            .query((rs, n) -> new LastFailure(instant(rs, "failed_at"), rs.getString("last_error"))).optional().orElse(null);
    }

    public long failedSince(Instant since) {
        return jdbc.sql("select count(*) from custody.mail_delivery where status = 'failed' and failed_at >= :since")
            .param("since", utc(since)).query(Long.class).single();
    }

    /** 每種信在 since 之後的失敗數（沒有失敗的不在裡面）。 */
    public Map<String, Long> failedSinceByType(Instant since) {
        Map<String, Long> out = new LinkedHashMap<>();
        jdbc.sql("""
            select m.notification_id, count(*) as n from custody.mail_delivery d join custody.mail_message m on m.id = d.message_id
            where d.status = 'failed' and d.failed_at >= :since group by m.notification_id""")
            .param("since", utc(since)).query((rs, n) -> out.put(rs.getString("notification_id"), rs.getLong("n"))).list();
        return out;
    }

    public Page list(Filters f, int page, int size) {
        Map<String, Object> params = new LinkedHashMap<>();
        String where = where(f, params);
        long total = jdbc.sql("select count(*)" + where).params(params).query(Long.class).single();
        params.put("offset", (page - 1) * size);
        params.put("size", size);
        return new Page(rows(where + " order by d.created_at desc, d.message_id, d.email offset :offset rows fetch next :size rows only", params), total);
    }

    /** 匯出：符合條件的前 limit 筆（呼叫端多取一筆判斷有沒有超過上限），順序同列表。 */
    public List<Row> listForExport(Filters f, int limit) {
        Map<String, Object> params = new LinkedHashMap<>();
        String where = where(f, params);
        params.put("size", limit);
        return rows(where + " order by d.created_at desc, d.message_id, d.email offset 0 rows fetch next :size rows only", params);
    }

    private List<Row> rows(String whereAndOrder, Map<String, Object> params) {
        return new ArrayList<>(jdbc.sql("""
            select d.message_id, d.email, m.notification_id, m.institution_id, m.subject, d.status, d.attempts, d.next_attempt_at, d.lease_until,
                   d.last_error, d.sent_at, d.failed_at, d.created_at""" + whereAndOrder).params(params).query(MailDeliveryStore::row).list());
    }

    private static String where(Filters f, Map<String, Object> params) {
        StringBuilder where = new StringBuilder(" from custody.mail_delivery d join custody.mail_message m on m.id = d.message_id where 1 = 1");
        if (f.notificationId() != null) {
            where.append(" and m.notification_id = :type");
            params.put("type", f.notificationId());
        }
        if (f.status() != null) {
            where.append(" and d.status = :status");
            params.put("status", f.status());
        }
        if (f.from() != null) {
            where.append(" and d.created_at >= :from");
            params.put("from", utc(f.from()));
        }
        if (f.to() != null) {
            where.append(" and d.created_at <= :to");
            params.put("to", utc(f.to()));
        }
        return where.toString();
    }

    private static Row row(ResultSet rs, int n) throws SQLException {
        return new Row(rs.getString("message_id"), rs.getString("email"), rs.getString("notification_id"), rs.getString("institution_id"), rs.getString("subject"),
            rs.getString("status"), rs.getInt("attempts"), instant(rs, "next_attempt_at"), instant(rs, "lease_until"), rs.getString("last_error"),
            instant(rs, "sent_at"), instant(rs, "failed_at"), instant(rs, "created_at"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }

    private static OffsetDateTime utc(Instant t) {
        return OffsetDateTime.ofInstant(t, ZoneOffset.UTC);
    }
}
