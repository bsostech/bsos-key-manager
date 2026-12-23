package tw.bsos.hsmsigning.health;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.SmartLifecycle;

import tw.bsos.hsmsigning.health.SystemHealth.Item;
import tw.bsos.hsmsigning.health.SystemHealth.Level;

/**
 * 每日系統檢查：撤銷清單、客戶端 CA 憑證、伺服器憑證（用 IP 連、用網域連、後台另用的）的到期日，資料磁碟用量，校時，呼叫紀錄的保存期限（哪幾項要查見 {@link SystemHealthConfig}）。
 * <p>
 * 用自己的一條執行緒（system-health），不用 Spring 共用的排程執行緒（只有一條，寄信與 HSM 檢查在上面）：某一項卡住只會拖住這裡。
 * 有逾時的只有校時（5 秒）與查保存期限（10 秒），其他項目讀本機的檔案與磁碟。出錯或逾時的那一項記為嚴重，其他項照常跑；跑完整批換進 {@link SystemHealth}。
 * <p>
 * 同一條執行緒也跑呼叫紀錄的清理（{@link CallLogPurge}）：啟動後 {@link #PURGE_FIRST_DELAY} 第一次（不算在啟動時的第一次檢查裡），之後每隔 interval 一次。
 * 清理自己接住所有的錯，不影響系統檢查的結果；兩者在同一條執行緒上輪流跑，不會同時進行。清理刪了資料、或成功跑完而
 * 「呼叫紀錄的保存期限」還是警告時，接著重跑一次系統檢查：停機很久之後過期資料或清理沒跑的警告，幾分鐘內就消失，不用等下一個間隔。
 * <p>
 * 啟動時，網頁伺服器開始接請求之前先跑完第一次（phase 比網頁伺服器早），之後每隔 interval 跑一次。第一次最多等
 * {@link #FIRST_RUN_WAIT}：一直跑不完（例如某個掛載卡住）時先開始接請求，不讓檢查拖垮整個服務，跑完才有結果。
 * 服務關閉時中斷正在跑的檢查，那一次不換結果、不記日誌。
 * <p>
 * 有警告或嚴重的項目在日誌記一筆 {@code hsm-health}，每次跑完記一行「檢查完成」摘要（格式沿用原本的主機檢查）。
 */
public class SystemHealthChecker implements SmartLifecycle {
    private static final Logger LOG = LoggerFactory.getLogger(SystemHealthChecker.class);
    static final Duration FIRST_RUN_WAIT = Duration.ofSeconds(60);
    /** 啟動後多久第一次清理呼叫紀錄：避開啟動時的第一次檢查與剛開始接請求的那段時間。 */
    static final Duration PURGE_FIRST_DELAY = Duration.ofMinutes(5);
    /** 間隔最長是逾時門檻（48 小時）的一半：跑一次失敗或晚一點也不會馬上算逾時。 */
    static final Duration MAX_INTERVAL = SystemHealth.STALE_AFTER.dividedBy(2);

    private final SystemHealth health;
    private final List<HealthCheck> checks;
    private final Clock clock;
    private final boolean schedule;
    private final Duration interval;
    private final Duration firstRunWait;
    private final Supplier<CallLogPurge.Run> purge;
    private final Duration purgeFirstDelay;

    private volatile boolean running;
    private ScheduledExecutorService executor;

    SystemHealthChecker(SystemHealth health, List<HealthCheck> checks, Clock clock, boolean schedule, Duration interval, Duration firstRunWait) {
        this(health, checks, clock, schedule, interval, firstRunWait, null, PURGE_FIRST_DELAY);
    }

    /** purge 是 null 時不清理（測試用）。 */
    SystemHealthChecker(SystemHealth health, List<HealthCheck> checks, Clock clock, boolean schedule, Duration interval, Duration firstRunWait,
                        Supplier<CallLogPurge.Run> purge, Duration purgeFirstDelay) {
        if (interval.isZero() || interval.isNegative() || interval.compareTo(MAX_INTERVAL) > 0) {
            throw new IllegalArgumentException("custody.health.interval 要大於 0、不超過 24 小時（超過 48 小時沒跑完算逾時）：" + interval);
        }
        this.health = health;
        this.checks = List.copyOf(checks);
        this.clock = clock;
        this.schedule = schedule;
        this.interval = interval;
        this.firstRunWait = firstRunWait;
        this.purge = purge;
        this.purgeFirstDelay = purgeFirstDelay;
    }

    /** 跑一次全部的項目並換上結果。排程與測試都呼叫它。執行緒被中斷（服務關閉）時直接結束，不換結果。 */
    public synchronized void runOnce() {
        List<Item> items = new ArrayList<>();
        for (HealthCheck c : checks) {
            HealthCheck.Outcome o;
            try {
                o = c.check();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                if (Thread.currentThread().isInterrupted()) return;
                LOG.warn("系統檢查的「{}」出錯，記為嚴重", c.name(), e);
                o = HealthCheck.Outcome.message(Level.CRITICAL, c.failureMessage());
            }
            if (Thread.currentThread().isInterrupted()) return;
            items.add(new Item(c.key(), c.name(), o.level(), o.fields()));
        }
        health.record(clock.instant(), items);
        for (Item i : items) {
            switch (i.level()) {
                case CRITICAL -> LOG.error("hsm-health user.crit {}：critical，{}", i.name(), SystemHealth.description(i));
                case WARNING -> LOG.warn("hsm-health user.warning {}：warning，{}", i.name(), SystemHealth.description(i));
                case OK -> { }
            }
        }
        LOG.info("hsm-health 檢查完成：{} 項，{}", items.size(), items.stream().map(i -> i.key() + "=" + i.level().code()).collect(Collectors.joining("、")));
    }

    private void tick() {
        try {
            runOnce();
        } catch (RuntimeException e) {
            LOG.error("系統檢查失敗", e);
        }
    }

    private void purgeTick() {
        // 一定要接住：scheduleWithFixedDelay 的工作丟出例外，之後的清理就不會再排
        try {
            CallLogPurge.Run r = purge.get();
            if (Thread.currentThread().isInterrupted()) return;
            if (r.deleted() > 0 || (!r.failed() && retentionNotOk())) tick();
        } catch (RuntimeException e) {
            LOG.warn("hsm-call-log user.warning 清理呼叫紀錄失敗：{}", e.toString().replace('\n', ' '));
        }
    }

    private boolean retentionNotOk() {
        return health.read().items().stream().anyMatch(i -> i.key().equals(CallLogRetentionCheck.KEY) && i.level() != Level.OK);
    }

    @Override
    public void start() {
        running = true;
        if (!schedule) return;
        executor = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("system-health").daemon().factory());
        Future<?> first = executor.submit(this::tick);
        try {
            first.get(firstRunWait.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException | ExecutionException e) {
            LOG.error("第一次系統檢查沒有在 {} 秒內跑完，先開始接請求；跑完之後才有結果", firstRunWait.toSeconds(), e instanceof ExecutionException ? e.getCause() : null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        executor.scheduleWithFixedDelay(this::tick, interval.toMillis(), interval.toMillis(), TimeUnit.MILLISECONDS);
        if (purge != null) {
            executor.scheduleWithFixedDelay(this::purgeTick, purgeFirstDelay.toMillis(), interval.toMillis(), TimeUnit.MILLISECONDS);
        }
    }

    @Override
    public void stop() {
        running = false;
        if (executor == null) return;
        executor.shutdownNow();
        try {
            executor.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        executor = null;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /** 比網頁伺服器開始接請求早：第一次檢查跑完才開始接請求。關閉時反過來，網頁伺服器停了才停。 */
    @Override
    public int getPhase() {
        return WebServerApplicationContext.START_STOP_LIFECYCLE_PHASE - 1024;
    }
}
