package tw.bsos.hsmsigning.api;

import java.io.ByteArrayInputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.regex.Pattern;

/** 憑證 SHA-256 指紋正規化成後台登記的格式：大寫十六進位、無冒號。有的代理給 Base64，有的給十六進位。 */
public final class CertFingerprint {
    private static final Pattern HEX = Pattern.compile("^[0-9a-fA-F]{64}$");
    private static final Pattern BASE64 = Pattern.compile("^[A-Za-z0-9+/_-]{43}=?$");

    private CertFingerprint() {}

    /** 無法辨識（空白、長度不對）回 null。 */
    public static String normalize(String raw) {
        if (raw == null) return null;
        String t = raw.trim().replace(":", "").replace(" ", "");
        if (HEX.matcher(t).matches()) return t.toUpperCase();
        if (!BASE64.matcher(t).matches()) return null;  // 嚴格解碼：不容許夾雜其他字元
        try {
            byte[] decoded = Base64.getDecoder().decode(t.replace('-', '+').replace('_', '/'));
            return decoded.length == 32 ? HexFormat.of().withUpperCase().formatHex(decoded) : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * 閘道轉交整張憑證時，解出 DER 的 SHA-256 指紋與憑證本身的效期。收兩種寫法：nginx 的 {@code $ssl_client_escaped_cert}（URL 編碼的 PEM），
     * 與 RFC 9440 的 {@code :Base64 DER:}。解不開、不是單一一張 X.509 憑證回 null（當作沒有憑證）。
     */
    public static PresentedCert parseCertificate(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            String t = raw.trim();
            String base64 = t.length() > 1 && t.startsWith(":") && t.endsWith(":")
                ? t.substring(1, t.length() - 1)
                : URLDecoder.decode(t, StandardCharsets.UTF_8)
                    .replace("-----BEGIN CERTIFICATE-----", "")
                    .replace("-----END CERTIFICATE-----", "");
            byte[] der = Base64.getMimeDecoder().decode(base64);
            X509Certificate cert = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(der));
            if (!Arrays.equals(cert.getEncoded(), der)) return null;   // 後面夾帶其他資料，或不只一張
            String fingerprint = HexFormat.of().withUpperCase().formatHex(MessageDigest.getInstance("SHA-256").digest(der));
            return new PresentedCert(fingerprint, new PresentedCert.Validity(cert.getNotBefore().toInstant(), cert.getNotAfter().toInstant()));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            return null;
        }
    }
}
