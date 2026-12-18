package tw.bsos.hsmsigning.security;

import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 冷卻期（custody.security.change-cooldown，預設 24 小時）：管理員一個人就能做、做完可能讓別人拿到客戶簽名能力的變更，
 * 先通知客戶，過了這段時間才生效；改掉客戶聯絡 Email 後，舊信箱在這段時間內繼續收安全通知。
 * 管理員是受信任的角色，冷卻期擋的是「只有管理員一個人」的情況：客戶來得及從通知信發現、請服務窗口取消。
 * 太短客戶來不及反應，所以最少 1 小時；最多 30 天。設錯服務不啟動。
 */
@Component
public class ChangeCooldown {
    static final Duration MIN = Duration.ofHours(1);
    static final Duration MAX = Duration.ofDays(30);

    private final Duration duration;

    ChangeCooldown(@Value("${custody.security.change-cooldown:24h}") Duration duration) {
        if (duration == null || duration.compareTo(MIN) < 0 || duration.compareTo(MAX) > 0) {
            throw new IllegalStateException("custody.security.change-cooldown 要在 1 小時到 30 天之間（例如 24h），目前是 " + duration);
        }
        this.duration = duration;
    }

    public Duration duration() {
        return duration;
    }

    /** 信裡與操作紀錄的寫法：48 小時以上的整天數寫「N 天」，其他寫「N 小時」（不足 1 小時的部分捨去）。 */
    public String label() {
        long hours = duration.toHours();
        return hours >= 48 && hours % 24 == 0 ? hours / 24 + " 天" : hours + " 小時";
    }
}
