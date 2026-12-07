package tw.bsos.hsmsigning.support;

import java.io.IOException;
import java.net.ServerSocket;

import org.springframework.test.context.DynamicPropertyRegistry;

import com.icegreen.greenmail.util.GreenMail;
import com.icegreen.greenmail.util.ServerSetup;

import jakarta.mail.internet.MimeMessage;

/**
 * 測試用的 SMTP 伺服器（GreenMail），整個 JVM 共用一個固定的埠；測試可以把它關掉，模擬 SMTP 連不上，再打開。
 * 開啟寄信的測試用 {@link #register} 指過來：不加密、不認證，寄送程式不自己跑，由測試直接呼叫。
 */
public final class TestSmtp {
    public static final int PORT = freePort();
    public static final String FROM = "簽名服務 <noreply@bank.example>";
    private static GreenMail server;

    private TestSmtp() {}

    public static void register(DynamicPropertyRegistry r) {
        r.add("custody.mail.smtp.enabled", () -> "true");
        r.add("custody.mail.smtp.host", () -> "127.0.0.1");
        r.add("custody.mail.smtp.port", () -> String.valueOf(PORT));
        r.add("custody.mail.smtp.security", () -> "none");
        r.add("custody.mail.smtp.from", () -> FROM);
        r.add("custody.mail.delivery.schedule.enabled", () -> "false");
    }

    public static synchronized void start() {
        if (server != null) return;
        server = new GreenMail(new ServerSetup(PORT, "127.0.0.1", ServerSetup.PROTOCOL_SMTP));
        server.start();
    }

    public static synchronized void stop() {
        if (server == null) return;
        server.stop();
        server = null;
    }

    public static synchronized MimeMessage[] received() {
        return server == null ? new MimeMessage[0] : server.getReceivedMessages();
    }

    public static synchronized void clear() throws Exception {
        if (server != null) server.purgeEmailFromAllMailboxes();
    }

    private static int freePort() {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
