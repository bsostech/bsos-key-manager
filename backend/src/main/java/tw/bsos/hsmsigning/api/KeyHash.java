package tw.bsos.hsmsigning.api;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** API Key 明文的儲存與查找格式：SHA-256 小寫十六進位。只此一處，雜湊方式不會兩邊不一致。 */
public final class KeyHash {
    private KeyHash() {}

    public static String of(String secret) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
