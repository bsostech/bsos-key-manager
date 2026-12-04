package tw.bsos.hsmsigning.api;

import java.security.SecureRandom;

/** 對外識別碼：前綴＋14 個小寫英數（約 70 bits 隨機）。 */
public final class Ids {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String ALPHABET = "0123456789abcdefghjkmnpqrstvwxyz";  // 與前端示範模式相同，去掉 i、l、o、u

    private Ids() {}

    public static String newId(String prefix) {
        return prefix + "_" + randomString(14);
    }

    public static String randomString(int length) {
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) sb.append(ALPHABET.charAt(RANDOM.nextInt(32)));
        return sb.toString();
    }
}
