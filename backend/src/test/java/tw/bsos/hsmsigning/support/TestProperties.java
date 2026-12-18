package tw.bsos.hsmsigning.support;

import org.springframework.test.context.DynamicPropertyRegistry;

/** 每個啟動完整服務的測試都需要的設定：驗證器密鑰的加密鑰匙（沒設定服務不啟動）、關掉排程。測試專用，不是真的鑰匙。 */
public final class TestProperties {
    private TestProperties() {}

    /** 匯出筆數與紀錄計數的上限調得很低，超量的測試只要塞一點資料。 */
    public static void exportLimit(DynamicPropertyRegistry r) {
        r.add("custody.export.max-rows", () -> "50");
        r.add("custody.logs.max-count", () -> "50");
    }

    public static void adminKey(DynamicPropertyRegistry r) {
        r.add("custody.admin.totp-encryption-key", () -> "dGVzdC1vbmx5LWFkbWluLXRvdHAta2V5LTMyYnl0ZXM=");   // "test-only-admin-totp-key-32bytes"
        // 通知信的排程不在測試裡自己跑，由測試直接呼叫 MailJobs
        r.add("custody.mail.schedule.enabled", () -> "false");
        // 每日系統檢查也不跑（連啟動時的第一次都不跑），測試直接給結果（SystemHealth.record）或呼叫 SystemHealthChecker
        r.add("custody.health.schedule.enabled", () -> "false");
        // 冷卻期到了的變更也不自己套用，測試撥時鐘後直接呼叫 PendingChangeService.applyDue
        r.add("custody.security.schedule.enabled", () -> "false");
    }
}
