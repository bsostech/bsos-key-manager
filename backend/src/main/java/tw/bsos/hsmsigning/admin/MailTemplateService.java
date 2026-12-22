package tw.bsos.hsmsigning.admin;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import tw.bsos.hsmsigning.admin.AdminAuthService.Principal;
import tw.bsos.hsmsigning.mail.MailDeliveryStore;
import tw.bsos.hsmsigning.mail.MailService;
import tw.bsos.hsmsigning.mail.MailStore;
import tw.bsos.hsmsigning.mail.MailStore.Template;
import tw.bsos.hsmsigning.mail.MailType;
import tw.bsos.hsmsigning.mail.SmtpSettings;

/**
 * 後台「郵件通知管理」：每一種信的範本（主旨、內文）、啟用與否、收件人。改了寫一筆操作紀錄（主旨、內文、收件人記改前與改後，見 {@link #detail}），
 * 內容沒變就不存也不記；之後產生的信用新的設定，
 * 已產生的不受影響。還原預設只還原主旨與內文。修改（含還原預設）都要再驗一次密碼（{@link AdminGate}）：停用信件或改收件人、內容，
 * 可以讓安全通知不再送到該收到的人手上。密碼在內容檢查通過之後、改資料之前驗；內容沒變也要驗。
 * 安全相關的信（{@link MailType#security()}）不能停用、不能移除客戶技術聯絡人，回 409 SECURITY_MAIL_REQUIRED（不驗密碼、不記操作紀錄）；
 * 主旨、內文與指定信箱照樣可以改；寄出時系統另外在主旨前加事件標籤、內文前加事件摘要（{@link MailService}），範本拿不掉。
 */
@Service
public class MailTemplateService {
    private static final Pattern EMAIL = Pattern.compile("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$");
    static final int BODY_MAX = 10000;
    static final int MAX_RECIPIENTS = 20;

    /** 沒帶的欄位維持原樣。 */
    public record Patch(String subject, String body, Boolean enabled, Boolean toInstitutionContact, List<String> recipients) {}

    /** 每種信顯示最近幾天的寄送失敗數。 */
    static final Duration FAILED_WITHIN = Duration.ofDays(7);

    private final MailStore store;
    private final MailDeliveryStore deliveries;
    private final SmtpSettings smtp;
    private final AdminStore adminStore;
    private final AdminGate gate;
    private final Clock clock;
    private final TransactionTemplate tx;

    MailTemplateService(MailStore store, MailDeliveryStore deliveries, SmtpSettings smtp, AdminStore adminStore, AdminGate gate, Clock clock, TransactionTemplate tx) {
        this.store = store;
        this.deliveries = deliveries;
        this.smtp = smtp;
        this.adminStore = adminStore;
        this.gate = gate;
        this.clock = clock;
        this.tx = tx;
    }

    public List<Map<String, Object>> list() {
        Map<String, Template> byId = store.list().stream().collect(Collectors.toMap(Template::id, t -> t));
        Map<String, Long> failed = failedByType();
        List<Map<String, Object>> out = new ArrayList<>();
        for (MailType type : MailType.values()) {
            Template t = byId.get(type.id());
            if (t != null) out.add(view(type, t, failed));
        }
        return out;
    }

    public Map<String, Object> update(Principal p, String id, String password, Patch patch) {
        MailType type = type(id);
        if (patch == null) throw new AdminException(400, "INVALID_REQUEST", "缺少內容。");
        String subject = patch.subject() == null ? null : validSubject(type, patch.subject());
        String body = patch.body() == null ? null : validBody(type, patch.body());
        List<String> recipients = patch.recipients() == null ? null : validRecipients(patch.recipients());
        if (type.security() && (Boolean.FALSE.equals(patch.enabled()) || Boolean.FALSE.equals(patch.toInstitutionContact()))) {
            throw new AdminException(409, "SECURITY_MAIL_REQUIRED", "「" + type.label() + "」是安全相關的通知信，不能停用，也不能移除客戶技術聯絡人。");
        }
        gate.requirePassword(p, password, AdminAction.MAIL_NOTIFICATION_UPDATE, type.id(), type.label());
        return save(p, type, subject, body, patch.enabled(), patch.toInstitutionContact(), recipients, null);
    }

    public Map<String, Object> restoreDefault(Principal p, String id, String password) {
        MailType type = type(id);
        gate.requirePassword(p, password, AdminAction.MAIL_NOTIFICATION_UPDATE, type.id(), type.label());
        return save(p, type, type.subject(), type.body(), null, null, null, "還原預設範本");
    }

    private Map<String, Object> save(Principal p, MailType type, String subject, String body, Boolean enabled, Boolean toContact, List<String> recipients, String note) {
        Instant now = clock.instant();
        tx.executeWithoutResult(s -> {
            Template before = store.find(type.id());
            if (before == null) throw new AdminException(404, "NOT_FOUND", "找不到這種通知信。");
            List<String> beforeRecipients = store.recipients(type.id());
            String newSubject = subject == null ? before.subject() : subject;
            String newBody = body == null ? before.body() : body;
            boolean newEnabled = enabled == null ? before.enabled() : enabled;
            boolean newContact = toContact == null ? before.toInstitutionContact() : toContact;
            List<String> newRecipients = recipients == null ? beforeRecipients : recipients;

            List<String> changes = new ArrayList<>();
            List<String> diffs = new ArrayList<>();
            if (newEnabled != before.enabled()) changes.add(newEnabled ? "啟用" : "停用");
            if (newContact != before.toInstitutionContact()) changes.add(newContact ? "加入客戶技術聯絡人" : "移除客戶技術聯絡人");
            if (!sorted(newRecipients).equals(sorted(beforeRecipients))) {
                changes.add("修改收件人");
                diffs.add(inlineDiff("收件人", recipientsText(beforeRecipients), recipientsText(newRecipients)));
            }
            if (!newSubject.equals(before.subject())) {
                changes.add("修改主旨");
                diffs.add(inlineDiff("主旨", before.subject(), newSubject));
            }
            if (!newBody.equals(before.body())) {
                changes.add("修改內文");
                diffs.add(blockDiff("內文", before.body(), newBody));
            }
            // 內容和現有的一樣：不存、不記（操作紀錄不能刪，沒有變更就不該多一筆），照樣回成功
            if (changes.isEmpty()) return;
            if (note != null) changes.addFirst(note);

            store.updateTemplate(type.id(), newSubject, newBody, newEnabled, newContact, now);
            if (recipients != null) store.replaceRecipients(type.id(), newRecipients);
            adminStore.insertAdminLog(p.username(), p.displayName(), AdminAction.MAIL_NOTIFICATION_UPDATE, type.id(), type.label(),
                detail(changes, diffs), p.ip(), "ok");
        });
        return view(type, store.find(type.id()), failedByType());
    }

    /**
     * 操作紀錄的說明：第一行是改了什麼（「修改主旨；修改內文」），之後每一項空一行、列出改前與改後。
     * 內文每一行前面縮排兩個空白，內文裡寫的「改後：」不會跟紀錄本身的標記混在一起。
     */
    static String detail(List<String> changes, List<String> diffs) {
        if (diffs.isEmpty()) return String.join("；", changes);
        return String.join("；", changes) + "\n\n" + String.join("\n\n", diffs);
    }

    private static String inlineDiff(String label, String before, String after) {
        return "【" + label + "】\n改前：" + before + "\n改後：" + after;
    }

    private static String blockDiff(String label, String before, String after) {
        return "【" + label + "】\n改前：\n" + indent(before) + "\n改後：\n" + indent(after);
    }

    private static String indent(String text) {
        return text.lines().map(l -> "  " + l).collect(Collectors.joining("\n"));
    }

    private static String recipientsText(List<String> recipients) {
        return recipients.isEmpty() ? "（無）" : String.join("、", recipients);
    }

    /** 寄信功能關閉時是 null（畫面不顯示失敗數）。 */
    private Map<String, Long> failedByType() {
        return smtp.enabled() ? deliveries.failedSinceByType(clock.instant().minus(FAILED_WITHIN)) : null;
    }

    private Map<String, Object> view(MailType type, Template t, Map<String, Long> failed) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", type.id());
        m.put("name", type.label());
        m.put("trigger", type.trigger());
        m.put("description", type.description());
        m.put("placeholders", type.placeholders());
        m.put("security", type.security());
        m.put("subject", t.subject());
        m.put("body", t.body());
        // 安全相關的信不論存的值都會產生、寄給客戶技術聯絡人（MailService），畫面照實際的行為顯示
        m.put("enabled", t.enabled() || type.security());
        m.put("toInstitutionContact", t.toInstitutionContact() || type.security());
        m.put("recipients", store.recipients(t.id()));
        m.put("lastSentAt", t.lastSentAt() == null ? null : t.lastSentAt().toString());
        m.put("updatedAt", t.updatedAt() == null ? null : t.updatedAt().toString());
        m.put("failedLast7Days", failed == null ? null : failed.getOrDefault(type.id(), 0L));
        return m;
    }

    private static MailType type(String id) {
        MailType type = MailType.ofId(id);
        if (type == null) throw new AdminException(404, "NOT_FOUND", "找不到這種通知信。");
        return type;
    }

    private static String validSubject(MailType type, String v) {
        String s = v.strip();
        if (s.isEmpty()) throw new AdminException(400, "INVALID_REQUEST", "主旨不可空白。");
        if (s.length() > 300) throw new AdminException(400, "INVALID_REQUEST", "主旨長度不可超過 300。");
        if (s.contains("\n") || s.contains("\r")) throw new AdminException(400, "INVALID_REQUEST", "主旨只能一行。");
        return checkFields(type, s);
    }

    private static String validBody(MailType type, String v) {
        if (v.isBlank()) throw new AdminException(400, "INVALID_REQUEST", "內文不可空白。");
        if (v.length() > BODY_MAX) throw new AdminException(400, "INVALID_REQUEST", "內文長度不可超過 " + BODY_MAX + "。");
        return checkFields(type, v);
    }

    private static String checkFields(MailType type, String text) {
        List<String> unknown = MailService.unknownFields(type, text);
        if (!unknown.isEmpty()) {
            throw new AdminException(400, "INVALID_REQUEST", "含不支援的欄位：" + unknown.stream().map(k -> "{{" + k + "}}").collect(Collectors.joining("、")));
        }
        return text;
    }

    /** 信箱去前後空白、不分大小寫去重，順序照輸入；最多 {@value #MAX_RECIPIENTS} 個。 */
    private static List<String> validRecipients(List<String> in) {
        Map<String, String> byLower = new LinkedHashMap<>();
        for (String raw : in) {
            String email = raw == null ? "" : raw.strip();
            if (email.isEmpty()) continue;
            if (email.length() > 254 || !EMAIL.matcher(email).matches() || !email.chars().allMatch(c -> c < 128)) {
                throw new AdminException(400, "INVALID_REQUEST", "收件人 Email 格式不正確：" + email);
            }
            byLower.putIfAbsent(email.toLowerCase(), email);
        }
        if (byLower.size() > MAX_RECIPIENTS) throw new AdminException(400, "INVALID_REQUEST", "收件人最多 " + MAX_RECIPIENTS + " 個。");
        return new ArrayList<>(byLower.values());
    }

    /** 比對收件人有沒有變：不看順序（存的時候本來就不留順序），大小寫不同算有變。 */
    private static List<String> sorted(List<String> l) {
        return l.stream().sorted().toList();
    }
}
