package tw.bsos.hsmsigning.mail;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

/** 整封信的時限：SMTP 伺服器收下連線卻不回應時，到時限就斷線、算暫時失敗，不會拖過服務關閉的時限。 */
class SmtpMailerTimeoutTest {

    @Test
    void aHangingServerIsCutOffAtTheTotalTimeLimitAndRetried() throws Exception {
        List<Socket> accepted = new ArrayList<>();
        try (ServerSocket hanging = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
            Thread acceptor = Thread.ofVirtual().start(() -> {
                try {
                    while (true) {
                        Socket s = hanging.accept();   // 收下連線，永遠不回應
                        synchronized (accepted) {
                            accepted.add(s);
                        }
                    }
                } catch (Exception e) {
                    // 關掉了
                }
            });
            SmtpSettings settings = new SmtpSettings(true, "127.0.0.1", String.valueOf(hanging.getLocalPort()), "none", "", "", "noreply@bank.example", false, "");
            SmtpMailer mailer = new SmtpMailer(settings, Clock.systemUTC(), 1500);

            long started = System.nanoTime();
            SmtpMailer.Outcome o = mailer.send("someone@bank.example", "s", "b");
            Duration took = Duration.ofNanos(System.nanoTime() - started);

            assertThat(o.kind()).isEqualTo(SmtpMailer.Kind.RETRY);
            assertThat(o.error()).contains("寄送逾時", "1 秒");
            assertThat(took).isGreaterThanOrEqualTo(Duration.ofMillis(1400)).isLessThan(Duration.ofSeconds(10));
            hanging.close();
            synchronized (accepted) {
                for (Socket s : accepted) s.close();
            }
            acceptor.join(2000);
        }
    }

    @Test
    void sendingWhileOffReportsInsteadOfThrowing() {
        SmtpMailer mailer = new SmtpMailer(new SmtpSettings(false, "", "", "", "", "", "", false, ""), Clock.systemUTC(), 25_000);
        assertThat(mailer.send("someone@bank.example", "s", "b").kind()).isEqualTo(SmtpMailer.Kind.RETRY);
    }
}
