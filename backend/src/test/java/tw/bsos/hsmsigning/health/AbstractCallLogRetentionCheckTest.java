package tw.bsos.hsmsigning.health;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;

import tw.bsos.hsmsigning.db.DbVendor;
import tw.bsos.hsmsigning.health.HealthCheck.Outcome;
import tw.bsos.hsmsigning.health.SystemHealth.Item;
import tw.bsos.hsmsigning.health.SystemHealth.Level;
import tw.bsos.hsmsigning.support.TestDb;
import tw.bsos.hsmsigning.support.TestProperties;

/**
 * 系統檢查的「呼叫紀錄的保存期限」與清理呼叫紀錄：兩種資料庫都用應用程式帳號。這個類別的服務開著排程，啟動時跑了第一次檢查
 * （清理要 5 分鐘後才第一次，測試跑完之前不會自己跑）。保存期限在這個類別裡不改，一直是初始的 24 個月。
 */
abstract class AbstractCallLogRetentionCheckTest {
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

    CallLogRetentionCheck check(Duration timeout) {
        return new CallLogRetentionCheck(db().dataSource(TestDb.APP), vendor, timeout);
    }

    OffsetDateTime cutoff() {
        return db().callLogCutoff();
    }

    static String requestId() {
        return "req_" + Long.toHexString(System.nanoTime()) + Long.toHexString(Double.doubleToLongBits(Math.random())).substring(0, 4);
    }

    @Test
    void theFirstCheckRanAtStartupAndWithoutAnyPathItChecksOnlyTheRetention() {
        SystemHealth.Result r = health.read();
        assertThat(r.checkedAt()).as("啟動時已經跑完第一次").isNotNull();
        assertThat(r.status()).isEqualTo("ok");
        assertThat(r.items()).containsExactly(new Item("call-log-retention", "呼叫紀錄的保存期限", Level.OK, Map.of("message", "保存 24 個月，還沒有資料")));
    }

    @Test
    void itSaysHowManyMonthsAreKeptAndHowOldTheOldestRowIs() throws Exception {
        db().purgeAllExpiredCallLogs();
        db().insertCallLogAt(requestId(), OffsetDateTime.now(ZoneOffset.UTC).minusMonths(5).minusDays(1));
        assertThat(check(CallLogRetentionCheck.QUERY_TIMEOUT).check()).isEqualTo(Outcome.message(Level.OK, "保存 24 個月，最舊資料 5 個月"));
    }

    @Test
    void anExpiredRowStillThereMoreThanThreeDaysAfterTheCutoffIsAWarningUntilThePurgeRuns() throws Exception {
        CallLogRetentionCheck check = check(CallLogRetentionCheck.QUERY_TIMEOUT);
        db().purgeAllExpiredCallLogs();
        db().insertCallLogAt(requestId(), cutoff().minusDays(1));
        assertThat(check.check().level()).as("清理還沒輪到").isEqualTo(Level.OK);
        db().insertCallLogAt(requestId(), cutoff().minusDays(4));
        Outcome warned = check.check();
        assertThat(warned.level()).isEqualTo(Level.WARNING);
        assertThat(warned.fields().get("message")).isEqualTo("保存 24 個月，最舊資料 24 個月，超過期限 3 天還沒清掉");

        assertThat(new CallLogPurge(db().dataSource(TestDb.APP), vendor).run()).isEqualTo(new CallLogPurge.Run(2, false));
        assertThat(check.check().level()).isEqualTo(Level.OK);
    }

    /** 後端的清理（CallLogPurge）在真的資料庫上：一批 2,000 筆，迴圈到沒有剩。 */
    @Test
    void theBackendPurgeLoopsInBatchesUntilNothingExpiredIsLeft() {
        db().purgeAllExpiredCallLogs();
        db().insertCallLogsAt("req_p" + Long.toHexString(System.nanoTime()) + "_", 4500, cutoff().minusDays(30));
        assertThat(new CallLogPurge(db().dataSource(TestDb.APP), vendor).run()).isEqualTo(new CallLogPurge.Run(4500, false));
        assertThat(db().purgeCallLog(TestDb.APP)).isEqualTo(new TestDb.Purged(0, false));
    }

    @Test
    void aQueryThatRunsPastTheTimeoutIsCriticalAndTheOtherItemsStillRun() throws Exception {
        SystemHealth own = new SystemHealth(Clock.systemUTC());
        SystemHealthChecker checker = new SystemHealthChecker(own, List.of(check(Duration.ofSeconds(1)), new DataDiskCheck(dir)),
            Clock.systemUTC(), false, Duration.ofHours(24), Duration.ofSeconds(1));
        long start = System.nanoTime();
        try (AutoCloseable held = db().holdCallLogRetention()) {
            checker.runOnce();
        }
        assertThat(Duration.ofNanos(System.nanoTime() - start)).as("逾時就放棄，不等鎖放開").isLessThan(Duration.ofSeconds(8));
        List<Item> items = own.read().items();
        assertThat(items.get(0)).isEqualTo(new Item("call-log-retention", "呼叫紀錄的保存期限", Level.CRITICAL, Map.of("message", "查不到保存期限")));
        assertThat(items.get(1).key()).isEqualTo("data-disk");
        assertThat(items.get(1).fields()).containsKey("usedPercent");
    }
}
