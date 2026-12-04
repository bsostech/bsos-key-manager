package tw.bsos.hsmsigning.security;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.Locale;

/** 啟用碼的正規化：去空白、轉大寫（連字號保留）。後台產生時與客戶啟用時的雜湊輸入必須一致，所以只此一處。 */
public final class ActivationCodes {
    /** 啟用碼有效時間，從建立時間算起（不另存到期時間）。客戶啟用與後台顯示狀態都用這個值。 */
    public static final Duration TTL = Duration.ofHours(72);

    private static final String ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    private static final SecureRandom RANDOM = new SecureRandom();

    private ActivationCodes() {}

    /** 一次性啟用碼：ACT-XXXX-XXXX-XXXX-XXXX（4 組各 4 碼，約 80 bits）。 */
    public static String generate() {
        StringBuilder sb = new StringBuilder("ACT");
        for (int g = 0; g < 4; g++) {
            sb.append('-');
            for (int i = 0; i < 4; i++) sb.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
        }
        return sb.toString();
    }

    /** 提示與呼叫紀錄只露出最後 4 碼：ACT-…XXXX。 */
    public static String hint(String code) {
        return "ACT-…" + code.substring(code.length() - 4);
    }

    public static String normalize(String code) {
        return code.replaceAll("\\s+", "").toUpperCase(Locale.ROOT);
    }
}
