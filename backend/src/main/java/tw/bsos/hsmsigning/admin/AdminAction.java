package tw.bsos.hsmsigning.admin;

/**
 * 管理員操作紀錄的操作類別。資料庫存英文代碼（{@link #name()}），畫面與 CSV 匯出由後端對應成中文（{@link #label()}）。
 * 寫操作紀錄只收這個列舉：新增一種操作就必須補上中文名稱，漏補編譯不過。
 */
public enum AdminAction {
    LOGIN("登入"),
    LOGIN_FAILED("登入失敗"),
    LOGOUT("登出"),
    PASSWORD_CHANGE("變更密碼"),
    MFA_ENROLL("綁定驗證器"),
    MFA_RESET("重新綁定驗證器"),
    /** 首次綁定驗證器時產生的第一套救援信封；之後換新（含重新綁定驗證器）都是 RESCUE_REGENERATE。 */
    RESCUE_ISSUE("產生救援信封"),
    RESCUE_REGENERATE("重新產生救援信封"),
    BACKUP_CODE_LOGIN("以備援碼登入"),
    PASSWORD_RESET("以密碼重設碼重設密碼"),
    ADMIN_SEED("建立管理員帳號"),
    /** 部署設定關掉備援管理員時，作廢它的登入要件（AdminBootstrap）。 */
    ADMIN_DISABLE("停用管理員帳號"),
    CUSTOMER_CREATE("新增客戶"),
    CUSTOMER_UPDATE("編輯客戶資料"),
    CUSTOMER_SUSPEND("停用客戶"),
    CUSTOMER_RESUME("恢復客戶"),
    CLIENT_CERT_REGISTER("登記客戶端憑證"),
    CLIENT_CERT_REPLACE("更換客戶端憑證"),
    ADDRESS_ADD("新增簽名地址"),
    ADDRESS_CHANGE("變更簽名地址"),
    /** 新增客戶或變更地址時，HSM 裡已有同代號的金鑰（先前沒寫進資料庫留下的，或事先匯入的），確認成對後沿用。 */
    HSM_KEY_REUSE("沿用既有金鑰"),
    ACTIVATION_CODE_ISSUE("產生啟用碼"),
    API_KEY_REVOKE("撤銷 API Key"),
    IP_ALLOWLIST_UPDATE("更新 IP 白名單"),
    CALL_LOG_EXPORT("匯出呼叫紀錄"),
    ADMIN_LOG_EXPORT("匯出操作紀錄"),
    MAIL_DELIVERY_EXPORT("匯出通知信寄送紀錄"),
    MAIL_NOTIFICATION_UPDATE("更新郵件通知"),
    MAIL_TEST_SEND("寄測試信"),
    SIGN_LOCK_KEY_ADD("新增簽核鎖位址"),
    SIGN_LOCK_KEY_REMOVE("移除簽核鎖位址"),
    SIGN_LOCK_ENABLE("開啟簽核鎖"),
    SIGN_LOCK_DISABLE("關閉簽核鎖"),
    /** 取消冷卻期內、還沒生效的變更（換憑證、重發啟用碼、關閉簽核鎖、移除簽核鎖位址）。 */
    PENDING_CHANGE_CANCEL("取消待生效的變更");

    private final String label;

    AdminAction(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }

    /** 資料庫裡的代碼對得上就回列舉，對不上（退回前一版時，新版寫入的代碼）回 null，顯示時退回原本的代碼。 */
    public static AdminAction ofCode(String code) {
        try {
            return code == null ? null : valueOf(code);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
