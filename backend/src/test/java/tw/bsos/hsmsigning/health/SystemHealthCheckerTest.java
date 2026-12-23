package tw.bsos.hsmsigning.health;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import tw.bsos.hsmsigning.health.HealthCheck.Outcome;
import tw.bsos.hsmsigning.health.SystemHealth.Item;
import tw.bsos.hsmsigning.health.SystemHealth.Level;

@ExtendWith(OutputCaptureExtension.class)
class SystemHealthCheckerTest {
    static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-08T04:00:00Z"), ZoneOffset.UTC);

    /** 測試用的一項：回固定的結果，或丟出例外。 */
    record Fixed(String key, String name, String failureMessage, Outcome outcome, Exception error) implements HealthCheck {
        static Fixed ok(String key) {
            return new Fixed(key, key, "失敗", new Outcome(Level.OK, Map.of()), null);
        }

        @Override
        public Outcome check() throws Exception {
            if (error != null) throw error;
            return outcome;
        }
    }

    /** 測試用的一項：每次都呼叫 body，可以卡住、數次數。 */
    record Probe(String key, Body body) implements HealthCheck {
        interface Body {
            Outcome run() throws Exception;
        }

        @Override
        public String name() {
            return "資料磁碟";
        }

        @Override
        public String failureMessage() {
            return "讀不出用量";
        }

        @Override
        public Outcome check() throws Exception {
            return body.run();
        }
    }

    SystemHealthChecker checker(SystemHealth health, boolean schedule, Duration interval, Duration firstRunWait, HealthCheck... checks) {
        return new SystemHealthChecker(health, List.of(checks), CLOCK, schedule, interval, firstRunWait);
    }

    @Test
    void anItemThatFailsIsCriticalWithItsOwnMessageAndTheOthersStillRun(CapturedOutput out) {
        SystemHealth health = new SystemHealth(CLOCK);
        checker(health, false, Duration.ofHours(24), Duration.ofSeconds(1),
            new Fixed("call-log-retention", "呼叫紀錄的保存期限", "查不到保存期限", null, new IllegalStateException("連不上資料庫")),
            new Fixed("data-disk", "資料磁碟", "讀不出用量", new Outcome(Level.WARNING, Map.of("usedPercent", 83)), null),
            Fixed.ok("server-ip")).runOnce();

        SystemHealth.Result r = health.read();
        assertThat(r.status()).isEqualTo("critical");
        assertThat(r.checkedAt()).isEqualTo(CLOCK.instant());
        assertThat(r.items()).extracting(Item::key).containsExactly("call-log-retention", "data-disk", "server-ip");
        assertThat(r.items().get(0)).isEqualTo(new Item("call-log-retention", "呼叫紀錄的保存期限", Level.CRITICAL, Map.of("message", "查不到保存期限")));
        assertThat(r.items().get(1)).isEqualTo(new Item("data-disk", "資料磁碟", Level.WARNING, Map.of("usedPercent", 83)));
        // 日誌的開頭沿用原本主機檢查的格式，說明與後台、通知信相同
        assertThat(out.getOut())
            .contains("hsm-health user.crit 呼叫紀錄的保存期限：critical，查不到保存期限")
            .contains("hsm-health user.warning 資料磁碟：warning，用量 83%")
            .contains("hsm-health 檢查完成：3 項，call-log-retention=critical、data-disk=warning、server-ip=ok")
            .doesNotContain("hsm-health user.warning server-ip");
    }

    @Test
    void theFirstRunFinishesBeforeStartReturnsAndBeforeTheWebServerTakesRequests() {
        SystemHealth health = new SystemHealth(CLOCK);
        SystemHealthChecker c = checker(health, true, Duration.ofHours(24), Duration.ofSeconds(10), Fixed.ok("server-ip"));
        try {
            c.start();
            assertThat(health.read().checkedAt()).as("start 回來時第一次已經跑完").isEqualTo(CLOCK.instant());
        } finally {
            c.stop();
        }
        assertThat(c.getPhase()).as("比網頁伺服器開始接請求早啟動").isLessThan(WebServerApplicationContext.START_STOP_LIFECYCLE_PHASE);
    }

    @Test
    void afterTheFirstRunItKeepsRunningEveryInterval() throws Exception {
        AtomicInteger runs = new AtomicInteger();
        CountDownLatch twice = new CountDownLatch(2);
        SystemHealthChecker c = checker(new SystemHealth(CLOCK), true, Duration.ofMillis(100), Duration.ofSeconds(1), new Probe("data-disk", () -> {
            runs.incrementAndGet();
            twice.countDown();
            return new Outcome(Level.OK, Map.of("usedPercent", 41));
        }));
        try {
            c.start();
            assertThat(twice.await(3, TimeUnit.SECONDS)).as("至少跑了兩次").isTrue();
        } finally {
            c.stop();
        }
        assertThat(runs.get()).isGreaterThanOrEqualTo(2);
    }

    @Test
    void theIntervalIsPositiveAndAtMostADaySoOneMissedRunIsNotYetStale() {
        SystemHealth health = new SystemHealth(CLOCK);
        assertThat(SystemHealthChecker.MAX_INTERVAL).isEqualTo(Duration.ofHours(24));
        for (Duration bad : List.of(Duration.ZERO, Duration.ofSeconds(-1), Duration.ofHours(24).plusSeconds(1))) {
            assertThatThrownBy(() -> new SystemHealthChecker(health, List.of(), CLOCK, true, bad, Duration.ofSeconds(1)))
                .as(bad.toString()).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("custody.health.interval");
        }
        new SystemHealthChecker(health, List.of(), CLOCK, true, Duration.ofHours(24), Duration.ofSeconds(1));
        new SystemHealthChecker(health, List.of(), CLOCK, true, Duration.ofSeconds(20), Duration.ofSeconds(1));
    }

    @Test
    void withTheScheduleOffNothingRunsAndThereIsNoResultYet() {
        SystemHealth health = new SystemHealth(CLOCK);
        SystemHealthChecker c = checker(health, false, Duration.ofHours(24), Duration.ofSeconds(1), Fixed.ok("server-ip"));
        c.start();
        c.stop();
        assertThat(health.read()).isEqualTo(new SystemHealth.Result("stale", null, List.of()));
    }

    /**
     * 卡住的一項只卡住系統檢查自己的執行緒：Spring 共用的排程（寄信、HSM 檢查都在上面，只有一條執行緒）照常跑，
     * 啟動最多等 firstRunWait 就繼續；放開之後結果照樣換上。
     */
    @Test
    void aStuckItemHoldsUpOnlyItsOwnThread() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<String> ranOn = new AtomicReference<>();
        Probe blocking = new Probe("data-disk", () -> {
            ranOn.set(Thread.currentThread().getName());
            release.await();
            return new Outcome(Level.OK, Map.of("usedPercent", 41));
        });
        ThreadPoolTaskScheduler shared = new ThreadPoolTaskScheduler();   // 跟 Spring 預設的排程一樣只有一條執行緒
        shared.setPoolSize(1);
        shared.initialize();
        SystemHealth health = new SystemHealth(CLOCK);
        SystemHealthChecker c = checker(health, true, Duration.ofHours(24), Duration.ofMillis(300), blocking);
        try {
            long start = System.nanoTime();
            c.start();
            assertThat(Duration.ofNanos(System.nanoTime() - start)).as("啟動只等 firstRunWait").isLessThan(Duration.ofSeconds(3));
            assertThat(ranOn.get()).isEqualTo("system-health");
            assertThat(health.read().checkedAt()).as("還沒跑完").isNull();

            CountDownLatch mailJob = new CountDownLatch(1);
            shared.schedule(mailJob::countDown, Instant.now());
            assertThat(mailJob.await(2, TimeUnit.SECONDS)).as("共用排程沒有被卡住").isTrue();

            release.countDown();
            for (int i = 0; i < 50 && health.read().checkedAt() == null; i++) Thread.sleep(50);
            assertThat(health.read().items()).extracting(Item::level).containsExactly(Level.OK);
        } finally {
            release.countDown();
            c.stop();
            shared.shutdown();
        }
    }

    /** 服務關閉時中斷正在跑的一項：這一次不換結果，也不記成嚴重。 */
    @Test
    void stoppingWhileAnItemRunsRecordsAndLogsNothing(CapturedOutput out) throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        Probe blocking = new Probe("data-disk", () -> {
            entered.countDown();
            new CountDownLatch(1).await();   // 等到被中斷
            return new Outcome(Level.OK, Map.of());
        });
        SystemHealth health = new SystemHealth(CLOCK);
        SystemHealthChecker c = checker(health, true, Duration.ofHours(24), Duration.ofMillis(100), blocking, Fixed.ok("server-ip"));
        c.start();
        assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
        c.stop();
        assertThat(health.read().checkedAt()).isNull();
        assertThat(out.getOut()).doesNotContain("hsm-health").doesNotContain("出錯");
    }

    /**
     * 呼叫紀錄的清理排在同一條執行緒上：啟動時的第一次檢查不清理，過了 purgeFirstDelay 才第一次，之後每隔 interval 一次。
     * 清理丟出例外只記一行 hsm-call-log，系統檢查照樣跑、結果照樣換上，下一次清理照樣排。
     */
    @Test
    void thePurgeRunsOnTheSameThreadAfterItsFirstDelayAndItsErrorsDoNotTouchTheChecks(CapturedOutput out) throws Exception {
        AtomicInteger purges = new AtomicInteger();
        AtomicReference<String> purgeThread = new AtomicReference<>();
        CountDownLatch threePurges = new CountDownLatch(3);
        AtomicInteger checks = new AtomicInteger();
        Supplier<CallLogPurge.Run> purge = () -> {
            purgeThread.set(Thread.currentThread().getName());
            purges.incrementAndGet();
            threePurges.countDown();
            throw new IllegalStateException("連不上資料庫");
        };
        SystemHealth health = new SystemHealth(CLOCK);
        SystemHealthChecker c = new SystemHealthChecker(health, List.of(new Probe("data-disk", () -> {
            checks.incrementAndGet();
            return new Outcome(Level.OK, Map.of("usedPercent", 41));
        })), CLOCK, true, Duration.ofMillis(200), Duration.ofSeconds(1), purge, Duration.ofSeconds(2));
        try {
            c.start();
            assertThat(health.read().checkedAt()).as("啟動時的第一次檢查跑完了").isEqualTo(CLOCK.instant());
            assertThat(purges.get()).as("第一次檢查不清理").isZero();
            Thread.sleep(500);
            assertThat(purges.get()).as("還沒到第一次清理的時間").isZero();
            assertThat(threePurges.await(8, TimeUnit.SECONDS)).as("之後每隔 interval 清理一次").isTrue();
            int checksSoFar = checks.get();
            for (int i = 0; i < 40 && checks.get() <= checksSoFar; i++) Thread.sleep(50);
            assertThat(checks.get()).as("清理出錯之後系統檢查照常跑").isGreaterThan(checksSoFar);
        } finally {
            c.stop();
        }
        assertThat(purgeThread.get()).isEqualTo("system-health");
        assertThat(health.read().items()).extracting(Item::level).containsExactly(Level.OK);
        assertThat(out.getOut()).contains("hsm-call-log user.warning 清理呼叫紀錄失敗：java.lang.IllegalStateException: 連不上資料庫")
            .doesNotContain("hsm-health user.crit");
        assertThat(SystemHealthChecker.PURGE_FIRST_DELAY).isEqualTo(Duration.ofMinutes(5));
    }

    /** 清理刪了資料、或成功跑完而保存期限那一項還是警告時，接著重跑一次系統檢查；沒刪到、保存期限也正常就不重跑。 */
    @Test
    void theChecksRunAgainRightAfterAPurgeThatDeletedRowsOrWhileTheRetentionWarns() throws Exception {
        for (var c : List.of(
                new Object[] {new CallLogPurge.Run(5, false), Level.OK, true},
                new Object[] {new CallLogPurge.Run(0, false), Level.WARNING, true},
                new Object[] {new CallLogPurge.Run(0, true), Level.WARNING, false},
                new Object[] {new CallLogPurge.Run(0, false), Level.OK, false})) {
            CallLogPurge.Run run = (CallLogPurge.Run) c[0];
            Level retention = (Level) c[1];
            boolean again = (boolean) c[2];
            AtomicInteger checks = new AtomicInteger();
            CountDownLatch purged = new CountDownLatch(1);
            SystemHealthChecker checker = new SystemHealthChecker(new SystemHealth(CLOCK), List.of(new Probe(CallLogRetentionCheck.KEY, () -> {
                checks.incrementAndGet();
                return new Outcome(retention, Map.of());
            })), CLOCK, true, Duration.ofHours(24), Duration.ofSeconds(1), () -> {
                purged.countDown();
                return run;
            }, Duration.ofMillis(100));
            try {
                checker.start();
                assertThat(checks.get()).isEqualTo(1);
                assertThat(purged.await(3, TimeUnit.SECONDS)).isTrue();
                Thread.sleep(300);
            } finally {
                checker.stop();
            }
            assertThat(checks.get()).as(run + "、保存期限 " + retention).isEqualTo(again ? 2 : 1);
        }
    }

    @Test
    void withTheScheduleOffThePurgeNeverRuns() throws Exception {
        AtomicInteger purges = new AtomicInteger();
        SystemHealthChecker c = new SystemHealthChecker(new SystemHealth(CLOCK), List.of(Fixed.ok("server-ip")), CLOCK, false,
            Duration.ofMillis(100), Duration.ofSeconds(1), () -> {
                purges.incrementAndGet();
                return new CallLogPurge.Run(0, false);
            }, Duration.ofMillis(10));
        c.start();
        Thread.sleep(300);
        c.stop();
        assertThat(purges.get()).isZero();
    }
}
