package tw.bsos.hsmsigning.health;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;

import javax.sql.DataSource;

import org.springframework.jdbc.core.JdbcTemplate;

import tw.bsos.hsmsigning.db.DbVendor;
import tw.bsos.hsmsigning.health.SystemHealth.Level;

/**
 * 呼叫紀錄的保存期限：目前保存幾個月（call_log_retention 最新的一列），最舊的資料有幾個月（以資料庫的時鐘算）。
 * 過期的資料由 {@link CallLogPurge} 每天清掉；最舊的資料超過期限 {@link #GRACE} 還在，表示清理停了，警告。
 * 清理沒跑只會讓資料變多、不影響 API，所以不會是嚴重（查詢出錯時仍由 {@link SystemHealthChecker} 記為嚴重）。
 * 期限跟資料庫的 call_log_cutoff 一樣以 UTC 算月份；寬限有 3 天，跟資料庫差幾微秒沒有影響。
 * 用應用程式帳號查（兩張表都有 SELECT）；查詢本身最多 10 秒，從連線池拿連線的等待不算在內。
 */
final class CallLogRetentionCheck implements HealthCheck {
    static final Duration QUERY_TIMEOUT = Duration.ofSeconds(10);
    static final Duration GRACE = Duration.ofDays(3);

    static final String POSTGRESQL = """
        select (select r.months from custody.call_log_retention r order by r.seq desc limit 1) as months,
               (select min(c.logged_at) from custody.call_log c) as oldest,
               now() as db_now""";

    static final String SQLSERVER = """
        select (select top (1) r.months from custody.call_log_retention r order by r.seq desc) as months,
               (select min(c.logged_at) from custody.call_log c) as oldest,
               sysdatetimeoffset() as db_now""";

    private final JdbcTemplate jdbc;
    private final DbVendor vendor;

    CallLogRetentionCheck(DataSource dataSource, DbVendor vendor) {
        this(dataSource, vendor, QUERY_TIMEOUT);
    }

    CallLogRetentionCheck(DataSource dataSource, DbVendor vendor, Duration timeout) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.jdbc.setQueryTimeout((int) timeout.toSeconds());
        this.vendor = vendor;
    }

    @Override
    public String key() {
        return "call-log-retention";
    }

    @Override
    public String name() {
        return "呼叫紀錄的保存期限";
    }

    @Override
    public String failureMessage() {
        return "查不到保存期限";
    }

    @Override
    public Outcome check() {
        return jdbc.queryForObject(vendor == DbVendor.POSTGRESQL ? POSTGRESQL : SQLSERVER, (rs, n) -> {
            int months = rs.getInt("months");
            if (rs.wasNull()) throw new IllegalStateException("call_log_retention 沒有任何一列");
            return outcome(months, rs.getObject("oldest", OffsetDateTime.class), rs.getObject("db_now", OffsetDateTime.class));
        });
    }

    /** oldest 是 null 表示還沒有呼叫紀錄。 */
    static Outcome outcome(int months, OffsetDateTime oldest, OffsetDateTime now) {
        String kept = "保存 " + months + " 個月";
        if (oldest == null) return Outcome.message(Level.OK, kept + "，還沒有資料");
        OffsetDateTime utcNow = now.withOffsetSameInstant(ZoneOffset.UTC);
        OffsetDateTime utcOldest = oldest.withOffsetSameInstant(ZoneOffset.UTC);
        long age = ChronoUnit.MONTHS.between(utcOldest, utcNow);
        String message = kept + "，最舊資料" + (age < 1 ? "不到 1 個月" : " " + age + " 個月");
        OffsetDateTime cutoff = utcNow.minusMonths(months);
        if (utcOldest.isBefore(cutoff.minus(GRACE))) {
            return Outcome.message(Level.WARNING, message + "，超過期限 3 天還沒清掉");
        }
        return Outcome.message(Level.OK, message);
    }
}
