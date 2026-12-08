package tw.bsos.hsmsigning.health;

import java.util.Map;

import tw.bsos.hsmsigning.health.SystemHealth.Level;

/**
 * 每日系統檢查的一項：回等級與這一項另外的欄位，項目的 key 與名稱由 {@link SystemHealthChecker} 加上。
 * {@link #check()} 丟出任何例外（讀不到、格式不對、逾時）都由 {@link SystemHealthChecker} 記成嚴重，說明用 {@link #failureMessage()}，其他項照常跑。
 */
interface HealthCheck {
    String key();

    String name();

    /** 這一項出錯時的說明。 */
    String failureMessage();

    Outcome check() throws Exception;

    /** 一次檢查的結果：等級，加上 expiresAt 與 daysLeft、usedPercent、offsetSeconds 或 message 其中之一。 */
    record Outcome(Level level, Map<String, Object> fields) {
        static Outcome message(Level level, String message) {
            return new Outcome(level, Map.of("message", message));
        }
    }
}
