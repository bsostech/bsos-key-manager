package tw.bsos.hsmsigning.mail;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.util.Date;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

import org.eclipse.angus.mail.smtp.SMTPAddressFailedException;
import org.eclipse.angus.mail.smtp.SMTPSendFailedException;
import org.eclipse.angus.mail.smtp.SMTPSenderFailedException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import jakarta.mail.AuthenticationFailedException;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.SendFailedException;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import tw.bsos.hsmsigning.mail.SmtpSettings.Security;

/**
 * 寄一封純文字信給一個收件人，回傳結果。每封信各自連線、寄完就斷，不共用連線（量很小，錯誤也不會互相牽連）。
 * 連線、讀取、寫入各等 {@value #TIMEOUT_MS} 毫秒；一封信要走好幾個步驟，所以另外有整封的時限（預設 25 秒），
 * 到了就強制斷線、算暫時失敗，一封最久不會拖過服務關閉的時限（30 秒）。
 * <p>
 * 結果分三種：寄出；暫時失敗（之後重試）；永久失敗（不再重試）。只有伺服器對這封信或這個收件人回 5xx 才算永久失敗；
 * 認證失敗（530、534、535）與寄件人被拒是設定問題，連不上、逾時、TLS 握手失敗是環境問題，修好之後信要能寄出，所以都算暫時失敗。
 */
@Component
public class SmtpMailer {
    static final int TIMEOUT_MS = 20_000;
    /** 整封信的時限到了就從這裡斷線；所有寄送共用一條 daemon 執行緒，只做斷線這件事。 */
    private static final ScheduledExecutorService WATCHDOG =
        Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("smtp-watchdog").daemon().factory());
    private static final Set<Integer> AUTH_CODES = Set.of(530, 534, 535);
    private static final int ERROR_MAX = 500;

    public enum Kind { SENT, RETRY, PERMANENT }

    public record Outcome(Kind kind, String error) {
        static final Outcome SENT = new Outcome(Kind.SENT, null);
    }

    private final SmtpSettings settings;
    private final Clock clock;
    /** Session 的共用屬性；每次寄送另外加上這次專用的 socket 工廠（{@link SocketTracker}），所以每次建一個 Session。 */
    private final Properties properties;
    private final SSLSocketFactory tls;
    private final long totalTimeoutMs;

    SmtpMailer(SmtpSettings settings, Clock clock, @Value("${custody.mail.smtp.total-timeout-ms:25000}") long totalTimeoutMs) {
        this.settings = settings;
        this.clock = clock;
        this.totalTimeoutMs = totalTimeoutMs;
        this.properties = settings.enabled() ? properties(settings) : null;
        this.tls = settings.enabled() && settings.security() != Security.NONE ? tlsFactory(settings) : null;
    }

    /** 不會丟例外：寄出、暫時失敗或永久失敗都以 {@link Outcome} 回報，呼叫端才能照樣記錄（寄測試信的操作紀錄、寄送紀錄）。 */
    public Outcome send(String to, String subject, String body) {
        if (properties == null) return new Outcome(Kind.RETRY, "寄信功能未開啟");
        AtomicBoolean timedOut = new AtomicBoolean();
        SocketTracker sockets = new SocketTracker();
        Properties p = new Properties();
        p.putAll(properties);
        p.put("mail.smtp.socketFactory", sockets.plain());
        if (tls != null) p.put("mail.smtp.ssl.socketFactory", sockets.tls(tls));
        Session session = Session.getInstance(p);
        Transport t = null;
        ScheduledFuture<?> watchdog = null;
        try {
            MimeMessage m = message(session, to, subject, body);
            t = session.getTransport("smtp");
            watchdog = WATCHDOG.schedule(() -> {
                timedOut.set(true);
                sockets.closeAll();
            }, totalTimeoutMs, TimeUnit.MILLISECONDS);
            if (settings.username() != null) t.connect(settings.host(), settings.port(), settings.username(), settings.password());
            else t.connect();
            t.sendMessage(m, m.getAllRecipients());
            return Outcome.SENT;
        } catch (MessagingException e) {
            return timedOut.get() ? timedOutOutcome() : classify(e);
        } catch (RuntimeException e) {
            return timedOut.get() ? timedOutOutcome() : new Outcome(Kind.RETRY, error("寄送失敗：" + e));
        } finally {
            if (watchdog != null) watchdog.cancel(false);
            if (t != null) {
                try {
                    t.close();
                } catch (MessagingException ignored) {
                    // 已經寄完或已經失敗，斷線失敗不影響結果
                }
            }
        }
    }

    private Outcome timedOutOutcome() {
        return new Outcome(Kind.RETRY, error("寄送逾時：超過 " + totalTimeoutMs / 1000 + " 秒沒有寄完，已斷線"));
    }

    private MimeMessage message(Session session, String to, String subject, String body) throws MessagingException {
        String messageId = "<" + UUID.randomUUID() + "@" + domain(settings.from()) + ">";
        MimeMessage m = new MimeMessage(session) {
            @Override
            protected void updateMessageID() throws MessagingException {
                setHeader("Message-ID", messageId);
            }
        };
        m.setFrom(settings.from());
        m.setRecipient(Message.RecipientType.TO, new InternetAddress(to, true));
        m.setSubject(subject, "UTF-8");
        m.setText(body, "UTF-8");
        m.setSentDate(Date.from(clock.instant()));
        m.saveChanges();
        return m;
    }

    static Outcome classify(MessagingException e) {
        Integer code = null;
        boolean senderRejected = false;
        // 寄件人被拒時，Angus 丟的是外層 SMTPSendFailedException，SMTPSenderFailedException 在下一層：
        // 外層只是概括，先記下回應碼，繼續往下找寄件人或收件人被拒
        for (Exception x = e; x != null; x = x instanceof MessagingException me ? me.getNextException() : null) {
            if (x instanceof SMTPAddressFailedException a) {
                code = a.getReturnCode();
                break;
            }
            if (x instanceof SMTPSenderFailedException s) {
                code = s.getReturnCode();
                senderRejected = true;
                break;
            }
            if (code == null && x instanceof SMTPSendFailedException s) {
                code = s.getReturnCode();
            }
        }
        if (e instanceof AuthenticationFailedException) return new Outcome(Kind.RETRY, error("SMTP 認證失敗：" + e.getMessage()));
        if (code != null) {
            boolean permanent = code >= 500 && code < 600 && !AUTH_CODES.contains(code) && !senderRejected;
            String what = senderRejected ? "SMTP 伺服器拒絕寄件人：" : "SMTP 伺服器拒絕：";
            return new Outcome(permanent ? Kind.PERMANENT : Kind.RETRY, error(what + responseOf(e)));
        }
        IOException io = ioCause(e);
        if (io != null) {
            return new Outcome(Kind.RETRY, error("無法連線到 SMTP 伺服器：" + io.getClass().getSimpleName() + (io.getMessage() == null ? "" : "：" + io.getMessage())));
        }
        return new Outcome(Kind.RETRY, error("寄送失敗：" + e.getMessage()));
    }

    /** 伺服器的回應：SendFailedException 的訊息是概括的，細節在下一層（收件人被拒時是那一個收件人的回應）。 */
    private static String responseOf(MessagingException e) {
        String best = e.getMessage();
        for (Exception x = e; x != null; x = x instanceof MessagingException me ? me.getNextException() : null) {
            if (x instanceof SMTPAddressFailedException || (x instanceof SendFailedException && x.getMessage() != null && x.getMessage().matches("^\\d{3}.*"))) {
                best = x.getMessage();
            }
        }
        return best;
    }

    /** MessagingException 的 getCause 就是下一層（getNextException）。 */
    private static IOException ioCause(Throwable e) {
        Throwable t = e;
        for (int depth = 0; t != null && depth < 10; depth++, t = t.getCause()) {
            if (t instanceof IOException io) return io;
        }
        return null;
    }

    /** 錯誤訊息存進資料庫與操作紀錄：壓成一行、截短。 */
    static String error(String s) {
        String line = s == null ? "" : s.replaceAll("\\s+", " ").strip();
        return line.length() <= ERROR_MAX ? line : line.substring(0, ERROR_MAX - 1) + "…";
    }

    private static String domain(InternetAddress from) {
        String a = from.getAddress();
        return a.substring(a.lastIndexOf('@') + 1);
    }

    private static Properties properties(SmtpSettings s) {
        Properties p = new Properties();
        p.put("mail.smtp.host", s.host());
        p.put("mail.smtp.port", String.valueOf(s.port()));
        p.put("mail.smtp.from", s.from().getAddress());   // 信封的寄件人（MAIL FROM）
        p.put("mail.smtp.connectiontimeout", String.valueOf(TIMEOUT_MS));
        p.put("mail.smtp.timeout", String.valueOf(TIMEOUT_MS));
        p.put("mail.smtp.writetimeout", String.valueOf(TIMEOUT_MS));
        p.put("mail.smtp.auth", String.valueOf(s.username() != null));
        p.put("mail.mime.charset", "UTF-8");
        if (s.security() == Security.NONE) return p;

        if (s.security() == Security.STARTTLS) {
            p.put("mail.smtp.starttls.enable", "true");
            p.put("mail.smtp.starttls.required", "true");   // 伺服器不支援 STARTTLS 就不寄，不退回明碼
        } else {
            p.put("mail.smtp.ssl.enable", "true");
        }
        p.put("mail.smtp.ssl.protocols", "TLSv1.3 TLSv1.2");
        // Angus 預設不比對主機名稱，要明確打開；不驗證憑證時連主機名稱也不比對
        p.put("mail.smtp.ssl.checkserveridentity", String.valueOf(!s.skipVerify()));
        return p;
    }

    /**
     * TLS 的 socket 工廠（寄送時包上 {@link SocketTracker}）：預設是系統內建的 CA；有 CA 檔時多信任它；不驗證憑證時全部接受。
     * 因為一定會交自己的工廠給 Angus，mail.smtp.ssl.trust 不會生效，不驗證憑證要在這裡做。
     */
    private static SSLSocketFactory tlsFactory(SmtpSettings s) {
        if (s.skipVerify()) return trustAll();
        if (!s.caCerts().isEmpty()) return withExtraCa(s.caCerts());
        return (SSLSocketFactory) SSLSocketFactory.getDefault();
    }

    private static SSLSocketFactory trustAll() {
        try {
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, new TrustManager[] {new X509TrustManager() {
                @Override
                public void checkClientTrusted(X509Certificate[] chain, String authType) {}

                @Override
                public void checkServerTrusted(X509Certificate[] chain, String authType) {}

                @Override
                public X509Certificate[] getAcceptedIssuers() {
                    return new X509Certificate[0];
                }
            }}, null);
            return ctx.getSocketFactory();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("無法建立 TLS 連線設定", e);
        }
    }

    /** 系統內建的 CA 之外，多信任 CUSTODY_MAIL_SMTP_CA_FILE 裡的憑證（內部 CA 或自簽的 SMTP 伺服器憑證）。 */
    private static SSLSocketFactory withExtraCa(java.util.List<X509Certificate> extra) {
        try {
            KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
            ks.load(null, null);
            TrustManagerFactory system = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            system.init((KeyStore) null);
            int i = 0;
            for (var tm : system.getTrustManagers()) {
                if (tm instanceof X509TrustManager x) for (X509Certificate c : x.getAcceptedIssuers()) ks.setCertificateEntry("system-" + i++, c);
            }
            for (X509Certificate c : extra) ks.setCertificateEntry("extra-" + i++, c);
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(ks);
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, tmf.getTrustManagers(), null);
            return ctx.getSocketFactory();
        } catch (GeneralSecurityException | IOException e) {
            throw new IllegalStateException("內建寄送通知信的設定不正確：無法載入 CUSTODY_MAIL_SMTP_CA_FILE", e);
        }
    }
}
