package tw.bsos.hsmsigning.mail;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.ServerSocket;
import java.time.Clock;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.icegreen.greenmail.util.GreenMail;
import com.icegreen.greenmail.util.ServerSetup;

/**
 * 加密連線（寄送時一定透過 {@link SocketTracker} 的 socket 工廠）：TLS 寄得出去、STARTTLS 不退回明碼；
 * GreenMail 用自簽憑證，所以預設（只信任系統內建的 CA）會在握手時失敗、算暫時失敗，設了不驗證憑證才寄得出去。
 */
class SmtpMailerTlsTest {
    private GreenMail server;

    @AfterEach
    void stop() {
        if (server != null) server.stop();
    }

    private int start(String protocol) throws Exception {
        int port;
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        server = new GreenMail(new ServerSetup(port, "127.0.0.1", protocol));
        server.start();
        return port;
    }

    private static SmtpMailer mailer(int port, String security, boolean skipVerify) {
        return new SmtpMailer(new SmtpSettings(true, "127.0.0.1", String.valueOf(port), security, "", "", "noreply@bank.example", skipVerify, ""), Clock.systemUTC(), 25_000);
    }

    @Test
    void implicitTlsDeliversWhenVerificationIsSkipped() throws Exception {
        int port = start(ServerSetup.PROTOCOL_SMTPS);
        assertThat(mailer(port, "tls", true).send("someone@bank.example", "主旨", "內文").kind()).isEqualTo(SmtpMailer.Kind.SENT);
        assertThat(server.getReceivedMessages()).hasSize(1);
    }

    /** GreenMail 的 SMTP 不提供 STARTTLS（STARTTLS 疊在自己 socket 上的寄法，以真的 Gmail 驗證過）：要求 STARTTLS 時不退回明碼。 */
    @Test
    void startTlsIsRequiredAndNeverFallsBackToPlainText() throws Exception {
        int port = start(ServerSetup.PROTOCOL_SMTP);
        SmtpMailer.Outcome o = mailer(port, "starttls", true).send("someone@bank.example", "主旨", "內文");
        assertThat(o.kind()).isEqualTo(SmtpMailer.Kind.RETRY);
        assertThat(o.error()).contains("STARTTLS");
        assertThat(server.getReceivedMessages()).isEmpty();
    }

    @Test
    void anUntrustedCertificateIsRejectedAndRetried() throws Exception {
        int port = start(ServerSetup.PROTOCOL_SMTPS);
        SmtpMailer.Outcome o = mailer(port, "tls", false).send("someone@bank.example", "主旨", "內文");
        assertThat(o.kind()).isEqualTo(SmtpMailer.Kind.RETRY);
        assertThat(server.getReceivedMessages()).isEmpty();
    }
}
