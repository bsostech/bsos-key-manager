package tw.bsos.hsmsigning.mail;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.server.context.WebServerGracefulShutdownLifecycle;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import tw.bsos.hsmsigning.mail.MailDeliveryStore.Claimed;
import tw.bsos.hsmsigning.mail.SmtpMailer.Outcome;

/**
 * 內建寄送通知信：寄信功能開啟時，每 {@value #POLL_SECONDS} 秒認領一批（{@value #BATCH} 封）到期的信，逐封寄出、寫回結果，
 * 一批滿了就接著認領下一批。認領是短交易，SMTP 在交易外，不占住資料庫連線；多個服務實例同時跑也不會寄同一封（認領時跳過別人鎖住的列）。
 * <p>
 * 寄送期限：信產生後 24 小時內。每封寄出前先看期限，過了直接標記失敗、不寄（寄信功能關掉一陣子再打開時，不會補寄一堆舊信）。
 * 暫時失敗依次數在 1 分、5 分、30 分、2 小時後重試，之後每 2 小時一次；下一次會超過期限就標記失敗。永久失敗（伺服器對收件人回 5xx）直接標記失敗。
 * <p>
 * 至少寄一次：寄出之後、寫回結果之前服務掛掉，認領逾期（{@link #LEASE}）後會被再寄一次。認領時次數就加 1，一直掛掉的信也會走到期限。
 * 服務關閉時寄完手上這一封就停，剩下的等認領逾期後再寄。
 */
@Component
public class MailDelivery implements SmartLifecycle {
    private static final Logger LOG = LoggerFactory.getLogger(MailDelivery.class);
    static final int POLL_SECONDS = 10;
    static final int BATCH = 10;
    static final Duration LEASE = Duration.ofMinutes(10);
    static final Duration DEADLINE = Duration.ofHours(24);
    static final List<Duration> BACKOFF = List.of(Duration.ofMinutes(1), Duration.ofMinutes(5), Duration.ofMinutes(30), Duration.ofHours(2));
    static final String EXPIRED = "逾期未寄：信產生後 24 小時內沒有寄出";

    private final MailDeliveryStore store;
    private final SmtpMailer mailer;
    private final SmtpSettings settings;
    private final Clock clock;
    private final TransactionTemplate tx;
    private final boolean schedule;

    private volatile boolean running;
    private ScheduledExecutorService executor;

    MailDelivery(MailDeliveryStore store, SmtpMailer mailer, SmtpSettings settings, Clock clock, TransactionTemplate tx,
                 @Value("${custody.mail.delivery.schedule.enabled:true}") boolean schedule) {
        this.store = store;
        this.mailer = mailer;
        this.settings = settings;
        this.clock = clock;
        this.tx = tx;
        this.schedule = schedule;
    }

    /** 寄出所有到期的信，回傳處理了幾封（寄出、重試、失敗都算）。排程與測試都呼叫它。 */
    public synchronized int deliverDue() {
        if (!settings.enabled()) return 0;
        int handled = 0;
        while (running) {
            Instant now = clock.instant();
            List<Claimed> batch = tx.execute(s -> store.claim(now, now.plus(LEASE), BATCH));
            for (Claimed c : batch) {
                if (!running) return handled;
                deliver(c);
                handled++;
            }
            if (batch.size() < BATCH) break;
        }
        return handled;
    }

    private void deliver(Claimed c) {
        Instant deadline = c.createdAt().plus(DEADLINE);
        if (!clock.instant().isBefore(deadline)) {
            store.markFailed(c, clock.instant(), EXPIRED);
            LOG.warn("通知信逾期未寄，標記失敗：{} → {}", c.messageId(), c.email());
            return;
        }
        MailDeliveryStore.Content content = store.content(c.messageId());
        Outcome o = mailer.send(c.email(), content.subject(), content.body());
        Instant now = clock.instant();
        switch (o.kind()) {
            case SENT -> store.markSent(c, now);
            case PERMANENT -> {
                store.markFailed(c, now, o.error());
                LOG.warn("通知信寄送失敗（不重試）：{} → {}：{}", c.messageId(), c.email(), o.error());
            }
            case RETRY -> {
                Instant next = now.plus(backoff(c.attempts()));
                if (next.isAfter(deadline)) {
                    store.markFailed(c, now, SmtpMailer.error(o.error() + "（已嘗試 " + c.attempts() + " 次，超過 24 小時）"));
                    LOG.warn("通知信寄送失敗，已超過 24 小時，不再重試：{} → {}：{}", c.messageId(), c.email(), o.error());
                } else {
                    store.markRetry(c, next, o.error());
                    LOG.info("通知信暫時寄送失敗，{} 重試：{} → {}：{}", next, c.messageId(), c.email(), o.error());
                }
            }
        }
    }

    /** 第 n 次（從 1 起算）失敗後等多久。 */
    static Duration backoff(int attempts) {
        return BACKOFF.get(Math.min(Math.max(attempts, 1), BACKOFF.size()) - 1);
    }

    private void tick() {
        try {
            deliverDue();
        } catch (RuntimeException e) {
            LOG.error("寄送通知信失敗", e);
        }
    }

    @Override
    public void start() {
        running = true;
        if (settings.enabled() && schedule) {
            executor = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("mail-delivery").daemon().factory());
            executor.scheduleWithFixedDelay(this::tick, POLL_SECONDS, POLL_SECONDS, TimeUnit.SECONDS);
        }
    }

    /**
     * 跟網頁伺服器的 graceful shutdown 同一個階段：同一階段的 bean 同時停，寄完手上這一封（最久 25 秒）與等進行中的請求（最久 30 秒）
     * 一起等，不會一個等完才換另一個，加起來超過容器的 stop_grace_period（40 秒）被強制結束。
     */
    @Override
    public int getPhase() {
        return WebServerGracefulShutdownLifecycle.SMART_LIFECYCLE_PHASE;
    }

    /** 關閉時：不再認領，寄完手上這一封就停。在另一條執行緒等，等完才通知 Spring，讓同一階段的網頁伺服器同時停。 */
    @Override
    public void stop(Runnable callback) {
        ScheduledExecutorService e = stopClaiming();
        if (e == null) {
            callback.run();
            return;
        }
        Thread.ofPlatform().name("mail-delivery-stop").daemon().start(() -> {
            try {
                awaitCurrent(e);
            } finally {
                callback.run();
            }
        });
    }

    @Override
    public void stop() {
        ScheduledExecutorService e = stopClaiming();
        if (e != null) awaitCurrent(e);
    }

    /** 不能 synchronized：deliverDue 寄信時一直拿著這個物件的鎖，停機會被卡住。 */
    private ScheduledExecutorService stopClaiming() {
        running = false;
        ScheduledExecutorService e = executor;
        executor = null;
        if (e != null) e.shutdown();
        return e;
    }

    private static void awaitCurrent(ScheduledExecutorService e) {
        try {
            if (!e.awaitTermination(25, TimeUnit.SECONDS)) LOG.warn("寄送通知信沒有在時限內停下，未寫回的信等認領逾期後再寄");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
