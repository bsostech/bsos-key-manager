package tw.bsos.hsmsigning.health;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;

import tw.bsos.hsmsigning.db.DbVendor;
import tw.bsos.hsmsigning.health.HealthCheck.Outcome;
import tw.bsos.hsmsigning.health.SystemHealth.Item;
import tw.bsos.hsmsigning.health.SystemHealth.Level;
import tw.bsos.hsmsigning.support.TestDb;
import tw.bsos.hsmsigning.support.TestProperties;

/** 系統檢查的「呼叫紀錄的分割」：兩種資料庫都用應用程式帳號查。這個類別的服務開著排程，啟動時跑了第一次檢查。 */
abstract class AbstractCallLogPartitionCheckTest {
    @Autowired SystemHealth health;
    @Autowired DbVendor vendor;

    @TempDir Path dir;

    abstract TestDb db();

    /** 其他設定照一般的測試，但每日系統檢查的排程打開，而且不設任何路徑（不用 compose 部署的情況）。 */
    static void properties(TestDb db, DynamicPropertyRegistry r) {
        TestProperties.adminKey(r);
        db.register(r);
        r.add("custody.health.schedule.enabled", () -> "true");
    }

    CallLogPartitionCheck check(Duration timeout) {
        return new CallLogPartitionCheck(db().dataSource(TestDb.APP), vendor, timeout);
    }

    @AfterEach
    void restorePartitions() {
        JdbcTemplate owner = new JdbcTemplate(db().dataSource(TestDb.OWNER));
        owner.queryForObject(db().isSqlServer() ? "exec custody.call_log_ensure_partitions 4" : "select custody.call_log_ensure_partitions(4)", Integer.class);
    }

    @Test
    void theFirstCheckRanAtStartupAndWithoutAnyPathItChecksOnlyThePartitions() {
        SystemHealth.Result r = health.read();
        assertThat(r.checkedAt()).as("啟動時已經跑完第一次").isNotNull();
        assertThat(r.status()).isEqualTo("ok");
        assertThat(r.items()).containsExactly(new Item("call-log-partitions", "呼叫紀錄的分割", Level.OK, Map.of("message", "已預建到 4 個月後")));
    }

    static void assertAhead(Outcome o, Level level, int months) {
        assertThat(o).isEqualTo(new Outcome(level, Map.of("message", "已預建到 " + months + " 個月後")));
    }

    @Test
    void countsTheMonthsAfterThisOneThatHaveTheirOwnPartition() throws Exception {
        CallLogPartitionCheck check = check(CallLogPartitionCheck.QUERY_TIMEOUT);
        assertAhead(check.check(), Level.OK, 4);

        db().dropFuturePartitionsFrom(3);
        assertAhead(check.check(), Level.OK, 2);
        db().dropFuturePartitionsFrom(2);
        assertAhead(check.check(), Level.WARNING, 1);
        db().dropFuturePartitionsFrom(1);
        // 下個月沒有分割：PostgreSQL 月初會寫不進呼叫紀錄，SQL Server 寫得進去（最右邊不設限的分割），最高只算警告
        assertAhead(check.check(), vendor == DbVendor.POSTGRESQL ? Level.CRITICAL : Level.WARNING, 0);
    }

    @Test
    void aQueryThatRunsPastTheTimeoutIsCriticalAndTheOtherItemsStillRun() throws Exception {
        SystemHealth own = new SystemHealth(Clock.systemUTC());
        SystemHealthChecker checker = new SystemHealthChecker(own, List.of(check(Duration.ofSeconds(1)), new DataDiskCheck(dir)),
            Clock.systemUTC(), false, Duration.ofHours(24), Duration.ofSeconds(1));
        long start = System.nanoTime();
        try (AutoCloseable held = db().holdCallLogPartitionMetadata()) {
            checker.runOnce();
        }
        assertThat(Duration.ofNanos(System.nanoTime() - start)).as("逾時就放棄，不等鎖放開").isLessThan(Duration.ofSeconds(8));
        List<Item> items = own.read().items();
        assertThat(items.get(0)).isEqualTo(new Item("call-log-partitions", "呼叫紀錄的分割", Level.CRITICAL, Map.of("message", "查不到分割")));
        assertThat(items.get(1).key()).isEqualTo("data-disk");
        assertThat(items.get(1).fields()).containsKey("usedPercent");
    }
}
