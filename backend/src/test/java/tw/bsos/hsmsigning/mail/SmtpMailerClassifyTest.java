package tw.bsos.hsmsigning.mail;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.time.Duration;

import javax.net.ssl.SSLHandshakeException;

import org.eclipse.angus.mail.smtp.SMTPAddressFailedException;
import org.eclipse.angus.mail.smtp.SMTPSendFailedException;
import org.eclipse.angus.mail.smtp.SMTPSenderFailedException;
import org.junit.jupiter.api.Test;

import jakarta.mail.Address;
import jakarta.mail.AuthenticationFailedException;
import jakarta.mail.MessagingException;
import jakarta.mail.SendFailedException;
import jakarta.mail.internet.InternetAddress;
import tw.bsos.hsmsigning.mail.SmtpMailer.Kind;

class SmtpMailerClassifyTest {

    static InternetAddress to() throws Exception {
        return new InternetAddress("someone@bank.example");
    }

    /** Angus 回報收件人被拒的形狀：外層 SendFailedException，下一層是那個收件人的 SMTPAddressFailedException。 */
    static SendFailedException recipientRejected(int code, String response) throws Exception {
        SMTPAddressFailedException a = new SMTPAddressFailedException(to(), "RCPT TO:<someone@bank.example>", code, response);
        return new SendFailedException("Invalid Addresses", a, new Address[0], new Address[0], new Address[] {to()});
    }

    @Test
    void recipientRejectedWith5xxIsPermanent() throws Exception {
        SmtpMailer.Outcome o = SmtpMailer.classify(recipientRejected(550, "550 5.1.1 User unknown"));
        assertThat(o.kind()).isEqualTo(Kind.PERMANENT);
        assertThat(o.error()).contains("550 5.1.1 User unknown");
    }

    @Test
    void recipientRejectedWith4xxIsRetried() throws Exception {
        assertThat(SmtpMailer.classify(recipientRejected(450, "450 4.2.1 Mailbox busy")).kind()).isEqualTo(Kind.RETRY);
    }

    @Test
    void messageRejectedWith5xxIsPermanentButAuthenticationCodesAreRetried() {
        assertThat(SmtpMailer.classify(new SMTPSendFailedException("DATA", 554, "554 5.6.0 Message rejected", null, null, null, null)).kind())
            .isEqualTo(Kind.PERMANENT);
        for (int code : new int[] {530, 534, 535}) {
            assertThat(SmtpMailer.classify(new SMTPSendFailedException("MAIL FROM", code, code + " 5.7.0 Authentication required", null, null, null, null)).kind())
                .as("認證問題修好後信要能寄出：" + code).isEqualTo(Kind.RETRY);
        }
    }

    /** Angus 回報寄件人被拒的形狀：外層 SMTPSendFailedException，下一層才是 SMTPSenderFailedException。 */
    @Test
    void senderRejectedIsAConfigurationProblemAndIsRetried() throws Exception {
        SMTPSenderFailedException sender = new SMTPSenderFailedException(new InternetAddress("noreply@bank.example"), "MAIL FROM", 550, "550 5.7.1 Sender not allowed");
        SMTPSendFailedException e = new SMTPSendFailedException("MAIL FROM", 550, "550 5.7.1 Sender not allowed", sender, null, null, null);
        SmtpMailer.Outcome o = SmtpMailer.classify(e);
        assertThat(o.kind()).isEqualTo(Kind.RETRY);
        assertThat(o.error()).contains("寄件人", "550 5.7.1 Sender not allowed");
    }

    @Test
    void authenticationFailureIsRetried() {
        SmtpMailer.Outcome o = SmtpMailer.classify(new AuthenticationFailedException("535 5.7.8 Authentication credentials invalid"));
        assertThat(o.kind()).isEqualTo(Kind.RETRY);
        assertThat(o.error()).contains("認證失敗");
    }

    @Test
    void connectionProblemsAreRetried() {
        for (Exception cause : new Exception[] {new ConnectException("Connection refused"), new SocketTimeoutException("Read timed out"), new SSLHandshakeException("PKIX path building failed")}) {
            SmtpMailer.Outcome o = SmtpMailer.classify(new MessagingException("Could not connect to SMTP host: smtp.bank.example, port: 587", cause));
            assertThat(o.kind()).isEqualTo(Kind.RETRY);
            assertThat(o.error()).contains("無法連線", cause.getClass().getSimpleName());
        }
    }

    @Test
    void errorsAreOneLineAndCapped() {
        assertThat(SmtpMailer.error("a\r\n  b")).isEqualTo("a b");
        assertThat(SmtpMailer.error("x".repeat(600))).hasSize(500).endsWith("…");
    }

    @Test
    void backoffIsOneFiveThirtyMinutesThenEveryTwoHours() {
        assertThat(MailDelivery.backoff(1)).isEqualTo(Duration.ofMinutes(1));
        assertThat(MailDelivery.backoff(2)).isEqualTo(Duration.ofMinutes(5));
        assertThat(MailDelivery.backoff(3)).isEqualTo(Duration.ofMinutes(30));
        assertThat(MailDelivery.backoff(4)).isEqualTo(Duration.ofHours(2));
        assertThat(MailDelivery.backoff(9)).isEqualTo(Duration.ofHours(2));
    }
}
