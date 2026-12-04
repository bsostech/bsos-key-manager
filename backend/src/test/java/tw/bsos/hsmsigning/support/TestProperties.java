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
        r.add("custody.health.file", () -> HEALTH_FILE.toString());
    }

    /** 系統檢查結果檔：每個 JVM 一個暫存位置，測試自己寫進要的內容。 */
    public static final java.nio.file.Path HEALTH_FILE = java.nio.file.Path.of(System.getProperty("java.io.tmpdir"), "hsm-health-test-" + ProcessHandle.current().pid(), "status.json");
}
