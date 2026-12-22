package tw.bsos.hsmsigning.mail;

import java.util.List;

/** 主旨與內文的預設範本要與前端的 mock/mail-defaults.ts 同步。 */
public enum MailType {
    INSTITUTION_CREATED("institution-created", "客戶建立通知", "建立客戶後",
        "通知客戶技術聯絡人已完成建立，說明啟用流程；啟用碼與 API 文件另由服務窗口透過安全管道交付，不放在信中。",
        List.of("客戶名稱", "客戶編號", "聯絡人"), true,
        "【簽名服務】服務已完成建立（{{客戶名稱}}）",
        """
        {{聯絡人}} 您好：

        貴公司（{{客戶名稱}}，客戶編號 {{客戶編號}}）的簽名服務已完成建立。

        服務窗口將另行以安全管道交付一次性啟用碼與 API 文件，啟用碼自產生起 72 小時內有效，請在期限內依 API 文件「快速開始」以 POST /v1/activate 換取 API Key。

        若對流程有任何疑問，請與服務窗口聯繫。

        服務窗口"""),

    ACTIVATION_DONE("activation-done", "啟用完成通知", "客戶以啟用碼換取第一把 API Key 時",
        "告知客戶技術聯絡人啟用已完成（時間、來源 IP）。若非客戶所為，可及早發現啟用碼被他人使用。",
        List.of("客戶名稱", "時間", "來源IP", "API Key"), true,
        "【簽名服務】API Key 已啟用（{{客戶名稱}}）",
        """
        貴公司（{{客戶名稱}}）已於 {{時間}} 自來源 IP {{來源IP}} 以啟用碼換取 API Key（{{API Key}}）。

        若此次啟用並非貴公司所為，請立即聯繫服務窗口，我們會撤銷該 API Key 並重新產生啟用碼。

        服務窗口"""),

    ADDRESS_CHANGED("address-changed", "簽名地址變更", "變更客戶簽名地址時",
        "通知客戶技術聯絡人簽名地址已更換，舊地址不能再簽名，請更新系統設定並自行處理鏈上資產。",
        List.of("客戶名稱", "舊地址", "新地址", "時間"), true,
        "【簽名服務】簽名地址已變更（{{客戶名稱}}）",
        """
        貴公司（{{客戶名稱}}）的簽名地址已於 {{時間}} 變更：

        舊地址：{{舊地址}}（已停止簽名）
        新地址：{{新地址}}

        請更新貴公司系統中的簽名地址設定，並自行安排舊地址上鏈上資產的移轉。
        若貴公司未曾提出此需求，請立即與服務窗口聯繫。

        服務窗口"""),

    CERT_CHANGED("cert-changed", "客戶端憑證更換", "更換客戶的客戶端憑證時",
        "通知客戶技術聯絡人已登記新的客戶端憑證，舊憑證不再被接受。",
        List.of("客戶名稱", "憑證指紋", "到期日", "時間"), true,
        "【簽名服務】客戶端憑證已更換（{{客戶名稱}}）",
        """
        貴公司（{{客戶名稱}}）的客戶端憑證已於 {{時間}} 更換登記：

        新憑證指紋（SHA-256）：{{憑證指紋}}
        到期日：{{到期日}}

        自即時起，API 連線（含啟用）只接受新憑證；請更新貴公司系統的憑證設定。
        若貴公司未曾提出此需求，請立即與服務窗口聯繫。

        服務窗口"""),

    SIGN_LOCK_CHANGED("sign-lock-changed", "簽核鎖設定變更", "新增或移除簽核鎖位址、開啟或關閉簽核鎖時",
        "通知客戶技術聯絡人簽核鎖設定已變更，讓設定的異動有系統外的人知道；非客戶提出的變更可及早發現。",
        List.of("客戶名稱", "簽名地址", "變更內容", "時間"), true,
        "【簽名服務】簽核鎖設定變更（{{客戶名稱}}）",
        """
        貴公司（{{客戶名稱}}）簽名地址 {{簽名地址}} 的簽核鎖設定已於 {{時間}} 變更：

        {{變更內容}}

        變更後，此地址的簽名請求依新設定檢核簽核鎖簽名。
        若貴公司未曾提出此需求，請立即與服務窗口聯繫。

        服務窗口"""),

    CONTACT_EMAIL_CHANGED("contact-email-changed", "聯絡 Email 變更", "變更客戶的聯絡 Email 時",
        "同時寄給新、舊兩個信箱：聯絡 Email 被改掉時，原本的聯絡人仍會知道。舊信箱在冷卻期內繼續收到所有安全通知。",
        List.of("客戶名稱", "舊Email", "新Email", "時間", "續收期限"), true,
        "【簽名服務】聯絡 Email 已變更（{{客戶名稱}}）",
        """
        貴公司（{{客戶名稱}}）登記在本服務的聯絡 Email 已於 {{時間}} 變更：

        舊 Email：{{舊Email}}
        新 Email：{{新Email}}

        之後的通知信寄到新 Email；舊 Email 在 {{續收期限}} 前仍會收到簽名地址、憑證、API Key、簽核鎖等安全相關的通知信。
        若貴公司未曾提出此需求，請立即與服務窗口聯繫。

        服務窗口"""),

    CHANGE_PENDING("change-pending", "待生效變更通知", "管理員更換憑證、重新產生啟用碼、關閉簽核鎖或移除簽核鎖位址時（冷卻期過後才生效）",
        "這幾種變更可能讓別人拿到客戶的簽名能力，先通知客戶、冷卻期過後才生效。客戶可以用 API 提早同意；不是客戶提出的，客戶聯繫服務窗口取消。",
        List.of("客戶名稱", "客戶編號", "變更內容", "變更編號", "時間", "生效時間"), true,
        "【簽名服務】待生效的變更：{{變更內容}}（{{客戶名稱}}）",
        """
        本服務已於 {{時間}} 為貴公司（{{客戶名稱}}，客戶編號 {{客戶編號}}）登記一筆變更，將於 {{生效時間}} 生效：

        {{變更內容}}
        變更編號：{{變更編號}}

        若為貴公司提出的需求，可以等到生效時間，或以 API 提早同意（POST /v1/pending-changes/{{變更編號}}/approve，使用目前登記的客戶端憑證；簽名地址開啟簽核鎖時另附每一個簽核鎖的簽名），同意後立即生效。
        若貴公司未曾提出此需求，請立即與服務窗口聯繫，在生效前取消這筆變更。

        服務窗口"""),

    CHANGE_NOT_APPLIED("change-not-applied", "變更未生效通知", "待生效的變更被取消（服務窗口取消、被新的同類變更取代），或生效時條件已不成立而沒有生效時",
        "寄給收到「待生效變更通知」的同一批收件人：說明那筆變更不會生效與原因，客戶不用再等或提早同意；不是客戶預期的結果時可及早發現。",
        List.of("客戶名稱", "客戶編號", "變更內容", "變更編號", "結果", "原因", "時間"), true,
        "【簽名服務】變更未生效：{{變更內容}}（{{客戶名稱}}）",
        """
        貴公司（{{客戶名稱}}，客戶編號 {{客戶編號}}）先前通知的待生效變更已於 {{時間}} {{結果}}，不會生效：

        {{變更內容}}
        變更編號：{{變更編號}}
        原因：{{原因}}

        這筆變更不需要再同意。仍有需要時，請與服務窗口聯繫重新辦理；若對這個結果有疑問，請立即與服務窗口聯繫。

        服務窗口"""),

    CERT_EXPIRING("cert-expiring", "客戶端憑證即將到期", "到期前 30 天、7 天與到期當日各提醒一次，直到更換憑證",
        "提醒客戶技術聯絡人與服務窗口及早換發憑證；新憑證要等冷卻期才生效，憑證過期後該客戶所有 API 呼叫都會被拒絕。",
        List.of("客戶名稱", "到期日", "剩餘天數", "憑證指紋", "冷卻期"), true,
        "【簽名服務】客戶端憑證將於 {{到期日}} 到期（{{客戶名稱}}）",
        """
        貴公司（{{客戶名稱}}）登記在本服務的客戶端憑證將於 {{到期日}} 到期（剩餘 {{剩餘天數}} 天）。
        憑證指紋：{{憑證指紋}}

        到期後所有 API 呼叫都會被拒絕（403 CLIENT_CERT_EXPIRED）。請及早申請換發，並至少在到期前預留冷卻期（{{冷卻期}}）由服務窗口登記新憑證。
        新憑證登記後要等冷卻期過了才生效，這段期間舊憑證照常可用；也可以用舊憑證以 API 提早同意，做法見「待生效變更通知」。
        到期後才登記的話，要等冷卻期結束才能恢復呼叫。

        服務窗口"""),

    KEY_REVOKED("key-revoked", "API Key 撤銷與啟用碼重新產生", "撤銷 API Key 或重新產生啟用碼時",
        "通知客戶技術聯絡人哪一把 API Key 已失效、需改用新 API Key 或重新啟用。",
        List.of("客戶名稱", "操作", "API Key", "時間"), true,
        "【簽名服務】API Key 狀態變更（{{客戶名稱}}）",
        """
        貴公司（{{客戶名稱}}）的 API Key {{API Key}} 已於 {{時間}} 由本服務執行「{{操作}}」，該 API Key 自即時起失效。

        若為重新產生啟用碼，服務窗口將另行交付新的啟用碼，請依文件流程重新換取 API Key。
        若貴公司未曾提出此需求，請立即與服務窗口聯繫。

        服務窗口"""),

    INSTITUTION_STATUS("institution-status", "客戶停用與恢復", "停用或恢復客戶時（含客戶透過 API 自助凍結）",
        "通知客戶技術聯絡人服務狀態變更與原因，可另外指定稽核信箱收副本。",
        List.of("客戶名稱", "狀態", "時間", "原因"), true,
        "【簽名服務】服務狀態變更：{{狀態}}（{{客戶名稱}}）",
        """
        貴公司（{{客戶名稱}}）的簽名服務已於 {{時間}} {{狀態}}。
        原因：{{原因}}

        停用期間所有 API 呼叫將被拒絕（403 INSTITUTION_SUSPENDED），API Key 與地址均予保留。
        如有疑問，請與服務窗口聯繫。

        服務窗口"""),

    CALL_ANOMALY("call-anomaly", "呼叫異常警示", "每小時統計一次；該小時至少 15 次呼叫且伺服器錯誤（5xx）比例超過 10%，或被拒絕（401、403，例如金鑰已撤銷、憑證不符、IP 不在白名單）超過 10 次（預設，可由部署設定調整）；停用中的客戶不統計",
        "給維運人員的警示，附客戶名稱、期間與錯誤碼統計。",
        List.of("客戶名稱", "期間", "失敗率", "錯誤統計"), false,
        "【簽名服務】呼叫異常：{{客戶名稱}}（{{期間}}）",
        """
        客戶：{{客戶名稱}}
        期間：{{期間}}
        失敗率：{{失敗率}}
        錯誤統計：{{錯誤統計}}

        請至管理後台「客戶 API 呼叫紀錄」查看明細，必要時聯繫客戶或停用服務。"""),

    HSM_HEALTH("hsm-health", "HSM 連線異常", "連續 3 次健康檢查失敗",
        "給維運與值班人員的警示。",
        List.of("時間", "連續失敗次數"), false,
        "【簽名服務】HSM 連線異常（{{時間}}）",
        """
        HSM 健康檢查自 {{時間}} 起連續失敗 {{連續失敗次數}} 次，簽名服務可能中斷。
        請值班人員立即確認 HSM 與連線狀態。"""),

    SYSTEM_HEALTH("system-health", "系統檢查異常", "每日系統檢查有項目從正常變警告、從警告變嚴重，或超過 2 天沒有執行；同一項目同一等級只通知一次",
        "給維運與值班人員的警示：憑證、撤銷清單到期或磁碟、校時異常，處理不及會讓所有客戶連不上。",
        List.of("項目", "等級", "說明", "時間"), false,
        "【簽名服務】系統檢查異常：{{項目}}（{{等級}}）",
        """
        每日系統檢查於 {{時間}} 發現異常：

        項目：{{項目}}
        等級：{{等級}}
        說明：{{說明}}

        請值班人員登入管理後台確認並處理。""");

    private final String id;
    private final String label;
    private final String trigger;
    private final String description;
    private final List<String> placeholders;
    private final boolean toInstitutionContact;
    private final String subject;
    private final String body;

    MailType(String id, String label, String trigger, String description, List<String> placeholders, boolean toInstitutionContact, String subject, String body) {
        this.id = id;
        this.label = label;
        this.trigger = trigger;
        this.description = description;
        this.placeholders = placeholders;
        this.toInstitutionContact = toInstitutionContact;
        this.subject = subject;
        this.body = body;
    }

    public String id() {
        return id;
    }

    public String label() {
        return label;
    }

    public String trigger() {
        return trigger;
    }

    public String description() {
        return description;
    }

    public List<String> placeholders() {
        return placeholders;
    }

    public boolean defaultToInstitutionContact() {
        return toInstitutionContact;
    }

    public String subject() {
        return subject;
    }

    public String body() {
        return body;
    }

    /**
     * 安全相關的通知信：客戶的憑證、API Key、簽名地址、簽核鎖、服務狀態或聯絡 Email 變了。不能停用、一定寄給客戶技術聯絡人，
     * 改掉聯絡 Email 後舊信箱在冷卻期內也收得到；讓管理員沒辦法先關掉通知、再動客戶的簽名能力。
     */
    public boolean security() {
        return switch (this) {
            case ACTIVATION_DONE, ADDRESS_CHANGED, CERT_CHANGED, SIGN_LOCK_CHANGED, KEY_REVOKED, INSTITUTION_STATUS, CONTACT_EMAIL_CHANGED, CHANGE_PENDING,
                 CHANGE_NOT_APPLIED -> true;
            default -> false;
        };
    }

    public static MailType ofId(String id) {
        for (MailType t : values()) if (t.id.equals(id)) return t;
        return null;
    }
}
