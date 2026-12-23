package tw.bsos.hsmsigning.health;

import java.time.Duration;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

import tw.bsos.hsmsigning.db.DbVendor;

/**
 * 清理過期的呼叫紀錄：呼叫資料庫擁有者的 {@code call_log_purge}（PostgreSQL 是函式，SQL Server 是預存程序），一次最多刪 2,000 筆，
 * 還有剩就隔 {@link #PAUSE} 再呼叫，直到沒有剩，每次最多跑 {@link #MAX_RUN}（剩下的下次再清）。
 * 要刪哪些由資料庫決定（資料庫的時鐘減掉 call_log_retention 的保存月數），這裡不帶任何參數；應用程式帳號只有執行它的權限，沒有 call_log 的 DELETE。
 * <p>
 * 在每日系統檢查的執行緒上跑（{@link SystemHealthChecker}），不算進系統檢查的結果。清理沒跑只會讓資料變多，不影響 API：
 * 出錯只在日誌記一行 {@code hsm-call-log}，不往外丟。過期的資料一直沒清掉，系統檢查的「呼叫紀錄的保存期限」會警告。
 */
class CallLogPurge {
    private static final Logger LOG = LoggerFactory.getLogger(CallLogPurge.class);
    static final Duration PAUSE = Duration.ofMillis(200);
    static final Duration MAX_RUN = Duration.ofMinutes(5);
    /** 一批的查詢最多等這麼久（不含等連線池給連線），卡住時不要一直佔著系統檢查的執行緒。 */
    static final Duration QUERY_TIMEOUT = Duration.ofSeconds(60);

    /** 一批的結果：刪了幾筆、還有沒有過期的列。拿不到鎖（另一個清理還在跑）時是 0 筆、沒有剩。 */
    record Batch(int deleted, boolean more) { }

    /** 跑一次的結果：總共刪了幾筆，有沒有出錯（出錯時 deleted 是出錯前已經刪掉的）。被中斷時不算出錯。 */
    record Run(int deleted, boolean failed) { }

    interface Database {
        Batch purge() throws Exception;
    }

    interface Sleeper {
        void sleep(Duration d) throws InterruptedException;
    }

    private final Database db;
    private final Sleeper sleeper;
    private final Duration pause;
    private final Duration maxRun;

    CallLogPurge(DataSource dataSource, DbVendor vendor) {
        this(database(dataSource, vendor), d -> Thread.sleep(d), PAUSE, MAX_RUN);
    }

    CallLogPurge(Database db, Sleeper sleeper, Duration pause, Duration maxRun) {
        this.db = db;
        this.sleeper = sleeper;
        this.pause = pause;
        this.maxRun = maxRun;
    }

    static Database database(DataSource dataSource, DbVendor vendor) {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.setQueryTimeout((int) QUERY_TIMEOUT.toSeconds());
        String sql = vendor == DbVendor.POSTGRESQL ? "select deleted, more from custody.call_log_purge()" : "exec custody.call_log_purge";
        return () -> jdbc.queryForObject(sql, (rs, n) -> new Batch(rs.getInt("deleted"), rs.getBoolean("more")));
    }

    /** 跑一次：迴圈到沒有剩或時間到。出錯或被中斷時，deleted 是已經刪掉的筆數。 */
    Run run() {
        long start = System.nanoTime();
        int total = 0;
        try {
            while (true) {
                Batch b = db.purge();
                total += b.deleted();
                if (!b.more()) break;
                if (Duration.ofNanos(System.nanoTime() - start).plus(pause).compareTo(maxRun) >= 0) {
                    LOG.info("hsm-call-log 清理呼叫紀錄跑滿 {} 分鐘，這次刪了 {} 筆，還有過期的資料下次再清", maxRun.toMinutes(), total);
                    return new Run(total, false);
                }
                sleeper.sleep(pause);
            }
            if (total > 0) LOG.info("hsm-call-log 清理呼叫紀錄：刪了 {} 筆過期的資料", total);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            // 只記一行（不印堆疊）：清理失敗不影響服務，下次照常再跑
            LOG.warn("hsm-call-log user.warning 清理呼叫紀錄失敗，這次刪了 {} 筆：{}", total, e.toString().replace('\n', ' '));
            return new Run(total, true);
        }
        return new Run(total, false);
    }
}
