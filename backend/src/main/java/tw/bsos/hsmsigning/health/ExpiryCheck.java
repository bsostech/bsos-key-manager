package tw.bsos.hsmsigning.health;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;

import tw.bsos.hsmsigning.health.SystemHealth.Level;

/**
 * 憑證與撤銷清單的到期日，共用的部分：每次都重新讀檔，檔案換掉（包括用 mv 換）之後下一次檢查就讀到新的。
 * 一個檔案有多張時取最早到期的那張。剩餘天數向下取整（過期不到一天是 -1）；到期了（含正好到期）是嚴重，剩不到 30 天警告。
 */
abstract class ExpiryCheck implements HealthCheck {
    static final int WARN_DAYS = 30;

    private final String key;
    private final String name;
    private final Path file;
    private final Clock clock;

    ExpiryCheck(String key, String name, Path file, Clock clock) {
        this.key = key;
        this.name = name;
        this.file = file;
        this.clock = clock;
    }

    @Override
    public String key() {
        return key;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public String failureMessage() {
        return "讀不出到期日";
    }

    @Override
    public Outcome check() throws Exception {
        if (!Files.exists(file)) return Outcome.message(Level.CRITICAL, "檔案不存在");
        Instant at;
        try (InputStream in = Files.newInputStream(file)) {
            at = earliestExpiry(in).truncatedTo(ChronoUnit.SECONDS);
        }
        Instant now = clock.instant();
        long days = daysLeft(now, at);
        Level level = !at.isAfter(now) ? Level.CRITICAL : days < WARN_DAYS ? Level.WARNING : Level.OK;
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("expiresAt", at.toString());
        fields.put("daysLeft", days);
        return new Outcome(level, fields);
    }

    /** 到期前還有幾個整天，向下取整：還剩 1.5 天是 1，過期半天是 -1。 */
    static long daysLeft(Instant now, Instant at) {
        return Math.floorDiv(Duration.between(now, at).getSeconds(), 86_400);
    }

    /** 檔案裡最早的到期日；讀不出來（不是憑證、沒有任何一張）就丟例外。 */
    abstract Instant earliestExpiry(InputStream in) throws Exception;
}
