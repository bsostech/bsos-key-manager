package tw.bsos.hsmsigning.api;

import java.util.regex.Pattern;

import tw.bsos.hsmsigning.change.PendingChangeStore;

/**
 * 呼叫紀錄的遮罩。紀錄保存期限內刪不掉也改不了，所以敏感內容在寫入前就要換掉；查詢、匯出、後台畫面看到的都是遮過的。
 * 遮哪些欄位、為什麼，見 docs/design.md「呼叫紀錄的遮罩」。
 */
final class CallLogMask {
    /** 整個欄位都不留時寫進紀錄的字樣。 */
    static final String MASKED = "（已遮罩）";

    /**
     * 完整或被截短的 API Key 明文；提示（ak_live_XXXX…XXXX）在前 4 碼之後就是「…」，不會比對到。
     * 網址是還沒解碼的，底線可能寫成 %5F（重複編碼時是 %255F）。
     */
    private static final Pattern API_KEY = Pattern.compile("(ak(?:_|%(?:25)*5[Ff])live(?:_|%(?:25)*5[Ff])[0-9A-Za-z]{4})[0-9A-Za-z]+");
    /**
     * 完整的啟用碼（字元集見 ActivationCodes，沒有 0、1、I、O）；連字號可能寫成 %2D。前面不能接著英數字，免得把客戶單號的一部分當成啟用碼；
     * 但前面是網址的 %XX（貼上時多了空白就是 %20）或 JSON 的跳脫字元（反斜線加 n 這類，或反斜線加 u 與 4 碼）時，照樣要比對到。
     */
    private static final Pattern ACTIVATION_CODE = Pattern.compile(
        "(?:(?<![0-9A-Za-z])|(?<=\\\\[nrtbf])|(?<=\\\\u[0-9a-f]{4})|(?<=%(?:25){0,3}[0-9a-f]{2}))ACT(?:(?:-|%(?:25)*2D)[A-HJ-NP-Z2-9]{4}){4}(?![0-9A-Za-z])",
        Pattern.CASE_INSENSITIVE);

    private CallLogMask() {}

    /**
     * 任何文字裡的 API Key 與啟用碼明文（客戶誤填在網址、客戶單號、Idempotency-Key 等處）。API Key 留前 4 碼，看得出是哪一把。
     * NUL 字元也在這裡換掉，紀錄才寫得進資料庫（{@link NulChar}）。
     */
    static String secrets(String text) {
        if (text == null) return null;
        return ACTIVATION_CODE.matcher(API_KEY.matcher(NulChar.visible(text)).replaceAll("$1…")).replaceAll("ACT-…");
    }

    /** 待生效變更的說明：移除簽核鎖位址的說明帶著管理員填的備註（常是簽核人員的姓名），只留位址；其他種類沒有自由文字。 */
    static String changeSummary(String kind, String summary) {
        int note = kind.equals(PendingChangeStore.SIGN_LOCK_KEY_REMOVE) ? summary.indexOf('（') : -1;
        return note < 0 ? summary : summary.substring(0, note) + MASKED;
    }
}
