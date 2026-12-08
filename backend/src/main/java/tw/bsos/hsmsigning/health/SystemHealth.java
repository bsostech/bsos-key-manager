package tw.bsos.hsmsigning.health;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.springframework.stereotype.Component;

/**
 * 每日系統檢查最近一次跑完的結果，只放記憶體：{@link SystemHealthChecker} 每次跑完整批換上，後台頁首的提示列與每小時的「系統檢查異常」信讀它。
 * 服務重啟後要等第一次檢查跑完才有結果（平常在開始接請求之前就跑完）。多個服務實例各自檢查、各自放。
 */
@Component
public class SystemHealth {
    private static final ZoneId TAIPEI = ZoneId.of("Asia/Taipei");

    /** 一項的等級，由輕到重。API 與 system_health_level 表裡寫小寫（ok、warning、critical）。 */
    public enum Level {
        OK, WARNING, CRITICAL;

        public String code() {
            return name().toLowerCase(Locale.ROOT);
        }

        public static Level of(String code) {
            return valueOf(code.toUpperCase(Locale.ROOT));
        }
    }

    /** 一項的結果。fields 是依項目另外有的欄位：expiresAt 與 daysLeft、usedPercent、offsetSeconds 或 message。 */
    public record Item(String key, String name, Level level, Map<String, Object> fields) {
        public Item {
            fields = Collections.unmodifiableMap(new LinkedHashMap<>(fields));
        }
    }

    /** status：所有項目中最嚴重的等級（小寫）；最近一次跑完超過 48 小時，或服務啟動後還沒跑完過（checkedAt 是 null），是 stale。 */
    public record Result(String status, Instant checkedAt, List<Item> items) {}

    /** 超過這麼久沒有跑完算逾時；畫面與信的文案寫「2 天」，所以不開放設定。 */
    public static final Duration STALE_AFTER = Duration.ofHours(48);

    private record Snapshot(Instant checkedAt, List<Item> items) {}

    private final Clock clock;
    private final Instant startedAt;
    private volatile Snapshot latest;

    public SystemHealth(Clock clock) {
        this.clock = clock;
        this.startedAt = clock.instant();
    }

    /** 服務啟動的時間：還沒跑完第一次檢查時，「系統檢查異常」信從這個時間算逾時。 */
    public Instant startedAt() {
        return startedAt;
    }

    /** 換上一次跑完的結果；checkedAt 是跑完的時間。 */
    public void record(Instant checkedAt, List<Item> items) {
        latest = new Snapshot(checkedAt, List.copyOf(items));
    }

    public Result read() {
        Snapshot s = latest;
        if (s == null) return new Result("stale", null, List.of());
        Level worst = Level.OK;
        for (Item item : s.items()) if (item.level().compareTo(worst) > 0) worst = item.level();
        boolean stale = s.checkedAt().plus(STALE_AFTER).isBefore(clock.instant());
        return new Result(stale ? "stale" : worst.code(), s.checkedAt(), s.items());
    }

    /** 這一項的說明，與後台提示列相同（前端 lib/system-health.ts）：到期日、用量、時間偏差或錯誤訊息。 */
    public static String detail(Item item) {
        Map<String, Object> f = item.fields();
        if (f.get("message") instanceof String m) return "：" + m;
        if (f.get("daysLeft") instanceof Number days && f.get("expiresAt") instanceof String at) {
            String day = LocalDate.ofInstant(Instant.parse(at), TAIPEI).toString();
            return days.longValue() < 0 ? "已於 " + day + " 到期" : "將於 " + day + " 到期，剩 " + days + " 天";
        }
        if (f.get("usedPercent") instanceof Number used) return "用量 " + used + "%";
        if (f.get("offsetSeconds") instanceof Number offset) {
            return "時間偏差 " + BigDecimal.valueOf(offset.doubleValue()).stripTrailingZeros().toPlainString() + " 秒";
        }
        return "";
    }

    /** 同 {@link #detail}，前面不帶「：」：通知信的「說明」與日誌用。 */
    public static String description(Item item) {
        return detail(item).replaceFirst("^：", "");
    }
}
