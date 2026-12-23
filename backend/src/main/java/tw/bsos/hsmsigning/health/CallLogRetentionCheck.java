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
 * 呼叫紀錄的保存期限：目前保存幾個月（call_log_retention 最長的一列），最舊的資料有幾個月（以資料庫的時鐘算）。兩種情況警告：
 * <ul>
 *   <li>最舊的資料超過期限 {@link #GRACE} 還在：過期的資料由 {@link CallLogPurge} 每天清掉，還在表示清理停了。</li>
 *   <li>清理超過 {@link #GRACE} 沒有跑完一次（call_log_purge_log 最新的一列；還沒有任何一列時從初始期限寫入的時間算）：
 *       上線頭幾個月還沒有過期的資料，清理每天都失敗（例如自己準備的資料庫少了 EXECUTE）也要看得出來。</li>
 * </ul>
 * 清理沒跑只會讓資料變多、不影響 API，所以不會是嚴重（查詢出錯時仍由 {@link SystemHealthChecker} 記為嚴重）。
 * 期限直接讀資料庫的 call_log_cutoff()，跟資料庫刪除時用的是同一個算法。
 * 用應用程式帳號查（兩張表有 SELECT、期限函式有 EXECUTE）；查詢本身最多 10 秒，從連線池拿連線的等待不算在內。
 */
final class CallLogRetentionCheck implements HealthCheck {
    static final String KEY = "call-log-retention";
    static final Duration QUERY_TIMEOUT = Duration.ofSeconds(10);
    static final Duration GRACE = Duration.ofDays(3);

    static final String POSTGRESQL = """
        select (select max(r.months) from custody.call_log_retention r) as months,
               custody.call_log_cutoff() as cutoff,
               (select min(c.logged_at) from custody.call_log c) as oldest,
               coalesce((select max(p.purged_at) from custody.call_log_purge_log p),
                        (select min(r.set_at) from custody.call_log_retention r)) as last_purge,
               now() as db_now""";

    static final String SQLSERVER = """
        select (select max(r.months) from custody.call_log_retention r) as months,
               custody.call_log_cutoff() as cutoff,
               (select min(c.logged_at) from custody.call_log c) as oldest,
               coalesce((select max(p.purged_at) from custody.call_log_purge_log p),
                        (select min(r.set_at) from custody.call_log_retention r)) as last_purge,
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
        return KEY;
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
            return outcome(months, rs.getObject("cutoff", OffsetDateTime.class), rs.getObject("oldest", OffsetDateTime.class),
                rs.getObject("last_purge", OffsetDateTime.class), rs.getObject("db_now", OffsetDateTime.class));
        });
    }

    /** oldest 是 null 表示還沒有呼叫紀錄；lastPurge 是最近一次清理（還沒清理過時是初始期限寫入的時間）。 */
    static Outcome outcome(int months, OffsetDateTime cutoff, OffsetDateTime oldest, OffsetDateTime lastPurge, OffsetDateTime now) {
        long graceDays = GRACE.toDays();
        StringBuilder message = new StringBuilder("保存 " + months + " 個月");
        Level level = Level.OK;
        if (oldest == null) {
            message.append("，還沒有資料");
        } else {
            long age = ChronoUnit.MONTHS.between(oldest.withOffsetSameInstant(ZoneOffset.UTC), now.withOffsetSameInstant(ZoneOffset.UTC));
            message.append("，最舊資料").append(age < 1 ? "不到 1 個月" : " " + age + " 個月");
            if (oldest.isBefore(cutoff.minus(GRACE))) {
                level = Level.WARNING;
                message.append("，超過期限 ").append(graceDays).append(" 天還沒清掉");
            }
        }
        if (lastPurge != null && lastPurge.isBefore(now.minus(GRACE))) {
            level = Level.WARNING;
            message.append("，清理已經 ").append(Duration.between(lastPurge, now).toDays()).append(" 天沒有跑");
        }
        return Outcome.message(level, message.toString());
    }
}
