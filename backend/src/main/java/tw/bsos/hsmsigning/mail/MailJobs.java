package tw.bsos.hsmsigning.mail;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import tw.bsos.hsmsigning.health.SystemHealth;
import tw.bsos.hsmsigning.health.SystemHealth.Level;
import tw.bsos.hsmsigning.hsm.HsmService;
import tw.bsos.hsmsigning.mail.MailStore.CallStats;
import tw.bsos.hsmsigning.mail.MailStore.CertRow;
import tw.bsos.hsmsigning.mail.MailStore.ErrorCount;
import tw.bsos.hsmsigning.security.ChangeCooldown;

@Service
public class MailJobs {
    private static final Logger LOG = LoggerFactory.getLogger(MailJobs.class);
    private static final ZoneId TAIPEI = ZoneId.of("Asia/Taipei");
    static final int MIN_CALLS = 15;
    static final int FAILURE_PERCENT = 10;
    static final int HSM_FAILURES = 3;
    static final int LOOKBACK_HOURS = 3;

    private final MailStore store;
    private final MailService mail;
    private final HsmService hsm;
    private final SystemHealth health;
    private final Clock clock;
    private final ChangeCooldown cooldown;
    private final int[] certReminderDays;
    private final int deniedLimit;

    // HSM 連續失敗的狀態只放記憶體：重啟後重新數，最多多一封
    // 多個服務實例各數各的，各自產生一封；要合併時改成放資料庫
    private int hsmFailures;
    private Instant hsmFailingSince;
    private boolean hsmAlerted;

    MailJobs(MailStore store, MailService mail, ObjectProvider<HsmService> hsm, SystemHealth health, Clock clock, ChangeCooldown cooldown,
             @Value("${custody.mail.cert-reminder-days:30,7,0}") int[] certReminderDays,
             @Value("${custody.mail.call-anomaly.denied-limit:10}") int deniedLimit) {
        this.store = store;
        this.mail = mail;
        this.hsm = hsm.getIfAvailable();
        this.health = health;
        this.clock = clock;
        this.cooldown = cooldown;
        this.certReminderDays = normalizeDays(certReminderDays);
        this.deniedLimit = checkDeniedLimit(deniedLimit);
    }

    public static int[] normalizeDays(int[] days) {
        if (days == null || days.length == 0) throw new IllegalArgumentException("custody.mail.cert-reminder-days 至少要有一個天數");
        for (int d : days) if (d < 0) throw new IllegalArgumentException("custody.mail.cert-reminder-days 不可為負數：" + d);
        return java.util.Arrays.stream(days).distinct().sorted().toArray();
    }

    public static int checkDeniedLimit(int limit) {
        if (limit < 1) throw new IllegalArgumentException("custody.mail.call-anomaly.denied-limit 至少要 1：" + limit);
        return limit;
    }

    public int checkCertExpiry() {
        Instant now = clock.instant();
        LocalDate today = LocalDate.ofInstant(now, TAIPEI);
        int generated = 0;
        for (CertRow cert : store.activeInstitutionCerts()) {
            LocalDate expires = LocalDate.ofInstant(cert.expiresAt(), TAIPEI);
            long remaining = ChronoUnit.DAYS.between(today, expires);
            if (remaining < 0) continue;
            int threshold = -1;
            for (int days : certReminderDays) {
                if (days >= remaining) {
                    threshold = days;
                    break;
                }
            }
            if (threshold < 0) continue;
            Map<String, String> values = new LinkedHashMap<>();
            values.put("到期日", expires.toString());
            values.put("剩餘天數", String.valueOf(remaining));
            values.put("憑證指紋", MailService.formatFingerprint(cert.fingerprint()));
            values.put("冷卻期", cooldown.label());   // 新憑證登記後要等這麼久才生效，信裡提醒客戶預留
            String key = "cert:" + cert.institutionId() + ":" + cert.fingerprint() + ":" + expires + ":" + threshold;
            if (mail.generateOnce(MailType.CERT_EXPIRING, cert.institutionId(), key, values)) generated++;
        }
        return generated;
    }

    /** 呼叫異常：系統端失敗的比例或被拒絕的次數超過門檻，每家客戶每個台北整點窗口最多一封。規則與理由見 docs/design.md「呼叫異常怎麼判斷」。 */
    public int checkCallAnomaly() {
        Instant end = clock.instant().truncatedTo(ChronoUnit.HOURS);
        int generated = 0;
        for (int k = LOOKBACK_HOURS; k >= 1; k--) {
            Instant from = end.minus(k, ChronoUnit.HOURS);
            for (CallStats s : store.callStats(from, from.plus(1, ChronoUnit.HOURS))) {
                boolean rateHigh = s.total() >= MIN_CALLS && s.serverErrors() * 100 > s.total() * FAILURE_PERCENT;
                boolean deniedHigh = s.denied() > deniedLimit;
                if (!rateHigh && !deniedHigh) continue;
                Map<String, String> values = new LinkedHashMap<>();
                values.put("期間", period(from));
                values.put("失敗率", failureRate(s));
                values.put("錯誤統計", errors(store.errorCounts(s.institutionId(), from, from.plus(1, ChronoUnit.HOURS))));
                if (mail.generateOnce(MailType.CALL_ANOMALY, s.institutionId(), "anomaly:" + s.institutionId() + ":" + from, values)) generated++;
            }
        }
        return generated;
    }

    private static String period(Instant from) {
        String start = MailService.taipeiTime(from);
        return start.substring(0, 16) + "～" + MailService.taipeiTime(from.plus(1, ChronoUnit.HOURS)).substring(11, 16);
    }

    private static String failureRate(CallStats s) {
        if (s.total() < MIN_CALLS) return "呼叫數未達 " + MIN_CALLS + " 次，不計失敗率（共 " + s.total() + " 次）";
        BigDecimal pct = BigDecimal.valueOf(s.serverErrors() * 100.0 / s.total()).setScale(1, RoundingMode.HALF_UP).stripTrailingZeros();
        return pct.toPlainString() + "%（失敗 " + s.serverErrors() + " 次，共 " + s.total() + " 次）";
    }

    private static String errors(List<ErrorCount> counts) {
        return counts.isEmpty() ? "（無）" : counts.stream().map(c -> c.errorCode() + " " + c.count() + " 次").collect(Collectors.joining("、"));
    }

    static final String STALE_ITEM_KEY = "stale";

    public synchronized int checkSystemHealth() {
        Instant now = clock.instant();
        Map<String, String> before = store.healthLevels();
        SystemHealth.Result r = health.read();
        if (r.checkedAt() == null) {
            // 服務啟動後還沒跑完第一次檢查：平常在開始接請求之前就跑完，只有關掉排程或第一次卡住時會到這裡。
            // 從啟動算起超過 48 小時還是沒有結果，跟逾時一樣產生一封
            Instant started = health.startedAt();
            if (!started.plus(SystemHealth.STALE_AFTER).isBefore(now)) {
                LOG.info("還沒有系統檢查結果，這次不判斷");
                return 0;
            }
            String at = MailService.taipeiTime(started).substring(0, 16);
            return escalate(before, STALE_ITEM_KEY, Level.WARNING, "系統檢查", "逾時", "服務啟動後一直沒有跑完系統檢查（啟動時間：" + at + "）", "started:" + started, now, now) ? 1 : 0;
        }
        int generated = 0;
        boolean stale = "stale".equals(r.status());
        String last = MailService.taipeiTime(r.checkedAt()).substring(0, 16);
        if (escalate(before, STALE_ITEM_KEY, stale ? Level.WARNING : Level.OK, "系統檢查", "逾時", "已超過 2 天沒有執行（最近一次：" + last + "）", r.checkedAt().toString(), r.checkedAt(), now)) generated++;
        for (SystemHealth.Item item : r.items()) {
            String label = item.level() == Level.CRITICAL ? "嚴重" : "警告";
            if (escalate(before, item.key(), item.level(), item.name(), label, SystemHealth.description(item), r.checkedAt().toString(), r.checkedAt(), now)) generated++;
        }
        return generated;
    }

    /**
     * 一項的等級比上次嚴重就產生一封；不論有沒有產生都記下這次的等級（降回正常就重設，之後再變差會再產生）。
     * 信被停用或沒有收件人時不補發：等級已經記下，與事件觸發的信相同。
     */
    private boolean escalate(Map<String, String> before, String key, Level level, String name, String label, String detail, String dedupeSuffix, Instant when, Instant now) {
        Level prev = Level.of(before.getOrDefault(key, Level.OK.code()));
        boolean made = false;
        if (level.compareTo(prev) > 0) {
            Map<String, String> values = new LinkedHashMap<>();
            values.put("項目", name);
            values.put("等級", label);
            values.put("說明", detail);
            values.put("時間", MailService.taipeiTime(when));
            made = mail.generateOnce(MailType.SYSTEM_HEALTH, null, "health:" + key + ":" + level.code() + ":" + dedupeSuffix, values);
        }
        if (!level.code().equals(before.get(key))) store.saveHealthLevel(key, level.code(), now);
        return made;
    }

    public synchronized boolean checkHsm() {
        if (hsm == null) return false;
        Instant now = clock.instant();
        try {
            hsm.health();
            hsmFailures = 0;
            hsmFailingSince = null;
            hsmAlerted = false;
            return false;
        } catch (RuntimeException e) {
            LOG.warn("HSM 健康檢查失敗（連續第 {} 次）：{}", hsmFailures + 1, e.getMessage());
            if (hsmFailures == 0) hsmFailingSince = now;
            hsmFailures++;
        }
        if (hsmFailures < HSM_FAILURES || hsmAlerted) return false;
        Map<String, String> values = new LinkedHashMap<>();
        values.put("時間", MailService.taipeiTime(hsmFailingSince));
        values.put("連續失敗次數", String.valueOf(hsmFailures));
        // 信被停用或沒有收件人時沒有產生，下一次檢查再試：管理員在中斷期間補上收件人也收得到
        hsmAlerted = mail.generateOnce(MailType.HSM_HEALTH, null, "hsm:" + hsmFailingSince, values);
        return hsmAlerted;
    }
}
