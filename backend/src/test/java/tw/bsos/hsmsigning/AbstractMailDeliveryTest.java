package tw.bsos.hsmsigning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.bouncycastle.jcajce.provider.digest.Keccak;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MvcResult;

import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import jakarta.servlet.http.Cookie;
import tools.jackson.databind.JsonNode;
import tw.bsos.hsmsigning.hsm.FakeHsm;
import tw.bsos.hsmsigning.hsm.Secp256k1;
import tw.bsos.hsmsigning.mail.MailDelivery;
import tw.bsos.hsmsigning.mail.MailDeliveryHealth;
import tw.bsos.hsmsigning.mail.MailDeliveryStore;
import tw.bsos.hsmsigning.mail.MailDeliveryStore.Claimed;
import tw.bsos.hsmsigning.mail.MailService;
import tw.bsos.hsmsigning.mail.MailType;
import tw.bsos.hsmsigning.support.TestDb;
import tw.bsos.hsmsigning.support.TestSmtp;

/** 內建寄送通知信：寄信功能開啟（TestSmtp），寄送程式由測試直接呼叫。兩種資料庫各跑一次。 */
abstract class AbstractMailDeliveryTest extends AdminTestBase {
    static final String A = "ops-a@bank.example", B = "ops-b@bank.example";

    @Autowired MailService mail;
    @Autowired MailDelivery delivery;
    @Autowired MailDeliveryStore deliveryStore;
    @Autowired FakeHsm hsm;
    @Autowired MailDeliveryHealth deliveryHealth;

    @BeforeEach
    void smtpUp() throws Exception {
        TestSmtp.start();
        TestSmtp.clear();
        hsm.down = false;
        owner().update("delete from custody.mail_delivery");
        setRecipients("hsm-health", A, B);
    }

    @AfterEach
    void cleanRecipients() {
        TestSmtp.start();
        app().update("delete from custody.mail_notification_recipient");
    }

    JdbcTemplate owner() {
        return new JdbcTemplate(db().dataSource(TestDb.OWNER));
    }

    void setRecipients(String type, String... emails) {
        app().update("delete from custody.mail_notification_recipient where notification_id = ?", type);
        for (String e : emails) app().update("insert into custody.mail_notification_recipient (notification_id, email) values (?, ?)", type, e);
    }

    /** 產生一封「HSM 連線異常」信（收件人 A、B），回傳 mail_message 的 id。 */
    String generate() {
        String key = "test:" + hex(12);
        assertThat(mail.generateOnce(MailType.HSM_HEALTH, null, key, Map.of("時間", "2026-10-30 18:00:30", "連續失敗次數", "3"))).isTrue();
        return app().queryForObject("select id from custody.mail_message where dedupe_key = ?", String.class, key);
    }

    Map<String, Object> deliveryRow(String messageId, String email) {
        return app().queryForMap("select * from custody.mail_delivery where message_id = ? and email = ?", messageId, email);
    }

    List<String> statuses(String messageId) {
        return app().queryForList("select status from custody.mail_delivery where message_id = ? order by email", String.class, messageId);
    }

    /** 時間欄位：兩種資料庫都用 OffsetDateTime 讀，queryForMap 拿到的型別不一樣。 */
    Instant time(String messageId, String email, String column) {
        OffsetDateTime t = app().queryForObject("select " + column + " from custody.mail_delivery where message_id = ? and email = ?", OffsetDateTime.class, messageId, email);
        return t == null ? null : t.toInstant();
    }

    /**
     * 測試信的每分鐘上限記在服務的記憶體裡，每個測試的時鐘又都從同一刻開始：寄測試信的測試先把時鐘撥到一個沒用過的時段，
     * 前面的測試寄過的不會算進來。
     */
    static final java.util.concurrent.atomic.AtomicInteger TEST_MAIL_WINDOWS = new java.util.concurrent.atomic.AtomicInteger();

    void freshTestMailWindow() {
        advance(Duration.ofMinutes(2L * TEST_MAIL_WINDOWS.incrementAndGet()));
    }

    /** 第一次先建管理員；之後時間往前撥、原本的登入閒置登出了，重新登入（驗證碼要換一個 30 秒時段，不然算重複使用）。 */
    Cookie signIn() throws Exception {
        if (secret == null) seedBound();
        return loginFully(PASSWORD);
    }

    // ---- 寄出 ----

    @Test
    void eachRecipientGetsOneCopyMatchingTheStoredMail() throws Exception {
        String id = generate();
        assertThat(statuses(id)).containsExactly("pending", "pending");

        assertThat(delivery.deliverDue()).isEqualTo(2);

        MimeMessage[] got = TestSmtp.received();
        assertThat(got).hasSize(2);
        Map<String, Object> stored = app().queryForMap("select subject, body from custody.mail_message where id = ?", id);
        Set<String> to = new HashSet<>();
        for (MimeMessage m : got) {
            assertThat(m.getAllRecipients()).hasSize(1);
            to.add(m.getAllRecipients()[0].toString());
            assertThat(m.getSubject()).isEqualTo(stored.get("subject"));
            assertThat(((String) m.getContent()).replace("\r\n", "\n").strip()).isEqualTo(((String) stored.get("body")).strip());
            assertThat(m.getHeader("Message-ID")[0]).matches("<[0-9a-f-]{36}@bank\\.example>");
            assertThat(m.getSentDate().toInstant()).isEqualTo(clock.instant().truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
            assertThat(m.getHeader("Subject")[0]).as("主旨以 UTF-8 編碼").containsIgnoringCase("=?UTF-8?");
            assertThat(m.getFrom()[0].toString()).contains("noreply@bank.example");
            assertThat(m.getHeader("From")[0]).as("寄件人的顯示名稱以 UTF-8 編碼").containsIgnoringCase("=?UTF-8?").matches("\\p{ASCII}*");
            assertThat(((InternetAddress) m.getFrom()[0]).getPersonal()).isEqualTo("簽名服務");
        }
        assertThat(to).containsExactlyInAnyOrder(A, B);
        assertThat(got[0].getHeader("Message-ID")[0]).isNotEqualTo(got[1].getHeader("Message-ID")[0]);

        Map<String, Object> row = deliveryRow(id, A);
        assertThat(row.get("status")).isEqualTo("sent");
        assertThat(((Number) row.get("attempts")).intValue()).isEqualTo(1);
        assertThat(row.get("lease_until")).isNull();
        assertThat(time(id, A, "sent_at")).isEqualTo(clock.instant());

        assertThat(delivery.deliverDue()).as("寄過的不再寄").isZero();
        assertThat(TestSmtp.received()).hasSize(2);
    }

    @Test
    void mailWithoutADeliveryRowIsNeverSent() {
        // 寄信功能關閉期間產生的信：只有 mail_message，沒有 mail_delivery
        String id = "mail_" + hex(12);
        app().update("insert into custody.mail_message (id, notification_id, dedupe_key, subject, body, created_at) values (?, 'hsm-health', ?, 's', 'b', ?)",
            id, id, at(clock.instant()));
        app().update("insert into custody.mail_message_recipient (message_id, email) values (?, ?)", id, A);

        assertThat(delivery.deliverDue()).isZero();
        assertThat(TestSmtp.received()).isEmpty();
    }

    @Test
    void manyMailsAreSentAcrossSeveralBatches() {
        for (int i = 0; i < 7; i++) generate();   // 14 封，超過一批（10）
        assertThat(delivery.deliverDue()).isEqualTo(14);
        assertThat(TestSmtp.received()).hasSize(14);
    }

    // ---- 重試與期限 ----

    @Test
    void unreachableSmtpIsRetriedOnScheduleAndFailsAfter24Hours() {
        TestSmtp.stop();
        String id = generate();
        Instant created = clock.instant();

        delivery.deliverDue();
        Map<String, Object> row = deliveryRow(id, A);
        assertThat(row.get("status")).isEqualTo("pending");
        assertThat(((Number) row.get("attempts")).intValue()).isEqualTo(1);
        assertThat(time(id, A, "next_attempt_at")).isEqualTo(created.plus(Duration.ofMinutes(1)));
        assertThat((String) row.get("last_error")).contains("無法連線到 SMTP 伺服器");

        assertThat(delivery.deliverDue()).as("還沒到重試時間").isZero();

        List<Duration> waits = new ArrayList<>();
        while ("pending".equals(deliveryRow(id, A).get("status"))) {
            Instant next = time(id, A, "next_attempt_at");
            waits.add(Duration.between(clock.instant(), next));
            clock.set(next);
            delivery.deliverDue();
        }
        assertThat(waits.subList(0, 4)).containsExactly(Duration.ofMinutes(1), Duration.ofMinutes(5), Duration.ofMinutes(30), Duration.ofHours(2));
        assertThat(waits.subList(4, waits.size())).allMatch(d -> d.equals(Duration.ofHours(2)));

        row = deliveryRow(id, A);
        assertThat(row.get("status")).isEqualTo("failed");
        // 0、1 分、6 分、36 分，之後每 2 小時：最後一次在 22 小時 36 分，下一次會超過 24 小時
        assertThat(((Number) row.get("attempts")).intValue()).isEqualTo(15);
        assertThat(time(id, A, "failed_at")).isEqualTo(created.plus(Duration.ofHours(22)).plus(Duration.ofMinutes(36)));
        assertThat((String) row.get("last_error")).contains("無法連線", "已嘗試 15 次", "超過 24 小時");
        assertThat(statuses(id)).containsExactly("failed", "failed");
    }

    @Test
    void recoveredSmtpDeliversTheWaitingMail() {
        TestSmtp.stop();
        String id = generate();
        delivery.deliverDue();
        TestSmtp.start();
        advance(Duration.ofMinutes(1));
        assertThat(delivery.deliverDue()).isEqualTo(2);
        assertThat(statuses(id)).containsExactly("sent", "sent");
        assertThat(((Number) deliveryRow(id, A).get("attempts")).intValue()).isEqualTo(2);
        assertThat(deliveryRow(id, A).get("last_error")).isNull();
    }

    @Test
    void mailOlderThan24HoursIsMarkedFailedWithoutSending() {
        // 例如寄信功能關掉一陣子（沒有寄送程式在跑），重新打開時不補寄舊信
        String id = generate();
        advance(Duration.ofHours(24));
        assertThat(delivery.deliverDue()).isEqualTo(2);
        assertThat(TestSmtp.received()).isEmpty();
        assertThat(statuses(id)).containsExactly("failed", "failed");
        assertThat((String) deliveryRow(id, A).get("last_error")).contains("逾期未寄");
    }

    // ---- 同時搶件 ----

    @Test
    void concurrentClaimsSkipRowsLockedByTheOtherAndNeverOverlap() throws Exception {
        generate();
        generate();   // 4 封
        Instant now = clock.instant(), lease = now.plus(Duration.ofMinutes(10));
        CountDownLatch firstClaimed = new CountDownLatch(1), secondDone = new CountDownLatch(1);

        CompletableFuture<List<Claimed>> first = CompletableFuture.supplyAsync(() -> tx.execute(s -> {
            List<Claimed> got = deliveryStore.claim(now, lease, 2);
            firstClaimed.countDown();
            try {
                secondDone.await(30, TimeUnit.SECONDS);   // 第一個交易還沒提交時，讓第二個去搶
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return got;
        }));
        assertThat(firstClaimed.await(30, TimeUnit.SECONDS)).isTrue();
        List<Claimed> second = CompletableFuture.supplyAsync(() -> tx.execute(s -> deliveryStore.claim(now, lease, 10))).get(20, TimeUnit.SECONDS);
        secondDone.countDown();
        List<Claimed> firstGot = first.get(30, TimeUnit.SECONDS);

        assertThat(firstGot).hasSize(2);
        assertThat(second).as("被鎖住的列直接跳過，不等也不重複").hasSize(2);
        Set<String> keys = new HashSet<>();
        for (Claimed c : firstGot) keys.add(c.messageId() + c.email());
        for (Claimed c : second) keys.add(c.messageId() + c.email());
        assertThat(keys).hasSize(4);

        List<Claimed> again = tx.execute(s -> deliveryStore.claim(now, lease, 10));
        assertThat(again).as("認領中的不能再被認領").isEmpty();
        List<Claimed> expired = tx.execute(s -> deliveryStore.claim(lease, lease.plus(Duration.ofMinutes(10)), 10));
        assertThat(expired).as("認領逾期就能再認領").hasSize(4);
    }

    @Test
    void aLateWriteBackFromAnExpiredClaimDoesNotOverwriteTheNewOne() {
        String id = generate();
        Instant now = clock.instant();
        List<Claimed> stale = tx.execute(s -> deliveryStore.claim(now, now.plus(Duration.ofMinutes(10)), 10));
        Instant later = now.plus(Duration.ofMinutes(11));
        clock.set(later);
        assertThat(delivery.deliverDue()).as("認領逾期，被另一個實例接手寄出").isEqualTo(2);

        Claimed c = stale.stream().filter(x -> x.email().equals(A)).findFirst().orElseThrow();
        assertThat(deliveryStore.markRetry(c, later.plus(Duration.ofMinutes(1)), "late")).isFalse();
        assertThat(deliveryRow(id, A).get("status")).isEqualTo("sent");
    }

    // ---- SMTP 很慢時簽名不受影響 ----

    @Test
    void aHangingSmtpServerDoesNotHoldUpSigning() throws Exception {
        TestSmtp.stop();
        String id = generate();
        CountDownLatch connected = new CountDownLatch(1);
        List<Socket> accepted = new ArrayList<>();
        try (ServerSocket hanging = new ServerSocket(TestSmtp.PORT, 50, InetAddress.getByName("127.0.0.1"))) {
            Thread acceptor = Thread.ofVirtual().start(() -> {
                try {
                    while (true) {
                        Socket s = hanging.accept();   // 收下連線但永遠不回應
                        synchronized (accepted) {
                            accepted.add(s);
                        }
                        connected.countDown();
                    }
                } catch (Exception e) {
                    // 關掉了
                }
            });
            CompletableFuture<Integer> sending = CompletableFuture.supplyAsync(delivery::deliverDue);
            assertThat(connected.await(10, TimeUnit.SECONDS)).isTrue();

            Seeded s = seed();
            String label = "KM-SIGN-" + hex(12);
            byte[] pub = hsm.generateKey(label);
            String address = Secp256k1.address(pub);
            app().update("insert into custody.signing_address (id, institution_id, seq, hsm_key_label, address, public_key) values (?, ?, 1, ?, ?, ?)",
                "addr_" + hex(12), s.institutionId(), label, address, Secp256k1.toHex(pub));
            String hash = Secp256k1.toHex(new Keccak.Digest256().digest("smtp-hangs".getBytes()));
            long started = System.nanoTime();
            for (int i = 0; i < 12; i++) {   // 比連線池（10）多：寄送程式沒有占著連線
                MvcResult r = mvc.perform(viaGateway(post("/v1/sign").contentType(MediaType.APPLICATION_JSON)
                    .content("{\"address\":\"" + address + "\",\"hash\":\"" + hash + "\"}"), s.secret(), s.fingerprint(), CLIENT_IP)).andReturn();
                assertThat(r.getResponse().getStatus()).as(r.getResponse().getContentAsString()).isEqualTo(200);
            }
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(10));
            assertThat(sending).as("寄送程式還卡在 SMTP").isNotDone();

            hanging.close();   // 先關掉聽的那一端，下一封就直接連不上，不會再卡住
            synchronized (accepted) {
                for (Socket sock : accepted) sock.close();
            }
            acceptor.join(5000);
            assertThat(sending.get(30, TimeUnit.SECONDS)).isEqualTo(2);
        }
        assertThat(statuses(id)).containsExactly("pending", "pending");
        assertThat(((Number) deliveryRow(id, A).get("attempts")).intValue()).isEqualTo(1);
    }

    // ---- 後台 ----

    @Test
    void systemHealthReportsUnsentAndFailedMailSeparatelyFromHostChecks() throws Exception {
        Cookie in = signIn();
        JsonNode h = body(mvc.perform(admin(get("/admin/system-health"), in)).andReturn());
        assertThat(h.get("mailDelivery").get("level").asString()).isEqualTo("ok");
        assertThat(h.get("mailDelivery").get("pending").asLong()).isZero();
        String hostStatus = h.get("status").asString();

        String id = generate();
        advance(Duration.ofMinutes(5));
        assertThat(deliveryHealth.read().get("level")).as("剛好 5 分鐘還不算").isEqualTo("ok");
        assertThat(deliveryHealth.read().get("overdue")).isEqualTo(false);
        advance(Duration.ofSeconds(1));
        Map<String, Object> warn = deliveryHealth.read();
        assertThat(warn.get("level")).isEqualTo("warning");
        assertThat(warn.get("pending")).isEqualTo(2L);
        assertThat(warn.get("oldestPendingAt")).isEqualTo(time(id, A, "created_at").toString());
        assertThat(warn.get("overdue")).isEqualTo(true);

        advance(Duration.ofHours(1));
        assertThat(deliveryHealth.read().get("level")).isEqualTo("critical");

        TestSmtp.stop();
        advance(Duration.ofHours(23));
        delivery.deliverDue();   // 逾期，標記失敗
        Map<String, Object> failed = deliveryHealth.read();
        assertThat(failed.get("level")).as("24 小時內有失敗").isEqualTo("warning");
        assertThat(failed.get("pending")).isEqualTo(0L);
        assertThat(failed.get("failedLast24h")).isEqualTo(2L);
        assertThat(failed.get("overdue")).as("警告的原因是失敗，不是有信卡著").isEqualTo(false);

        advance(Duration.ofHours(24));
        assertThat(deliveryHealth.read().get("level")).as("剛好 24 小時還算在內").isEqualTo("warning");
        advance(Duration.ofSeconds(1));
        assertThat(deliveryHealth.read().get("level")).isEqualTo("ok");

        JsonNode later = body(mvc.perform(admin(get("/admin/system-health"), signIn())).andReturn());
        assertThat(later.get("status").asString()).as("不影響主機檢查的結果").isEqualTo(hostStatus);
        assertThat(later.get("mailDelivery").get("failedLast24h").asLong()).isZero();
        assertThat(app().queryForObject("select count(*) from custody.mail_message where notification_id = 'system-health'", Integer.class))
            .as("不產生系統檢查異常信").isZero();
    }

    @Test
    void deliveryLogListsEachRecipientWithFilters() throws Exception {
        String sent = generate();
        delivery.deliverDue();
        TestSmtp.stop();
        advance(Duration.ofMinutes(1));
        String waiting = generate();
        delivery.deliverDue();
        Cookie in = signIn();

        JsonNode all = body(mvc.perform(admin(get("/admin/mail-deliveries"), in)).andReturn());
        assertThat(all.get("page").get("total").asLong()).isEqualTo(4);
        JsonNode first = all.get("data").get(0);
        assertThat(first.get("messageId").asString()).as("新的在前").isEqualTo(waiting);
        assertThat(first.get("type").asString()).isEqualTo("hsm-health");
        assertThat(first.get("typeName").asString()).isEqualTo("HSM 連線異常");
        assertThat(first.get("status").asString()).isEqualTo("pending");
        assertThat(first.get("attempts").asInt()).isEqualTo(1);
        assertThat(first.get("lastError").asString()).contains("無法連線");
        assertThat(first.get("nextAttemptAt").asString()).isEqualTo(clock.instant().plus(Duration.ofMinutes(1)).toString());

        JsonNode onlySent = body(mvc.perform(admin(get("/admin/mail-deliveries?status=sent"), in)).andReturn());
        assertThat(onlySent.get("page").get("total").asLong()).isEqualTo(2);
        assertThat(onlySent.get("data").get(0).get("messageId").asString()).isEqualTo(sent);
        assertThat(onlySent.get("data").get(0).get("sentAt").isNull()).isFalse();

        assertThat(body(mvc.perform(admin(get("/admin/mail-deliveries?type=cert-changed"), in)).andReturn()).get("page").get("total").asLong()).isZero();
        assertThat(body(mvc.perform(admin(get("/admin/mail-deliveries?from=2026-10-31"), in)).andReturn()).get("page").get("total").asLong())
            .as("日期是台北時間：信是台北 10-30 18:00 產生的").isZero();
        assertThat(body(mvc.perform(admin(get("/admin/mail-deliveries?from=2026-10-30&to=2026-10-30"), in)).andReturn()).get("page").get("total").asLong()).isEqualTo(4);
        assertThat(errorCode(mvc.perform(admin(get("/admin/mail-deliveries?status=lost"), in)).andReturn())).isEqualTo("INVALID_REQUEST");
        assertThat(errorCode(mvc.perform(admin(get("/admin/mail-deliveries?type=nope"), in)).andReturn())).isEqualTo("INVALID_REQUEST");
    }

    @Test
    void deliveryLogExportsCsvAndLogsTheExport() throws Exception {
        generate();
        delivery.deliverDue();
        TestSmtp.stop();
        advance(Duration.ofMinutes(1));
        generate();
        delivery.deliverDue();
        Cookie in = signIn();

        MvcResult r = mvc.perform(json("/admin/mail-deliveries/export", "{\"status\":\"sent\",\"from\":\"2026-10-30\",\"to\":\"2026-10-30\"}", in)).andReturn();
        assertThat(status(r)).as(r.getResponse().getContentAsString()).isEqualTo(200);
        assertThat(r.getResponse().getHeader("Content-Disposition")).contains("mail-deliveries-2026-10-30-2026-10-30.csv");
        String text = new String(r.getResponse().getContentAsByteArray(), java.nio.charset.StandardCharsets.UTF_8);
        assertThat(text).startsWith("\uFEFF\"產生時間\",\"信件\",\"客戶\",\"主旨\",\"收件人\",\"狀態\"");
        List<String> lines = text.strip().lines().toList();
        assertThat(lines).hasSize(3);   // 標題加兩個收件人
        assertThat(lines.get(1)).contains("\"HSM 連線異常\"", "\"已寄出\"", "\"2026-10-30 18:00:30\"");
        assertThat(logRows("MAIL_DELIVERY_EXPORT", "ok")).isEqualTo(1);
        assertThat(app().queryForObject("select detail from custody.admin_log where seq > ? and action = 'MAIL_DELIVERY_EXPORT'", String.class, logBase))
            .isEqualTo("2026-10-30～2026-10-30，全部信件，已寄出，共 2 筆，CSV");

        String all = new String(mvc.perform(json("/admin/mail-deliveries/export", "{}", in)).andReturn().getResponse().getContentAsByteArray(), java.nio.charset.StandardCharsets.UTF_8);
        assertThat(all.strip().lines().toList()).hasSize(5);
        assertThat(all).contains("\"等待寄出\"", "無法連線");
        assertThat(errorCode(mvc.perform(json("/admin/mail-deliveries/export", "{\"status\":\"lost\"}", in)).andReturn())).isEqualTo("INVALID_REQUEST");
        assertThat(status(mvc.perform(post("/admin/mail-deliveries/export").cookie(in).contentType(MediaType.APPLICATION_JSON).content("{}")).andReturn()))
            .as("沒有 X-Custody-Admin 標頭").isEqualTo(403);
    }

    @Test
    void templateListShowsTheSmtpSettingsAndTheLastSentAndFailedMail() throws Exception {
        Cookie in = signIn();
        JsonNode smtp = body(mvc.perform(admin(get("/admin/mail-notifications"), in)).andReturn()).get("smtp");
        assertThat(smtp.get("host").asString()).isEqualTo("127.0.0.1");
        assertThat(smtp.get("port").asInt()).isEqualTo(TestSmtp.PORT);
        assertThat(smtp.get("security").asString()).isEqualTo("none");
        assertThat(smtp.get("username").isNull()).isTrue();
        assertThat(smtp.get("from").asString()).isEqualTo(TestSmtp.FROM);
        assertThat(smtp.get("certificate").asString()).isEqualTo("none");
        assertThat(smtp.has("password")).isFalse();
        assertThat(smtp.get("lastSentAt").isNull()).as("還沒寄過").isTrue();
        assertThat(smtp.get("lastFailedAt").isNull()).isTrue();

        generate();
        delivery.deliverDue();
        Instant sentAt = clock.instant();
        TestSmtp.stop();
        generate();
        advance(Duration.ofHours(24));
        delivery.deliverDue();   // 第二封逾期失敗

        smtp = body(mvc.perform(admin(get("/admin/mail-notifications"), signIn())).andReturn()).get("smtp");
        assertThat(smtp.get("lastSentAt").asString()).isEqualTo(sentAt.toString());
        assertThat(smtp.get("lastFailedAt").asString()).isEqualTo(clock.instant().toString());
        assertThat(smtp.get("lastError").asString()).contains("逾期未寄");
    }

    @Test
    void templateListShowsSendingIsOnAndFailuresInTheLastSevenDays() throws Exception {
        TestSmtp.stop();
        generate();
        advance(Duration.ofHours(24));
        delivery.deliverDue();   // 兩封逾期失敗
        Cookie in = signIn();
        JsonNode list = body(mvc.perform(admin(get("/admin/mail-notifications"), in)).andReturn());
        assertThat(list.get("sendingEnabled").asBoolean()).isTrue();
        for (JsonNode m : list.get("data")) {
            assertThat(m.get("failedLast7Days").asLong()).isEqualTo(m.get("id").asString().equals("hsm-health") ? 2 : 0);
        }
        advance(Duration.ofDays(7).plusSeconds(1));
        in = signIn();
        for (JsonNode m : body(mvc.perform(admin(get("/admin/mail-notifications"), in)).andReturn()).get("data")) {
            assertThat(m.get("failedLast7Days").asLong()).isZero();
        }
    }

    @Test
    void testMailIsSentRightAwayLoggedAndNotStored() throws Exception {
        freshTestMailWindow();
        Cookie in = signIn();
        int stored = app().queryForObject("select count(*) from custody.mail_message", Integer.class);

        MvcResult r = mvc.perform(json("/admin/mail-notifications/test", "{\"email\":\" tester@bank.example \"}", in)).andReturn();
        assertThat(status(r)).as(r.getResponse().getContentAsString()).isEqualTo(200);
        assertThat(body(r).get("email").asString()).isEqualTo("tester@bank.example");

        MimeMessage[] got = TestSmtp.received();
        assertThat(got).hasSize(1);
        assertThat(got[0].getSubject()).isEqualTo("【測試】通知信寄送測試");
        assertThat((String) got[0].getContent()).contains("系統管理員", MailService.taipeiTime(clock.instant()));
        assertThat(app().queryForObject("select count(*) from custody.mail_message", Integer.class)).isEqualTo(stored);
        assertThat(app().queryForObject("select count(*) from custody.mail_delivery", Integer.class)).isZero();
        assertThat(logRows("MAIL_TEST_SEND", "ok")).isEqualTo(1);
        assertThat(app().queryForObject("select detail from custody.admin_log where seq > ? and action = 'MAIL_TEST_SEND'", String.class, logBase))
            .isEqualTo("tester@bank.example");

        assertThat(errorCode(mvc.perform(json("/admin/mail-notifications/test", "{\"email\":\"not-an-address\"}", in)).andReturn())).isEqualTo("INVALID_REQUEST");
        assertThat(errorCode(mvc.perform(json("/admin/mail-notifications/test", "{}", in)).andReturn())).isEqualTo("INVALID_REQUEST");
        assertThat(status(mvc.perform(post("/admin/mail-notifications/test").cookie(in).contentType(MediaType.APPLICATION_JSON).content("{\"email\":\"a@bank.example\"}")).andReturn()))
            .as("沒有 X-Custody-Admin 標頭").isEqualTo(403);
    }

    @Test
    void failedTestMailIsLoggedAsFailed() throws Exception {
        freshTestMailWindow();
        Cookie in = signIn();
        TestSmtp.stop();
        MvcResult r = mvc.perform(json("/admin/mail-notifications/test", "{\"email\":\"tester@bank.example\"}", in)).andReturn();
        assertThat(status(r)).isEqualTo(502);
        assertThat(errorCode(r)).isEqualTo("MAIL_SEND_FAILED");
        assertThat(body(r).get("error").get("message").asString()).contains("無法連線");
        assertThat(logRows("MAIL_TEST_SEND", "failed")).isEqualTo(1);
        assertThat(app().queryForObject("select detail from custody.admin_log where seq > ? and action = 'MAIL_TEST_SEND'", String.class, logBase))
            .startsWith("tester@bank.example：無法連線");
    }

    @Test
    void testMailIsLimitedToFivePerMinutePerAdmin() throws Exception {
        freshTestMailWindow();
        Cookie in = signIn();
        for (int i = 0; i < 5; i++) {
            assertThat(status(mvc.perform(json("/admin/mail-notifications/test", "{\"email\":\"tester@bank.example\"}", in)).andReturn())).isEqualTo(200);
        }
        MvcResult limited = mvc.perform(json("/admin/mail-notifications/test", "{\"email\":\"tester@bank.example\"}", in)).andReturn();
        assertThat(status(limited)).isEqualTo(429);
        assertThat(limited.getResponse().getHeader("Retry-After")).isNotNull();
        assertThat(TestSmtp.received()).hasSize(5);
        advance(Duration.ofMinutes(1));
        assertThat(status(mvc.perform(json("/admin/mail-notifications/test", "{\"email\":\"tester@bank.example\"}", in)).andReturn())).isEqualTo(200);
    }
}
