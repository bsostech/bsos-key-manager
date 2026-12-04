package tw.bsos.hsmsigning.api;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import tw.bsos.hsmsigning.db.DbVendor;

/**
 * 每家客戶每分鐘的呼叫次數限制，不分用哪把 API Key，兩把輪流呼叫算同一個計數。計數放資料庫，多個服務實例共用同一個數字。
 * 固定窗口：以 UTC 整分鐘為一個窗口，窗口一過計數重新開始。
 */
@Component
public class RateLimiter {
    /** limit 為上限，remaining 為本窗口剩餘次數，resetSeconds 為距離下個窗口的秒數（至少 1）。 */
    public record Result(int limit, int remaining, int resetSeconds, boolean exceeded) {}

    private static final Duration KEEP = Duration.ofMinutes(5);

    private final JdbcClient jdbc;
    private final DbVendor vendor;
    private final Clock clock;
    private final int limit;

    RateLimiter(JdbcClient jdbc, DbVendor vendor, Clock clock, @Value("${custody.rate-limit.per-minute:600}") int limit) {
        this.jdbc = jdbc;
        this.vendor = vendor;
        this.clock = clock;
        this.limit = limit;
    }

    /** 記一次呼叫並回傳目前狀態；超過上限的呼叫也會計入，但 exceeded 為 true。 */
    public Result hit(String institutionId) {
        Instant now = clock.instant();
        Instant window = now.truncatedTo(ChronoUnit.MINUTES);
        int hits = increment(institutionId, window);
        if (hits == 1) {
            // 新窗口的第一次呼叫順便清掉這家客戶舊的計數，資料量不會無限成長
            jdbc.sql("delete from custody.rate_limit_counter where institution_id = :id and window_start < :before")
                .param("id", institutionId).param("before", ApiStore.utc(window.minus(KEEP))).update();
        }
        int reset = (int) Math.max(1, Duration.between(now, window.plus(1, ChronoUnit.MINUTES)).toSeconds());
        return new Result(limit, Math.max(0, limit - hits), reset, hits > limit);
    }

    private int increment(String institutionId, Instant window) {
        String sql = switch (vendor) {
            case POSTGRESQL -> """
                insert into custody.rate_limit_counter (institution_id, window_start, hits) values (:id, :w, 1)
                on conflict (institution_id, window_start) do update set hits = custody.rate_limit_counter.hits + 1
                returning hits""";
            case SQLSERVER -> """
                merge custody.rate_limit_counter with (holdlock) as t
                using (select cast(:id as varchar(40)) as institution_id, cast(:w as datetimeoffset(6)) as window_start) as s
                  on t.institution_id = s.institution_id and t.window_start = s.window_start
                when matched then update set hits = t.hits + 1
                when not matched then insert (institution_id, window_start, hits) values (s.institution_id, s.window_start, 1)
                output inserted.hits;""";
        };
        return jdbc.sql(sql).param("id", institutionId).param("w", ApiStore.utc(window)).query(Integer.class).single();
    }
}
