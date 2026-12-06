package tw.bsos.hsmsigning.admin;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import tw.bsos.hsmsigning.admin.AdminAuthService.Principal;
import tw.bsos.hsmsigning.db.TaipeiDays;
import tw.bsos.hsmsigning.mail.MailDeliveryStore;
import tw.bsos.hsmsigning.mail.MailDeliveryStore.Filters;
import tw.bsos.hsmsigning.mail.MailDeliveryStore.Row;
import tw.bsos.hsmsigning.mail.MailService;
import tw.bsos.hsmsigning.mail.MailType;
import tw.bsos.hsmsigning.mail.SmtpMailer;
import tw.bsos.hsmsigning.mail.SmtpMailer.Outcome;
import tw.bsos.hsmsigning.mail.SmtpSettings;

/**
 * 後台的「通知信寄送紀錄」頁籤與「郵件通知管理」的寄測試信。
 * <ul>
 *   <li>寄送紀錄：每封信的每個收件人一列，依種類、狀態、產生日期篩選，新的在前；可匯出 CSV（規則同其他紀錄的匯出）。</li>
 *   <li>寄測試信：內容固定、不含客戶資料，當下直接寄出，不存進 mail_message。不再驗一次密碼（不影響登入要件或客戶可用性），
 *   但每位管理員每分鐘最多 {@value #TEST_PER_MINUTE} 封（每個服務實例各算）。成功與失敗都寫一筆操作紀錄，說明是收件信箱（失敗時加上原因）。
 *   寄信功能關閉時回 409。</li>
 * </ul>
 */
@Service
public class MailDeliveryAdminService {
    private static final Pattern EMAIL = Pattern.compile("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$");
    private static final List<String> STATUSES = List.of("pending", "sent", "failed");
    private static final Map<String, String> STATUS_LABEL = Map.of("pending", "等待寄出", "sending", "寄送中", "sent", "已寄出", "failed", "失敗");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.of("Asia/Taipei"));
    private static final Pattern DAY = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}$");
    static final int DEFAULT_PAGE_SIZE = 20, MAX_PAGE_SIZE = 100;
    static final int TEST_PER_MINUTE = 5;
    static final String TEST_SUBJECT = "【測試】通知信寄送測試";

    private final MailDeliveryStore store;
    private final SmtpSettings settings;
    private final SmtpMailer mailer;
    private final AdminStore adminStore;
    private final InstitutionAdminStore institutions;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final int maxExportRows;
    private final Map<String, Deque<Instant>> recentTests = new HashMap<>();

    MailDeliveryAdminService(MailDeliveryStore store, SmtpSettings settings, SmtpMailer mailer, AdminStore adminStore, InstitutionAdminStore institutions,
                             TransactionTemplate tx, Clock clock, @Value("${custody.export.max-rows:100000}") int maxExportRows) {
        this.store = store;
        this.settings = settings;
        this.mailer = mailer;
        this.adminStore = adminStore;
        this.institutions = institutions;
        this.tx = tx;
        this.clock = clock;
        this.maxExportRows = maxExportRows;
    }

    /** 後台「寄信設定」：設定摘要（不含密碼）加上最近一次寄出與失敗，直接看寄送紀錄，不另外連 SMTP。寄信功能關閉時是 null。 */
    public Map<String, Object> smtpStatus() {
        Map<String, Object> m = settings.view();
        if (m == null) return null;
        Instant sent = store.lastSentAt();
        MailDeliveryStore.LastFailure failed = store.lastFailure();
        m.put("lastSentAt", sent == null ? null : sent.toString());
        m.put("lastFailedAt", failed == null ? null : failed.at().toString());
        m.put("lastError", failed == null ? null : failed.error());
        return m;
    }

    public Map<String, Object> list(Map<String, String> q) {
        Filters f = filters(q);
        int size = clamp(q.get("pageSize"), DEFAULT_PAGE_SIZE, MAX_PAGE_SIZE), page = clamp(q.get("page"), 1, Integer.MAX_VALUE / MAX_PAGE_SIZE);
        MailDeliveryStore.Page result = store.list(f, page, size);
        Instant now = clock.instant();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("data", result.rows().stream().map(r -> body(r, now)).toList());
        out.put("page", Map.of("page", page, "pageSize", size, "total", result.total(), "more", false));
        return out;
    }

    /**
     * 匯出 CSV，順序同紀錄查詢：有上限的查詢 → 寫一筆操作紀錄（真實筆數）→ 才把內容交出去；超過上限回 400，不留紀錄。
     * 欄位：產生時間、信件、客戶、主旨、收件人、狀態、嘗試次數、寄出時間、失敗時間、下次嘗試、最後錯誤。時間是台北時間。
     */
    public LogQueryService.Export export(Principal p, Map<String, String> q) {
        Filters f = filters(q);
        List<Row> rows = store.listForExport(f, maxExportRows + 1);
        if (rows.size() > maxExportRows) {
            throw new AdminException(400, "EXPORT_TOO_LARGE", "符合條件的紀錄超過 " + maxExportRows + " 筆，請縮小日期範圍或加上信件、狀態等條件再匯出。");
        }
        String from = blank(q.get("from")), to = blank(q.get("to"));
        String period = from != null || to != null ? (from == null ? "…" : from) + "～" + (to == null ? "…" : to) : "全部期間";
        String what = f.notificationId() == null ? "全部信件" : MailType.ofId(f.notificationId()).label();
        String state = f.status() == null ? "全部狀態" : STATUS_LABEL.get(f.status());
        tx.executeWithoutResult(s -> adminStore.insertAdminLog(p.username(), p.displayName(), AdminAction.MAIL_DELIVERY_EXPORT, null, null,
            period + "，" + what + "，" + state + "，共 " + rows.size() + " 筆，CSV", p.ip(), "ok"));

        Map<String, String> names = new HashMap<>();
        for (InstitutionAdminStore.InstitutionRow i : institutions.list()) names.put(i.id(), i.name());
        Instant now = clock.instant();
        List<String> lines = new ArrayList<>();
        lines.add(LogQueryService.row(List.of("產生時間", "信件", "客戶", "主旨", "收件人", "狀態", "嘗試次數", "寄出時間", "失敗時間", "下次嘗試", "最後錯誤")));
        for (Row r : rows) {
            MailType type = MailType.ofId(r.notificationId());
            String status = shownStatus(r, now);
            lines.add(LogQueryService.row(Arrays.asList(time(r.createdAt()), type == null ? r.notificationId() : type.label(),
                r.institutionId() == null ? null : names.getOrDefault(r.institutionId(), r.institutionId()), r.subject(), r.email(), STATUS_LABEL.get(status), r.attempts(),
                time(r.sentAt()), time(r.failedAt()), r.status().equals("pending") ? time(r.nextAttemptAt()) : null, r.lastError())));
        }
        String name = "mail-deliveries-" + (from != null && DAY.matcher(from).matches() ? from : "all") + "-" + (to != null && DAY.matcher(to).matches() ? to : "all") + ".csv";
        return new LogQueryService.Export(LogQueryService.csv(lines), name);
    }

    private Filters filters(Map<String, String> q) {
        String type = blank(q.get("type"));
        if (type != null && MailType.ofId(type) == null) throw new AdminException(400, "INVALID_REQUEST", "不認得的通知信種類：" + type);
        String status = blank(q.get("status"));
        if (status != null && !STATUSES.contains(status)) throw new AdminException(400, "INVALID_REQUEST", "status 需為 pending、sent 或 failed。");
        return new Filters(type, status, day(q.get("from"), false), day(q.get("to"), true));
    }

    /** 寄送中：認領了、還在認領期限內（還沒寫回結果）。 */
    private static String shownStatus(Row r, Instant now) {
        return r.status().equals("pending") && r.leaseUntil() != null && r.leaseUntil().isAfter(now) ? "sending" : r.status();
    }

    private static String time(Instant t) {
        return t == null ? null : TIME.format(t);
    }

    public Map<String, Object> sendTest(Principal p, String rawEmail) {
        if (!settings.enabled()) throw new AdminException(409, "MAIL_SENDING_DISABLED", "寄信功能未開啟，無法寄測試信。");
        String email = rawEmail == null ? "" : rawEmail.strip();
        if (email.isEmpty()) throw new AdminException(400, "INVALID_REQUEST", "請輸入收件信箱。");
        if (email.length() > 254 || !EMAIL.matcher(email).matches() || !email.chars().allMatch(c -> c < 128)) {
            throw new AdminException(400, "INVALID_REQUEST", "收件信箱格式不正確：" + email);
        }
        Instant now = clock.instant();
        takeTestSlot(p.username(), now);

        String body = """
            這是一封測試信，用來確認本服務的通知信能寄到這個信箱。

            寄送時間：%s
            寄件的管理員：%s

            收到這封信就表示寄信設定正確，不需要回覆。""".formatted(MailService.taipeiTime(now), p.displayName());
        Outcome o = mailer.send(email, TEST_SUBJECT, body);
        boolean sent = o.kind() == SmtpMailer.Kind.SENT;
        tx.executeWithoutResult(s -> adminStore.insertAdminLog(p.username(), p.displayName(), AdminAction.MAIL_TEST_SEND, null, null,
            sent ? email : email + "：" + o.error(), p.ip(), sent ? "ok" : "failed"));
        if (!sent) throw new AdminException(502, "MAIL_SEND_FAILED", "測試信沒有寄出：" + o.error());
        return Map.of("email", email);
    }

    private synchronized void takeTestSlot(String admin, Instant now) {
        Deque<Instant> q = recentTests.computeIfAbsent(admin, k -> new ArrayDeque<>());
        while (!q.isEmpty() && !q.peekFirst().isAfter(now.minus(Duration.ofMinutes(1)))) q.removeFirst();
        if (q.size() >= TEST_PER_MINUTE) {
            long wait = Math.max(1, Duration.between(now, q.peekFirst().plus(Duration.ofMinutes(1))).toSeconds());
            throw new AdminException(429, "RATE_LIMITED", "測試信每分鐘最多寄 " + TEST_PER_MINUTE + " 封，請稍後再試。").retryAfter((int) wait);
        }
        q.addLast(now);
    }

    private static Map<String, Object> body(Row r, Instant now) {
        MailType type = MailType.ofId(r.notificationId());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("messageId", r.messageId());
        m.put("type", r.notificationId());
        m.put("typeName", type == null ? r.notificationId() : type.label());
        m.put("institutionId", r.institutionId());
        m.put("subject", r.subject());
        m.put("email", r.email());
        m.put("status", shownStatus(r, now));
        m.put("attempts", r.attempts());
        m.put("lastError", r.lastError());
        m.put("createdAt", r.createdAt().toString());
        m.put("nextAttemptAt", r.status().equals("pending") ? r.nextAttemptAt().toString() : null);
        m.put("sentAt", r.sentAt() == null ? null : r.sentAt().toString());
        m.put("failedAt", r.failedAt() == null ? null : r.failedAt().toString());
        return m;
    }

    private static Instant day(String v, boolean end) {
        try {
            return TaipeiDays.parse(blank(v), end);
        } catch (IllegalArgumentException e) {
            throw new AdminException(400, "INVALID_REQUEST", (end ? "to" : "from") + " 需為 YYYY-MM-DD 或 ISO 8601。");
        }
    }

    /** 同紀錄查詢：不是數字就用預設值。 */
    private static int clamp(String v, int fallback, int max) {
        try {
            return Math.min(Math.max(Integer.parseInt(v.trim()), 1), max);
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    private static String blank(String v) {
        return v == null || v.isBlank() ? null : v.strip();
    }
}
