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

    @Test
    void retentionSaysHowManyMonthsAreKeptAndHowOldTheOldestRowIs() {
        OffsetDateTime now = OffsetDateTime.parse("2026-12-23T04:00:00Z");
        assertThat(CallLogRetentionCheck.outcome(24, null, now)).isEqualTo(Outcome.message(Level.OK, "保存 24 個月，還沒有資料"));
        assertThat(CallLogRetentionCheck.outcome(24, now.minusDays(20), now)).isEqualTo(Outcome.message(Level.OK, "保存 24 個月，最舊資料不到 1 個月"));
        assertThat(CallLogRetentionCheck.outcome(24, now.minusMonths(5).minusDays(1), now)).isEqualTo(Outcome.message(Level.OK, "保存 24 個月，最舊資料 5 個月"));
        // 台北時間寫的也一樣：月份以 UTC 算
        assertThat(CallLogRetentionCheck.outcome(24, now.minusMonths(5).minusDays(1).withOffsetSameInstant(ZoneOffset.ofHours(8)), now.withOffsetSameInstant(ZoneOffset.ofHours(8))))
            .isEqualTo(Outcome.message(Level.OK, "保存 24 個月，最舊資料 5 個月"));
    }

    @Test
    void retentionWarnsOnlyWhenTheOldestRowIsMoreThanThreeDaysPastTheCutoffAndIsNeverCritical() {
        OffsetDateTime now = OffsetDateTime.parse("2026-12-23T04:00:00Z");
        OffsetDateTime cutoff = now.minusMonths(24);
        assertThat(CallLogRetentionCheck.outcome(24, cutoff.minusDays(1), now).level()).as("清理隔天才跑也不警告").isEqualTo(Level.OK);
        assertThat(CallLogRetentionCheck.outcome(24, cutoff.minusDays(3), now).level()).as("剛好 3 天").isEqualTo(Level.OK);
        assertThat(CallLogRetentionCheck.outcome(24, cutoff.minusDays(3).minusSeconds(1), now))
            .isEqualTo(Outcome.message(Level.WARNING, "保存 24 個月，最舊資料 24 個月，超過期限 3 天還沒清掉"));
        assertThat(CallLogRetentionCheck.outcome(24, now.minusYears(10), now).level()).as("再久也只是警告").isEqualTo(Level.WARNING);
        assertThat(CallLogRetentionCheck.outcome(80, now.minusMonths(30), now).level()).as("延長之後同一筆就不算過期").isEqualTo(Level.OK);
    }
}
