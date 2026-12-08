package tw.bsos.hsmsigning.health;

import java.time.Duration;

import javax.sql.DataSource;

import org.springframework.jdbc.core.JdbcTemplate;

import tw.bsos.hsmsigning.db.DbVendor;
import tw.bsos.hsmsigning.health.SystemHealth.Level;

/**
 * 呼叫紀錄的分割：分割維護每天預建到四個月後，這裡數「這個月之後」有幾個月已經有自己的分割（台北時間的月份，以資料庫的時鐘為準）。
 * <ul>
 *   <li>PostgreSQL：下個月沒有分割，月初所有 API 呼叫都會寫不進呼叫紀錄而失敗。不到 1 個月是嚴重，不到 2 個月警告。</li>
 *   <li>SQL Server：沒有預建的月份寫進最右邊不設限的分割，不會寫入失敗（只是之後卸下要多搬資料），最高只算警告。</li>
 * </ul>
 * 用應用程式帳號查：PostgreSQL 的系統目錄、SQL Server 分割函式的中繼資料，資料庫裡的帳號都看得到，不用另外授權。
 * 查詢本身最多 10 秒；從連線池拿連線的等待不算在內（由連線池自己的逾時決定）。
 */
final class CallLogPartitionCheck implements HealthCheck {
    static final Duration QUERY_TIMEOUT = Duration.ofSeconds(10);

    /** 分割的名稱是 call_log_YYYY_MM，比這個月晚的有幾個。 */
    static final String POSTGRESQL = """
        select count(*) from pg_inherits i join pg_class c on c.oid = i.inhrelid
        where i.inhparent = 'custody.call_log'::regclass
          and to_date(substring(c.relname from 'call_log_(\\d{4}_\\d{2})$'), 'YYYY_MM')
            > date_trunc('month', clock_timestamp() at time zone 'Asia/Taipei')::date""";

    /**
     * 邊界是台北月初 00:00（RANGE RIGHT）：一個月份有自己的分割＝月初與下個月月初兩個邊界都在。數這個月之後有幾個這樣的月份。
     * 加一個月之前先換成台北時間：邊界若是用 UTC 寫的（例如前一天 16:00Z），直接加一個月會加到別的日子。
     */
    static final String SQLSERVER = """
        select count(*) from sys.partition_range_values v
        join sys.partition_functions f on f.function_id = v.function_id
        where f.name = 'pf_call_log_month'
          and cast(v.value as datetimeoffset(6)) > todatetimeoffset(cast(datefromparts(
                year(switchoffset(sysdatetimeoffset(), '+08:00')), month(switchoffset(sysdatetimeoffset(), '+08:00')), 1) as datetime2(6)), '+08:00')
          and exists (select 1 from sys.partition_range_values n where n.function_id = v.function_id
                      and cast(n.value as datetimeoffset(6)) = dateadd(month, 1, switchoffset(cast(v.value as datetimeoffset(6)), '+08:00')))""";

    private final JdbcTemplate jdbc;
    private final DbVendor vendor;

    CallLogPartitionCheck(DataSource dataSource, DbVendor vendor) {
        this(dataSource, vendor, QUERY_TIMEOUT);
    }

    CallLogPartitionCheck(DataSource dataSource, DbVendor vendor, Duration timeout) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.jdbc.setQueryTimeout((int) timeout.toSeconds());
        this.vendor = vendor;
    }

    @Override
    public String key() {
        return "call-log-partitions";
    }

    @Override
    public String name() {
        return "呼叫紀錄的分割";
    }

    @Override
    public String failureMessage() {
        return "查不到分割";
    }

    @Override
    public Outcome check() {
        Integer ahead = jdbc.queryForObject(vendor == DbVendor.POSTGRESQL ? POSTGRESQL : SQLSERVER, Integer.class);
        if (ahead == null) throw new IllegalStateException("查分割沒有回傳筆數");
        return Outcome.message(level(vendor, ahead), "已預建到 " + ahead + " 個月後");
    }

    static Level level(DbVendor vendor, int ahead) {
        if (ahead >= 2) return Level.OK;
        return ahead < 1 && vendor == DbVendor.POSTGRESQL ? Level.CRITICAL : Level.WARNING;
    }
}
