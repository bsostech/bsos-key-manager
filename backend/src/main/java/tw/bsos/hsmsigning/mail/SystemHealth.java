package tw.bsos.hsmsigning.mail;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Component
public class SystemHealth {
    private static final ZoneId TAIPEI = ZoneId.of("Asia/Taipei");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<LinkedHashMap<String, Object>> FIELDS = new TypeReference<>() {};
    static final List<String> LEVELS = List.of("ok", "warning", "critical");

    public record Item(String key, String name, String level, Map<String, Object> fields) {}

    public record Result(String status, Instant checkedAt, List<Item> items) {
        public boolean readable() {
            return !"unreadable".equals(status);
        }
    }

    /** 超過這麼久沒有更新算逾時；畫面與信的文案寫「2 天」，所以不開放設定。 */
    static final Duration STALE_AFTER = Duration.ofHours(48);

    private final Path file;
    private final Clock clock;

    SystemHealth(@Value("${custody.health.file:/opt/hsm/data/health/status.json}") String file, Clock clock) {
        this.file = Path.of(file);
        this.clock = clock;
    }

    public Path file() {
        return file;
    }

    public Result read() {
        JsonNode root;
        try {
            root = JSON.readTree(Files.readString(file));
        } catch (IOException | JacksonException e) {
            return unreadable();
        }
        Instant checkedAt;
        try {
            checkedAt = Instant.parse(root.path("checkedAt").asString(""));
        } catch (DateTimeParseException e) {
            return unreadable();
        }
        JsonNode list = root.path("items");
        if (!list.isArray()) return unreadable();
        List<Item> items = new ArrayList<>();
        String worst = "ok";
        for (JsonNode n : list) {
            String key = n.path("key").asString("");
            String level = n.path("level").asString("");
            if (key.isEmpty() || !LEVELS.contains(level)) return unreadable();
            if (n.has("expiresAt")) {
                try {
                    Instant.parse(n.path("expiresAt").asString(""));
                } catch (DateTimeParseException e) {
                    return unreadable();
                }
            }
            Map<String, Object> fields = JSON.treeToValue(n, FIELDS);
            items.add(new Item(key, n.path("name").asString(key), level, fields));
            if (rank(level) > rank(worst)) worst = level;
        }
        boolean stale = checkedAt.plus(STALE_AFTER).isBefore(clock.instant());
        return new Result(stale ? "stale" : worst, checkedAt, items);
    }

    private static Result unreadable() {
        return new Result("unreadable", null, List.of());
    }

    static int rank(String level) {
        return LEVELS.indexOf(level);
    }

    /** 這一項的說明，與後台提示列相同（前端 lib/system-health.ts）：到期日、用量、時間偏差或錯誤訊息。 */
    static String detail(Item item) {
        Map<String, Object> f = item.fields();
        if (f.get("message") instanceof String m) return "：" + m;
        if (f.get("daysLeft") instanceof Number days && f.get("expiresAt") instanceof String at) {
            String day = LocalDate.ofInstant(Instant.parse(at), TAIPEI).toString();
            return days.longValue() < 0 ? "已於 " + day + " 到期" : "將於 " + day + " 到期，剩 " + days + " 天";
        }
        if (f.get("usedPercent") instanceof Number used) return "用量 " + used + "%";
        if (f.get("offsetSeconds") instanceof Number offset) {
            return "時間偏差 " + BigDecimal.valueOf(offset.doubleValue()).setScale(3, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString() + " 秒";
        }
        return "";
    }
}
