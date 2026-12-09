package tw.bsos.hsmsigning.mail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.boot.web.server.context.WebServerGracefulShutdownLifecycle;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import tw.bsos.hsmsigning.mail.MailDeliveryStore.Claimed;
import tw.bsos.hsmsigning.mail.SmtpMailer.Kind;

/** 停機時寄信與網頁伺服器的 graceful shutdown 同時等，不是一個等完才換另一個。 */
class MailDeliveryShutdownTest {

    /** 一封寄到一半卡住的信：send 進來後等 release 才回。 */
    static final class StuckDelivery {
        final CountDownLatch sending = new CountDownLatch(1), release = new CountDownLatch(1);
        final MailDelivery delivery;

        StuckDelivery() {
            MailDeliveryStore store = mock(MailDeliveryStore.class);
            when(store.claim(any(), any(), anyInt())).thenReturn(List.of(new Claimed("m1", "a@bank.example", 1, Instant.now())), List.of());
            when(store.content("m1")).thenReturn(new MailDeliveryStore.Content("s", "b"));
            SmtpMailer mailer = mock(SmtpMailer.class);
            when(mailer.send(anyString(), anyString(), anyString())).thenAnswer(i -> {
                sending.countDown();
                release.await(20, TimeUnit.SECONDS);
                return new SmtpMailer.Outcome(Kind.SENT, null);
            });
            SmtpSettings settings = new SmtpSettings(true, "smtp.bank.example", "", "starttls", "", "", "noreply@bank.example", false, "");
            TransactionTemplate tx = mock(TransactionTemplate.class);
            when(tx.execute(any())).thenAnswer(i -> i.<TransactionCallback<?>>getArgument(0).doInTransaction(null));
            delivery = new MailDelivery(store, mailer, settings, Clock.systemUTC(), tx, true);
        }
    }

    @Test
    void stopsInTheSamePhaseAsTheWebServersGracefulShutdown() {
        assertThat(new StuckDelivery().delivery.getPhase()).isEqualTo(WebServerGracefulShutdownLifecycle.SMART_LIFECYCLE_PHASE);
    }

    @Test
    void stopWithACallbackReturnsAtOnceAndCallsBackWhenTheEmailInHandIsDone() throws Exception {
        StuckDelivery s = new StuckDelivery();
        s.delivery.start();
        assertThat(s.sending.await(MailDelivery.POLL_SECONDS + 5, TimeUnit.SECONDS)).as("排程開始寄信").isTrue();

        CountDownLatch stopped = new CountDownLatch(1);
        long t0 = System.nanoTime();
        s.delivery.stop(stopped::countDown);
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)).as("stop 不擋住呼叫的執行緒").isLessThan(1000);
        assertThat(s.delivery.isRunning()).isFalse();
        assertThat(stopped.await(300, TimeUnit.MILLISECONDS)).as("手上的信還沒寄完，還沒停好").isFalse();

        s.release.countDown();
        assertThat(stopped.await(5, TimeUnit.SECONDS)).as("寄完就通知停好").isTrue();
    }

    /** 用 Spring 的停機流程：同一階段的另一個 bean（代表網頁伺服器在等進行中的請求）跟寄信同時在等。 */
    @Test
    void springWaitsForBothAtTheSameTime() throws Exception {
        StuckDelivery s = new StuckDelivery();
        CountDownLatch webStopping = new CountDownLatch(1);
        SmartLifecycle web = new SmartLifecycle() {
            volatile boolean running;

            @Override public void start() { running = true; }
            @Override public void stop() { running = false; }
            @Override public boolean isRunning() { return running; }
            @Override public int getPhase() { return WebServerGracefulShutdownLifecycle.SMART_LIFECYCLE_PHASE; }

            @Override
            public void stop(Runnable callback) {
                running = false;
                webStopping.countDown();
                callback.run();
            }
        };
        GenericApplicationContext context = new GenericApplicationContext();
        context.registerBean("mailDelivery", MailDelivery.class, () -> s.delivery);
        context.registerBean("web", SmartLifecycle.class, () -> web);
        context.refresh();
        assertThat(s.sending.await(MailDelivery.POLL_SECONDS + 5, TimeUnit.SECONDS)).as("排程開始寄信").isTrue();

        Thread stopper = Thread.ofVirtual().start(context::stop);
        assertThat(webStopping.await(5, TimeUnit.SECONDS)).as("寄信還卡著，網頁伺服器已經開始停").isTrue();
        assertThat(stopper.isAlive()).as("還在等手上的信").isTrue();

        s.release.countDown();
        stopper.join(10_000);
        assertThat(stopper.isAlive()).isFalse();
        context.close();
    }
}
