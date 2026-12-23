package tw.bsos.hsmsigning.health;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import tw.bsos.hsmsigning.health.HealthCheck.Outcome;
import tw.bsos.hsmsigning.health.SystemHealth.Item;
import tw.bsos.hsmsigning.health.SystemHealth.Level;
import tw.bsos.hsmsigning.support.MutableClock;

class SystemHealthTest {
    @Test
    void theStatusIsTheWorstLevelUntilTheLastRunIsOlderThanTwoDays() {
        MutableClock clock = new MutableClock();
        clock.set(Instant.parse("2026-12-08T04:00:00Z"));
        SystemHealth health = new SystemHealth(clock);
        assertThat(health.startedAt()).isEqualTo(clock.instant());
        assertThat(health.read()).as("還沒跑完第一次").isEqualTo(new SystemHealth.Result("stale", null, List.of()));

        Item disk = new Item("data-disk", "資料磁碟", Level.WARNING, Map.of("usedPercent", 83));
        Item crl = new Item("client-ca-crl", "撤銷清單", Level.OK, Map.of("message", "x"));
        health.record(clock.instant(), List.of(crl, disk));
        assertThat(health.read().status()).isEqualTo("warning");
        clock.set(clock.instant().plus(Duration.ofHours(48)));
        assertThat(health.read().status()).as("剛好 48 小時").isEqualTo("warning");
        clock.set(clock.instant().plusSeconds(1));
        SystemHealth.Result stale = health.read();
        assertThat(stale.status()).isEqualTo("stale");
        assertThat(stale.items()).as("逾時照樣有項目").containsExactly(crl, disk);
    }

    @Test
    void levelsAreWrittenInLowerCaseAsInTheApiAndTheTable() {
        assertThat(List.of(Level.values())).extracting(Level::code).containsExactly("ok", "warning", "critical");
        assertThat(Level.of("critical")).isEqualTo(Level.CRITICAL);
        assertThat(Level.CRITICAL).isGreaterThan(Level.WARNING).isGreaterThan(Level.OK);
    }

    @Test
    void theDetailMatchesTheConsoleAndTheMail() {
        Item retention = new Item("call-log-retention", "呼叫紀錄的保存期限", Level.OK, Map.of("message", "保存 24 個月，最舊資料 5 個月"));
        assertThat(SystemHealth.detail(retention)).isEqualTo("：保存 24 個月，最舊資料 5 個月");
        assertThat(SystemHealth.description(retention)).isEqualTo("保存 24 個月，最舊資料 5 個月");
        assertThat(SystemHealth.detail(new Item("data-disk", "資料磁碟", Level.WARNING, Map.of("usedPercent", 83)))).isEqualTo("用量 83%");
        assertThat(SystemHealth.detail(new Item("time-sync", "校時", Level.WARNING, Map.of("offsetSeconds", 1.5)))).isEqualTo("時間偏差 1.5 秒");
        assertThat(SystemHealth.detail(new Item("time-sync", "校時", Level.OK, Map.of("offsetSeconds", 0.0)))).isEqualTo("時間偏差 0 秒");
    }

    static final OffsetDateTime NOW = OffsetDateTime.parse("2026-12-23T04:00:00Z");
    static final OffsetDateTime CUTOFF = OffsetDateTime.parse("2024-12-23T00:00:00Z");   // 24 個月，資料庫以天為單位算
    static final OffsetDateTime PURGED = NOW.minusHours(20);

    static Outcome retention(OffsetDateTime oldest, OffsetDateTime lastPurge) {
        return CallLogRetentionCheck.outcome(24, CUTOFF, oldest, lastPurge, NOW);
    }

    @Test
    void retentionSaysHowManyMonthsAreKeptAndHowOldTheOldestRowIs() {
        assertThat(retention(null, PURGED)).isEqualTo(Outcome.message(Level.OK, "保存 24 個月，還沒有資料"));
        assertThat(retention(NOW.minusDays(20), PURGED)).isEqualTo(Outcome.message(Level.OK, "保存 24 個月，最舊資料不到 1 個月"));
        assertThat(retention(NOW.minusMonths(5).minusDays(1), PURGED)).isEqualTo(Outcome.message(Level.OK, "保存 24 個月，最舊資料 5 個月"));
        // 台北時間寫的也一樣：月份以 UTC 算
        assertThat(CallLogRetentionCheck.outcome(24, CUTOFF, NOW.minusMonths(5).minusDays(1).withOffsetSameInstant(ZoneOffset.ofHours(8)), PURGED,
            NOW.withOffsetSameInstant(ZoneOffset.ofHours(8)))).isEqualTo(Outcome.message(Level.OK, "保存 24 個月，最舊資料 5 個月"));
    }

    @Test
    void retentionWarnsOnlyWhenTheOldestRowIsMoreThanThreeDaysPastTheCutoffAndIsNeverCritical() {
        assertThat(CallLogRetentionCheck.GRACE).isEqualTo(Duration.ofDays(3));
        assertThat(retention(CUTOFF.minusDays(1), PURGED).level()).as("清理隔天才跑也不警告").isEqualTo(Level.OK);
        assertThat(retention(CUTOFF.minusDays(3), PURGED).level()).as("剛好 3 天").isEqualTo(Level.OK);
        assertThat(retention(CUTOFF.minusDays(3).minusSeconds(1), PURGED))
            .isEqualTo(Outcome.message(Level.WARNING, "保存 24 個月，最舊資料 24 個月，超過期限 3 天還沒清掉"));
        assertThat(retention(NOW.minusYears(10), PURGED).level()).as("再久也只是警告").isEqualTo(Level.WARNING);
        assertThat(CallLogRetentionCheck.outcome(80, NOW.minusMonths(80), NOW.minusMonths(30), PURGED, NOW).level())
            .as("延長之後同一筆就不算過期").isEqualTo(Level.OK);
    }

    /** 清理超過 3 天沒有跑完一次也警告：上線頭 24 個月沒有過期的資料，清理每天失敗也要看得出來。 */
    @Test
    void retentionWarnsWhenThePurgeHasNotRunForMoreThanThreeDays() {
        assertThat(retention(null, NOW.minusDays(3)).level()).as("剛好 3 天").isEqualTo(Level.OK);
        assertThat(retention(null, NOW.minusDays(4)))
            .isEqualTo(Outcome.message(Level.WARNING, "保存 24 個月，還沒有資料，清理已經 4 天沒有跑"));
        assertThat(retention(CUTOFF.minusDays(10), NOW.minusDays(5)))
            .isEqualTo(Outcome.message(Level.WARNING, "保存 24 個月，最舊資料 24 個月，超過期限 3 天還沒清掉，清理已經 5 天沒有跑"));
    }
}
