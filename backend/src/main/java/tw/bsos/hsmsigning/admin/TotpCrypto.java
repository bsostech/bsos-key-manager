package tw.bsos.hsmsigning.admin;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 驗證器密鑰的加密保存（AES-256-GCM）：資料庫整個被讀走也拿不到明文，鑰匙只在設定（環境變數）裡。
 * 每次加密用新的隨機 nonce，存成 nonce‖密文‖tag；AAD 綁定用途與帳號，換一列貼上去會解不開。
 * 鑰匙沒設定或格式不對時服務直接啟動失敗，不拖到有人登入才出錯。
 */
@Component
public class TotpCrypto {
    /** 目前使用的鑰匙版本，存在資料表裡，日後換鑰匙時分辨舊密文。 */
    public static final int KEY_VERSION = 1;
    private static final int NONCE_BYTES = 12, TAG_BITS = 128;

    private final SecretKeySpec key;
    private final SecureRandom random = new SecureRandom();

    public TotpCrypto(@Value("${custody.admin.totp-encryption-key:}") String base64Key) {
        byte[] raw;
        try {
            raw = Base64.getDecoder().decode(base64Key.trim());
        } catch (IllegalArgumentException e) {
            raw = new byte[0];
        }
        if (raw.length != 32) {
            throw new IllegalStateException("custody.admin.totp-encryption-key（環境變數 CUSTODY_ADMIN_TOTP_KEY）必須是 Base64 編碼的 32 bytes 鑰匙");
        }
        this.key = new SecretKeySpec(raw, "AES");
    }

    public byte[] encrypt(String plaintext, String aad) {
        try {
            byte[] nonce = new byte[NONCE_BYTES];
            random.nextBytes(nonce);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, nonce));
            c.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
            byte[] ct = c.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            byte[] out = Arrays.copyOf(nonce, NONCE_BYTES + ct.length);
            System.arraycopy(ct, 0, out, NONCE_BYTES, ct.length);
            return out;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("驗證器密鑰加密失敗", e);
        }
    }

    public String decrypt(byte[] stored, String aad) {
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, Arrays.copyOfRange(stored, 0, NONCE_BYTES)));
            c.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
            return new String(c.doFinal(stored, NONCE_BYTES, stored.length - NONCE_BYTES), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | RuntimeException e) {
            throw new IllegalStateException("驗證器密鑰解密失敗（鑰匙不對或資料被改動）", e);
        }
    }
}
