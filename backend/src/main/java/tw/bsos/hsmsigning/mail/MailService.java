package tw.bsos.hsmsigning.mail;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import tw.bsos.hsmsigning.api.Ids;
import tw.bsos.hsmsigning.mail.MailStore.InstitutionInfo;
import tw.bsos.hsmsigning.mail.MailStore.Template;

/**
 * 產生通知信：依目前的範本與收件人設定，把主旨、內文、收件人算好存進 mail_message。
 * 該種信停用、或收件人是空的（沒勾客戶技術聯絡人、也沒指定信箱）時不產生；安全相關的信（{@link MailType#security()}）例外，
 * 一定產生、一定寄給客戶技術聯絡人，聯絡 Email 改掉後舊信箱在冷卻期內也收得到。產生時更新「最近產生」（last_sent_at）。
 * 寄信功能開啟時，同一個交易裡每個收件人多寫一列 mail_delivery，由 {@link MailDelivery} 寄出；關閉時只產生、不寄出。
 * <p>
 * 安全相關的信要用 {@link #generate(SecurityEvent, String, Instant, Map, List)} 產生：主旨前面固定加事件標籤（例如「[憑證更換]」），
 * 內文最前面固定加一段事件摘要（事件、客戶、時間，以及這個事件的指紋或地址）。標籤與摘要不是範本的欄位，由這裡加在範本外面，
 * 管理員從後台改範本、或直接改資料庫的範本都拿不掉；範本被改成「例行維護，無需處理」，客戶也看得到實際發生的事。
 * <ul>
 *   <li>{@link #generate}：事件觸發，跟著呼叫端的交易走：業務操作回滾，信也不會留下。</li>
 *   <li>{@link #generateOnce}：排程用，自己一個交易，以 dedupe_key 擋掉重複（排程重跑、服務重啟）。</li>
 * </ul>
 */
@Service
public class MailService {
    private static final Logger LOG = LoggerFactory.getLogger(MailService.class);
    private static final ZoneId TAIPEI = ZoneId.of("Asia/Taipei");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(TAIPEI);
    private static final Pattern FIELD = Pattern.compile("\\{\\{\\s*([^}]+?)\\s*\\}\\}");
    static final int SUBJECT_MAX = 300;
    static final int SUBJECT_MAX_BYTES = 900;
    private static final int ELLIPSIS_UTF8_BYTES = "…".getBytes(StandardCharsets.UTF_8).length;

    private final MailStore store;
    private final MailDeliveryStore deliveries;
    private final SmtpSettings smtp;
    private final Clock clock;
    private final TransactionTemplate tx;

    MailService(MailStore store, MailDeliveryStore deliveries, SmtpSettings smtp, Clock clock, TransactionTemplate tx) {
        this.store = store;
        this.deliveries = deliveries;
        this.smtp = smtp;
        this.clock = clock;
        this.tx = tx;
    }

    /** 事件摘要裡，事件、客戶、時間之後的一行：這個事件的指紋、地址等。 */
    public record Fact(String label, String value) {}

    /** 安全相關的信的事件摘要：哪一種事件、發生的時間、這個事件的指紋或地址（依序列出）。 */
    record Notice(SecurityEvent event, Instant at, List<Fact> facts) {}

    static final String SUMMARY_TITLE = "【事件摘要】以下由系統依實際發生的事件產生，與內文不一致時以這段為準。";
    static final String SUMMARY_END = "------------------------------";

    /**
     * 事件觸發：values 放該種信的欄位（客戶名稱、客戶編號、聯絡人由客戶資料自動帶入）。回傳有沒有產生。
     * 安全相關的信不能用這個產生（要附事件摘要）。
     */
    public boolean generate(MailType type, String institutionId, Map<String, String> values) {
        requireNotSecurity(type);
        String id = Ids.newId("mail");
        return create(type, institutionId, id, id, values, null);
    }

    /** 安全相關的信：除了範本欄位，另外帶事件發生的時間與這個事件的指紋、地址等，產生標籤與事件摘要。一定要有客戶。 */
    public boolean generate(SecurityEvent event, String institutionId, Instant at, Map<String, String> values, List<Fact> facts) {
        if (institutionId == null) throw new IllegalArgumentException(event.type().id() + " 一定要有客戶");
        String id = Ids.newId("mail");
        return create(event.type(), institutionId, id, id, values, new Notice(event, at, List.copyOf(facts)));
    }

    public boolean generateOnce(MailType type, String institutionId, String dedupeKey, Map<String, String> values) {
        requireNotSecurity(type);
        try {
            return Boolean.TRUE.equals(tx.execute(s -> create(type, institutionId, Ids.newId("mail"), dedupeKey, values, null)));
        } catch (DuplicateKeyException e) {
            return false;
        }
    }

    public static String taipeiTime(Instant at) {
        return TIME.format(at);
    }

    public static String formatFingerprint(String hex) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < hex.length(); i += 2) {
            if (i > 0) b.append(':');
            b.append(hex, i, Math.min(i + 2, hex.length()));
        }
        return b.toString();
    }

    public static List<String> unknownFields(MailType type, String... texts) {
        Set<String> unknown = new LinkedHashSet<>();
        for (String text : texts) {
            Matcher m = FIELD.matcher(text);
            while (m.find()) if (!type.placeholders().contains(m.group(1))) unknown.add(m.group(1));
        }
        return new ArrayList<>(unknown);
    }

    void seedTemplates() {
        for (MailType type : MailType.values()) {
            try {
                store.seed(type);
            } catch (DuplicateKeyException e) {
                LOG.info("通知信範本已由另一個實例建立：{}", type.id());
            }
        }
    }

    private static void requireNotSecurity(MailType type) {
        if (type.security()) throw new IllegalArgumentException(type.id() + " 是安全相關的信，要附事件摘要（SecurityEvent）");
    }

    private boolean create(MailType type, String institutionId, String id, String dedupeKey, Map<String, String> values, Notice notice) {
        Template t = findOrSeedTemplate(type);
        InstitutionInfo inst = institutionId == null ? null : store.institution(institutionId);
        if (institutionId != null && inst == null) throw new IllegalStateException("找不到客戶：" + institutionId);

        Map<String, String> all = fields(type, inst, values);
        Instant now = clock.instant();
        // 安全相關的信不看停用與「客戶技術聯絡人」的勾選：後台改不掉（見 MailTemplateService），這裡再擋一次，資料庫被直接改了也一樣寄
        if (!t.enabled() && !type.security()) {
            LOG.info("通知信已停用，不產生：{}", type.id());
            return false;
        }
        List<String> to = recipientsOf(type, t, inst, now);
        if (to.isEmpty()) {
            LOG.info("通知信沒有收件人，不產生：{}", type.id());
            return false;
        }
        String subject = render(t.subject(), all), body = render(t.body(), all);
        if (notice != null) {
            subject = tagged(notice.event(), subject);
            body = summary(notice, inst) + "\n\n" + body;
        }
        store.insertMessage(id, type.id(), institutionId, dedupeKey, subject(subject), body, now, to);
        if (smtp.enabled()) deliveries.insert(id, to, now);
        return true;
    }

    private Template findOrSeedTemplate(MailType type) {
        Template t = store.find(type.id());
        if (t != null) return t;
        store.seed(type);
        return store.find(type.id());
    }

    private Map<String, String> fields(MailType type, InstitutionInfo inst, Map<String, String> values) {
        Map<String, String> all = new LinkedHashMap<>();
        if (inst != null) {
            all.put("客戶名稱", inst.name());
            all.put("客戶編號", inst.code());
            all.put("聯絡人", inst.contactName());
        }
        all.keySet().retainAll(type.placeholders());
        for (String key : values.keySet()) {
            if (!type.placeholders().contains(key)) throw new IllegalArgumentException(type.id() + " 沒有欄位 " + key);
        }
        all.putAll(values);
        for (String key : type.placeholders()) {
            if (!all.containsKey(key)) throw new IllegalArgumentException(type.id() + " 缺少欄位 " + key);
        }
        return all;
    }

    /**
     * 客戶技術聯絡人（有勾選時；安全相關的信一定有）在前，聯絡 Email 剛改掉、還在冷卻期內的舊信箱（只有安全相關的信）其次，指定信箱在後。
     * 不分大小寫去重。
     */
    private List<String> recipientsOf(MailType type, Template t, InstitutionInfo inst, Instant now) {
        Map<String, String> byLower = new LinkedHashMap<>();
        if ((t.toInstitutionContact() || type.security()) && inst != null) byLower.putIfAbsent(inst.contactEmail().toLowerCase(), inst.contactEmail());
        if (type.security() && inst != null) {
            for (String email : store.previousContacts(inst.id(), now)) byLower.putIfAbsent(email.toLowerCase(), email);
        }
        for (String email : store.recipients(t.id())) byLower.putIfAbsent(email.toLowerCase(), email);
        return new ArrayList<>(byLower.values());
    }

    /** 主旨前面的事件標籤：「[憑證更換] 」加範本的主旨。過長時截掉的是後面，標籤一定留著。 */
    static String tagged(SecurityEvent event, String subject) {
        return "[" + event.tag() + "] " + subject;
    }

    /**
     * 內文最前面的事件摘要：標題、事件、客戶、時間、這個事件的指紋或地址，最後一行分隔線。
     * 值裡的換行換成空白（例如客戶自己填的停用原因），摘要每一行都是系統寫的，不會被值撐出假的一行。
     */
    static String summary(Notice n, InstitutionInfo inst) {
        List<String> lines = new ArrayList<>();
        lines.add(SUMMARY_TITLE);
        lines.add(line("事件", n.event().what()));
        lines.add(line("客戶", inst.name() + "（客戶編號 " + inst.code() + "）"));
        lines.add(line("時間", taipeiTime(n.at())));
        for (Fact f : n.facts()) lines.add(line(f.label(), f.value()));
        lines.add(SUMMARY_END);
        return String.join("\n", lines);
    }

    private static String line(String label, String value) {
        String v = value == null || value.isBlank() ? "（無）" : value.replaceAll("\\s*\\R+\\s*", " ").strip();
        return label + "：" + v;
    }

    static String render(String template, Map<String, String> values) {
        return FIELD.matcher(template).replaceAll(m -> {
            String v = values.get(m.group(1));
            return Matcher.quoteReplacement(v == null ? m.group() : v);
        });
    }

    /** 主旨是單行：代入的值裡若有換行（例如停用原因）換成空白；過長截斷，兩個資料庫的欄位都放得下（300 字、SQL Server 以 UTF-8 位元組算 900）。 */
    static String subject(String rendered) {
        String line = rendered.replaceAll("\\s*[\\r\\n]+\\s*", " ").strip();
        if (line.codePointCount(0, line.length()) <= SUBJECT_MAX && line.getBytes(StandardCharsets.UTF_8).length <= SUBJECT_MAX_BYTES) return line;
        StringBuilder out = new StringBuilder();
        int chars = 0, bytes = ELLIPSIS_UTF8_BYTES;
        for (int i = 0; i < line.length(); ) {
            int cp = line.codePointAt(i);
            int size = new String(Character.toChars(cp)).getBytes(StandardCharsets.UTF_8).length;
            if (chars + 1 >= SUBJECT_MAX || bytes + size > SUBJECT_MAX_BYTES) break;
            out.appendCodePoint(cp);
            chars++;
            bytes += size;
            i += Character.charCount(cp);
        }
        return out.append('…').toString();
    }
}
