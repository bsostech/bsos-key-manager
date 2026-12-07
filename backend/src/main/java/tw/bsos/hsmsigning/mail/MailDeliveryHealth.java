package tw.bsos.hsmsigning.mail;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.stereotype.Component;

/**
 * 後台頁首的「通知信寄送」狀態。只給 GET /admin/system-health 用，跟主機的每日系統檢查分開：不進 items、不算進 status、
 * 不受檢查時間與逾時影響，也不會產生「系統檢查異常」信（SMTP 壞了的時候寄信通知也寄不出去）。寄信功能關閉時是 null。
 * <ul>
 *   <li>嚴重：有信超過 1 小時還沒寄出。</li>
 *   <li>警告：有信超過 5 分鐘還沒寄出，或最近 24 小時有寄送失敗。</li>
 * </ul>
 */
@Component
public class MailDeliveryHealth {
    static final Duration WARNING_AFTER = Duration.ofMinutes(5);
    static final Duration CRITICAL_AFTER = Duration.ofHours(1);
    static final Duration FAILED_WITHIN = Duration.ofHours(24);

    private final MailDeliveryStore store;
    private final SmtpSettings settings;
    private final Clock clock;

    MailDeliveryHealth(MailDeliveryStore store, SmtpSettings settings, Clock clock) {
        this.store = store;
        this.settings = settings;
        this.clock = clock;
    }

    public Map<String, Object> read() {
        if (!settings.enabled()) return null;
        Instant now = clock.instant();
        MailDeliveryStore.Pending pending = store.pending();
        long failed = store.failedSince(now.minus(FAILED_WITHIN));
        Duration age = pending.oldestCreatedAt() == null ? Duration.ZERO : Duration.between(pending.oldestCreatedAt(), now);
        String level = age.compareTo(CRITICAL_AFTER) > 0 ? "critical" : age.compareTo(WARNING_AFTER) > 0 || failed > 0 ? "warning" : "ok";
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("level", level);
        m.put("pending", pending.count());
        m.put("oldestPendingAt", pending.oldestCreatedAt() == null ? null : pending.oldestCreatedAt().toString());
        m.put("failedLast24h", failed);
        // 有信卡超過 5 分鐘：前端據此決定提示文字與「查看寄送紀錄」預帶哪個狀態，門檻只在後端
        m.put("overdue", age.compareTo(WARNING_AFTER) > 0);
        return m;
    }
}
