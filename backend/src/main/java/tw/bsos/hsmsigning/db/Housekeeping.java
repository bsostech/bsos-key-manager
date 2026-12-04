package tw.bsos.hsmsigning.db;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 每天清一次過期的暫存資料：冪等代號（7 天後失效）、後台登入狀態（閒置 15 分鐘就失效，留一天再刪）、速率計數（只算當下這一分鐘）。
 * 這三張都不是稽核紀錄，應用程式帳號本來就有刪除權限；呼叫紀錄、簽名紀錄、操作紀錄完全不碰。
 * 平常只有撞到同一個冪等代號、同一個登入權杖、同一家客戶再呼叫時才順便刪，沒人再用的就一直留著。
 */
@Component
@ConditionalOnProperty(name = "custody.housekeeping.enabled", havingValue = "true", matchIfMissing = true)
public class Housekeeping {
    private static final Logger LOG = LoggerFactory.getLogger(Housekeeping.class);
    /** 簽名時判斷冪等代號過期也用這個。 */
    public static final Duration IDEMPOTENCY_TTL = Duration.ofDays(7);
    static final Duration SESSION_KEEP = Duration.ofDays(1);
    static final Duration RATE_KEEP = Duration.ofHours(1);

    private final JdbcClient jdbc;
    private final Clock clock;

    Housekeeping(JdbcClient jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @Scheduled(cron = "0 30 3 * * *", zone = "Asia/Taipei")
    void daily() {
        try {
            run();
        } catch (RuntimeException e) {
            LOG.error("清理過期的暫存資料失敗", e);
        }
    }

    public record Deleted(int idempotencyKeys, int adminSessions, int rateCounters) {}

    public Deleted run() {
        Instant now = clock.instant();
        int idempotency = delete("delete from custody.sign_idempotency where created_at < :before", now.minus(IDEMPOTENCY_TTL));
        int sessions = delete("delete from custody.admin_session where last_seen_at < :before", now.minus(SESSION_KEEP));
        int counters = delete("delete from custody.rate_limit_counter where window_start < :before", now.minus(RATE_KEEP));
        LOG.info("清理過期的暫存資料：冪等代號 {} 列、後台登入狀態 {} 列、速率計數 {} 列", idempotency, sessions, counters);
        return new Deleted(idempotency, sessions, counters);
    }

    private int delete(String sql, Instant before) {
        return jdbc.sql(sql).param("before", OffsetDateTime.ofInstant(before, ZoneOffset.UTC)).update();
    }
}
