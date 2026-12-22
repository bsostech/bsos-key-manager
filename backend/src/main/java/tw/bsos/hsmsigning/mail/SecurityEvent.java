package tw.bsos.hsmsigning.mail;

import java.util.Arrays;
import java.util.List;

/**
 * 安全通知（{@link MailType#security()}）的事件：寄出時主旨前面加的標籤與事件摘要的「事件」一行，由系統加在範本外面（{@link MailService}），
 * 管理員改範本拿不掉。同一種信可能有幾種事件（例如停用、恢復都寄「客戶停用與恢復」）。
 * 標籤與說明要與前端的 lib/mail-preview.ts 同步。
 */
public enum SecurityEvent {
    ACTIVATED(MailType.ACTIVATION_DONE, "啟用完成", "以啟用碼換取了 API Key"),
    ADDRESS_CHANGED(MailType.ADDRESS_CHANGED, "簽名地址變更", "簽名地址已變更，舊地址停止簽名"),
    CERT_CHANGED(MailType.CERT_CHANGED, "憑證更換", "客戶端憑證已更換，API 連線只接受新憑證"),
    SIGN_LOCK_CHANGED(MailType.SIGN_LOCK_CHANGED, "簽核鎖變更", "簽核鎖設定已變更"),
    API_KEY_REVOKED(MailType.KEY_REVOKED, "API Key 撤銷", "API Key 已撤銷"),
    ACTIVATION_REISSUED(MailType.KEY_REVOKED, "啟用碼重新產生", "已重新產生啟用碼，原有的 API Key 全部撤銷"),
    SUSPENDED(MailType.INSTITUTION_STATUS, "服務停用", "簽名服務已停用，所有 API 呼叫都會被拒絕"),
    RESUMED(MailType.INSTITUTION_STATUS, "服務恢復", "簽名服務已恢復"),
    CONTACT_EMAIL_CHANGED(MailType.CONTACT_EMAIL_CHANGED, "聯絡 Email 變更", "登記的聯絡 Email 已變更"),
    CHANGE_PENDING(MailType.CHANGE_PENDING, "待生效變更", "登記了一筆變更，冷卻期過後生效"),
    CHANGE_CANCELLED(MailType.CHANGE_NOT_APPLIED, "變更取消", "待生效的變更已取消，不會生效"),
    CHANGE_FAILED(MailType.CHANGE_NOT_APPLIED, "變更未生效", "待生效的變更在生效時條件已不成立，沒有生效");

    private final MailType type;
    private final String tag;
    private final String what;

    SecurityEvent(MailType type, String tag, String what) {
        this.type = type;
        this.tag = tag;
        this.what = what;
    }

    public MailType type() {
        return type;
    }

    /** 主旨前面的標籤，不含括號。 */
    public String tag() {
        return tag;
    }

    /** 事件摘要「事件」那一行。 */
    public String what() {
        return what;
    }

    public static List<SecurityEvent> of(MailType type) {
        return Arrays.stream(values()).filter(e -> e.type == type).toList();
    }
}
