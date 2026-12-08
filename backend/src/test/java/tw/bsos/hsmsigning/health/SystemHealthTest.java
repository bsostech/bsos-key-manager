package tw.bsos.hsmsigning.health;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import tw.bsos.hsmsigning.db.DbVendor;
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
        Item partitions = new Item("call-log-partitions", "呼叫紀錄的分割", Level.OK, Map.of("message", "已預建到 4 個月後"));
        assertThat(SystemHealth.detail(partitions)).isEqualTo("：已預建到 4 個月後");
        assertThat(SystemHealth.description(partitions)).isEqualTo("已預建到 4 個月後");
        assertThat(SystemHealth.detail(new Item("data-disk", "資料磁碟", Level.WARNING, Map.of("usedPercent", 83)))).isEqualTo("用量 83%");
        assertThat(SystemHealth.detail(new Item("time-sync", "校時", Level.WARNING, Map.of("offsetSeconds", 1.5)))).isEqualTo("時間偏差 1.5 秒");
        assertThat(SystemHealth.detail(new Item("time-sync", "校時", Level.OK, Map.of("offsetSeconds", 0.0)))).isEqualTo("時間偏差 0 秒");
    }

    @Test
    void partitionsOnPostgresqlAreCriticalWithoutNextMonthButOnSqlServerAtMostAWarning() {
        assertThat(CallLogPartitionCheck.level(DbVendor.POSTGRESQL, 0)).isEqualTo(Level.CRITICAL);
        assertThat(CallLogPartitionCheck.level(DbVendor.POSTGRESQL, 1)).isEqualTo(Level.WARNING);
        assertThat(CallLogPartitionCheck.level(DbVendor.POSTGRESQL, 2)).isEqualTo(Level.OK);
        assertThat(CallLogPartitionCheck.level(DbVendor.POSTGRESQL, 4)).isEqualTo(Level.OK);
        assertThat(CallLogPartitionCheck.level(DbVendor.SQLSERVER, 0)).isEqualTo(Level.WARNING);
        assertThat(CallLogPartitionCheck.level(DbVendor.SQLSERVER, 1)).isEqualTo(Level.WARNING);
        assertThat(CallLogPartitionCheck.level(DbVendor.SQLSERVER, 2)).isEqualTo(Level.OK);
    }
}
