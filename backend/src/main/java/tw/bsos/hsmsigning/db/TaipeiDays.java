package tw.bsos.hsmsigning.db;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.regex.Pattern;

/**
 * 篩選用的日期：`YYYY-MM-DD` 是台北時間的整天（from 取當天 00:00，to 取當天最後一微秒（資料庫時間精度是微秒，這樣隔天零點之前沒有縫）），否則照 ISO 8601 帶時區的時間點。
 * 客戶 API 的簽名紀錄查詢與後台的紀錄查詢共用同一個規則。
 */
public final class TaipeiDays {
    private static final ZoneId TAIPEI = ZoneId.of("Asia/Taipei");
    private static final Pattern DAY = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}$");

    private TaipeiDays() {}

    /** 空白或 null 回 null；格式不對丟 {@link IllegalArgumentException}。 */
    public static Instant parse(String v, boolean end) {
        if (v == null || v.isBlank()) return null;
        try {
            if (DAY.matcher(v).matches()) {
                LocalDate day = LocalDate.parse(v);
                return end ? day.plusDays(1).atStartOfDay(TAIPEI).toInstant().minus(1, ChronoUnit.MICROS) : day.atStartOfDay(TAIPEI).toInstant();
            }
            return OffsetDateTime.parse(v).toInstant();
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("需為 YYYY-MM-DD 或 ISO 8601：" + v, e);
        }
    }
}
