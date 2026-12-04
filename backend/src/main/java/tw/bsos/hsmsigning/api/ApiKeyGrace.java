package tw.bsos.hsmsigning.api;

import java.time.Instant;

/**
 * API Key 的寬限期什麼時候算結束，全服務只用這一條規則：資料列還是 grace、grace_until 早於現在。
 * 剛好等於現在還在寬限中，所以那一刻仍能呼叫。
 * 寬限期結束的 Key 不必等誰把資料列改掉，對外一律當成已撤銷。
 * SQL 裡同一條規則寫成 {@code status = 'grace' and grace_until < :now}，改這裡時一起改。
 */
public final class ApiKeyGrace {
    private ApiKeyGrace() {}

    public static boolean ended(String status, Instant graceUntil, Instant now) {
        return status.equals("grace") && graceUntil != null && graceUntil.isBefore(now);
    }
}
