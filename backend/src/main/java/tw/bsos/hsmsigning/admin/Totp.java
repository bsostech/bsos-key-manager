package tw.bsos.hsmsigning.admin;

import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * TOTP（RFC 6238）：驗證器 App 用的 6 位數一次性密碼，30 秒一組，HMAC-SHA1。
 * 允許前後各一組（±30 秒）的時鐘誤差；每一組只能用一次由呼叫端記住最後用過的組別（{@link #matchStep}）。
 */
public final class Totp {
    static final long STEP_MILLIS = 30_000;
    private static final String BASE32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
    private static final SecureRandom RANDOM = new SecureRandom();

    private Totp() {}

    /** 20 bytes 隨機密鑰，Base32 編碼（驗證器 App 掃描或手動輸入的格式）。 */
    public static String generateSecret() {
        byte[] bytes = new byte[20];
        RANDOM.nextBytes(bytes);
        return base32Encode(bytes);
    }

    public static long stepAt(long millis) {
        return Math.floorDiv(millis, STEP_MILLIS);
    }

    /** 某一組（step）的 6 位數；測試與驗證共用。 */
    public static String code(String secret, long step) {
        try {
            Mac mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(base32Decode(secret), "HmacSHA1"));
            byte[] h = mac.doFinal(ByteBuffer.allocate(8).putLong(step).array());
            int offset = h[h.length - 1] & 0x0f;
            int bin = ((h[offset] & 0x7f) << 24) | ((h[offset + 1] & 0xff) << 16) | ((h[offset + 2] & 0xff) << 8) | (h[offset + 3] & 0xff);
            return String.format("%06d", bin % 1_000_000);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 輸入的 6 位數對得上哪一組（前後各一組）就回那一組，都對不上回 -1。逐組比對不提早結束，比對本身用固定時間。 */
    public static long matchStep(String secret, String input, long nowMillis) {
        if (input == null || !input.matches("\\d{6}")) return -1;
        long now = stepAt(nowMillis), matched = -1;
        byte[] given = input.getBytes(StandardCharsets.US_ASCII);
        for (long s = now - 1; s <= now + 1; s++) {
            if (MessageDigest.isEqual(given, code(secret, s).getBytes(StandardCharsets.US_ASCII))) matched = s;
        }
        return matched;
    }

    public static String otpauthUri(String issuer, String account, String secret) {
        String label = URLEncoder.encode(issuer, StandardCharsets.UTF_8).replace("+", "%20") + ":" + URLEncoder.encode(account, StandardCharsets.UTF_8).replace("+", "%20");
        return "otpauth://totp/" + label + "?secret=" + secret + "&issuer=" + URLEncoder.encode(issuer, StandardCharsets.UTF_8).replace("+", "%20")
            + "&algorithm=SHA1&digits=6&period=30";
    }

    static String base32Encode(byte[] bytes) {
        StringBuilder out = new StringBuilder();
        int bits = 0, value = 0;
        for (byte b : bytes) {
            value = (value << 8) | (b & 0xff);
            bits += 8;
            while (bits >= 5) {
                out.append(BASE32.charAt((value >>> (bits - 5)) & 31));
                bits -= 5;
            }
        }
        if (bits > 0) out.append(BASE32.charAt((value << (5 - bits)) & 31));
        return out.toString();
    }

    static byte[] base32Decode(String s) {
        String clean = s.toUpperCase().replaceAll("[^A-Z2-7]", "");
        byte[] out = new byte[clean.length() * 5 / 8];
        int bits = 0, value = 0, idx = 0;
        for (char c : clean.toCharArray()) {
            value = (value << 5) | BASE32.indexOf(c);
            bits += 5;
            if (bits >= 8) {
                out[idx++] = (byte) ((value >>> (bits - 8)) & 0xff);
                bits -= 8;
            }
        }
        return out;
    }
}
