package tw.bsos.hsmsigning.api;

/**
 * 客戶送來的文字裡的 NUL 字元（U+0000，JSON 寫成反斜線加 u0000、網址寫成 %00）。PostgreSQL 的文字欄位不收，帶進 SQL 就報錯，
 * 連失敗的呼叫紀錄也寫不進去；所以輸入有 NUL 就拒絕，寫進呼叫紀錄的換成看得見的「␀」。
 */
final class NulChar {
    private NulChar() {}

    static void reject(String value, String field) {
        if (value != null && value.indexOf('\0') >= 0) throw new ApiException(400, "INVALID_REQUEST", field + " 不可含 NUL 字元");
    }

    /** 一個字元換一個字元：不會把 NUL 前後的文字接在一起，長度也不變。 */
    static String visible(String text) {
        return text.replace('\0', '␀');
    }
}
