package tw.bsos.hsmsigning.hsm;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;

import org.bouncycastle.asn1.x9.X9ECParameters;
import org.bouncycastle.asn1.x9.X9IntegerConverter;
import org.bouncycastle.crypto.ec.CustomNamedCurves;
import org.bouncycastle.jcajce.provider.digest.Keccak;
import org.bouncycastle.math.ec.ECAlgorithms;
import org.bouncycastle.math.ec.ECPoint;

/** secp256k1 的地址推導、簽章正規化（low-s，EIP-2）與恢復碼（v）。只處理公開資料，不碰私鑰。 */
public final class Secp256k1 {
    private static final X9ECParameters CURVE = CustomNamedCurves.getByName("secp256k1");
    private static final BigInteger N = CURVE.getN();
    private static final BigInteger HALF_N = N.shiftRight(1);
    private static final HexFormat HEX = HexFormat.of();

    private Secp256k1() {}

    /** 65 bytes 未壓縮公鑰 → 小寫 0x 地址。 */
    public static String address(byte[] publicKey) {
        if (publicKey.length != 65 || publicKey[0] != 4) throw new IllegalArgumentException("需為 65 bytes 未壓縮公鑰");
        byte[] hash = new Keccak.Digest256().digest(Arrays.copyOfRange(publicKey, 1, 65));
        return "0x" + HEX.formatHex(hash, 12, 32);
    }

    public static byte[] fromHex(String s) {
        return HEX.parseHex(s.startsWith("0x") ? s.substring(2) : s);
    }

    public static String toHex(byte[] b) {
        return "0x" + HEX.formatHex(b);
    }

    /**
     * 把 HSM 的原始簽章轉成客戶 API 的格式：s 正規化為低值那一半，並以已登記的公鑰找出恢復碼。
     * 兩種 v 都對不上公鑰就拋例外（HSM 或介接層回了不屬於這把金鑰的簽章）。
     */
    public static Signature encode(RawSignature raw, byte[] digest, byte[] publicKey) {
        int recId = recoveryId(raw, digest, publicKey);
        if (recId < 0) throw new IllegalStateException("簽章無法以登記的公鑰驗證");
        BigInteger r = raw.r();
        BigInteger s = lowS(raw.s());
        int v = 27 + recId;
        String rHex = "0x" + pad(r);
        String sHex = "0x" + pad(s);
        return new Signature(rHex, sHex, v, recId, rHex + pad(s) + HEX.formatHex(new byte[] {(byte) v}));
    }

    /** 簽章是不是這把公鑰的（沿用 HSM 既有金鑰前確認成對用）。r、s 超出範圍時拋 IllegalStateException：那是 HSM 的異常，不是不成對。 */
    public static boolean matches(RawSignature raw, byte[] digest, byte[] publicKey) {
        return recoveryId(raw, digest, publicKey) >= 0;
    }

    private static BigInteger lowS(BigInteger s) {
        return s.compareTo(HALF_N) > 0 ? N.subtract(s) : s;
    }

    /** 對得上公鑰的恢復碼（0 或 1），都對不上回 -1。 */
    private static int recoveryId(RawSignature raw, byte[] digest, byte[] publicKey) {
        if (!inRange(raw.r()) || !inRange(raw.s())) throw new IllegalStateException("HSM 回傳的簽章值異常：r、s 要在 1 到 N-1 之間");
        BigInteger s = lowS(raw.s());
        for (int recId = 0; recId < 2; recId++) {
            ECPoint q = recover(recId, digest, raw.r(), s);
            if (q != null && Arrays.equals(q.getEncoded(false), publicKey)) return recId;
        }
        return -1;
    }

    /** 由摘要與簽章還原簽名者的地址（等同 viem 的 recoverAddress）。 */
    public static String recoverAddress(byte[] digest, Signature signature) {
        ECPoint q = recover(signature.yParity(), digest, new BigInteger(1, fromHex(signature.r())), new BigInteger(1, fromHex(signature.s())));
        if (q == null) throw new IllegalArgumentException("簽章無法還原公鑰");
        return address(q.getEncoded(false));
    }

    /**
     * EIP-191（personal_sign）要簽的摘要：keccak256("\x19Ethereum Signed Message:\n" + 位元組數 + message)。
     * 簽核鎖的批准（簽名地址 20 bytes＋摘要 32 bytes）與綁定文字（UTF-8）都用它；加了前綴的簽章不會被當成交易簽章。
     */
    public static byte[] personalMessageHash(byte[] message) {
        byte[] prefix = ("\u0019Ethereum Signed Message:\n" + message.length).getBytes(StandardCharsets.US_ASCII);
        Keccak.Digest256 keccak = new Keccak.Digest256();
        keccak.update(prefix);
        keccak.update(message);
        return keccak.digest();
    }

    /**
     * 65 bytes 簽章（r ‖ s ‖ v，v 為 27／28 或 0／1，與錢包 personal_sign 的輸出相同）還原簽名者的小寫地址。
     * 長度不對、v 不合法、r 或 s 不在 1 到 N-1 之間、還原不出公鑰，都丟 IllegalArgumentException。
     * 不要求 low-s（與以太坊的 ecrecover 相同）：同一把私鑰的兩種寫法還原出同一個地址，計數以地址去重。
     */
    public static String recoverSigner(byte[] digest, byte[] signature) {
        if (signature.length != 65) throw new IllegalArgumentException("簽章需為 65 bytes");
        int v = signature[64] & 0xff;
        int recId = v >= 27 ? v - 27 : v;
        if (recId != 0 && recId != 1) throw new IllegalArgumentException("簽章的 v 需為 27、28、0 或 1");
        BigInteger r = new BigInteger(1, Arrays.copyOfRange(signature, 0, 32));
        BigInteger s = new BigInteger(1, Arrays.copyOfRange(signature, 32, 64));
        if (!inRange(r) || !inRange(s)) throw new IllegalArgumentException("簽章的 r、s 需在 1 到 N-1 之間");
        ECPoint q = recover(recId, digest, r, s);
        if (q == null || q.isInfinity()) throw new IllegalArgumentException("簽章無法還原公鑰");
        return address(q.getEncoded(false));
    }

    private static boolean inRange(BigInteger v) {
        return v.signum() > 0 && v.compareTo(N) < 0;
    }

    private static String pad(BigInteger v) {
        return "%064x".formatted(v);
    }

    private static ECPoint recover(int recId, byte[] digest, BigInteger r, BigInteger s) {
        BigInteger x = r.add(BigInteger.valueOf(recId / 2).multiply(N));
        if (x.compareTo(CURVE.getCurve().getField().getCharacteristic()) >= 0) return null;
        X9IntegerConverter conv = new X9IntegerConverter();
        byte[] enc = conv.integerToBytes(x, 1 + conv.getByteLength(CURVE.getCurve()));
        enc[0] = (byte) ((recId & 1) == 1 ? 3 : 2);
        ECPoint bigR;
        try {
            bigR = CURVE.getCurve().decodePoint(enc);
        } catch (IllegalArgumentException e) {
            return null;
        }
        if (!bigR.multiply(N).isInfinity()) return null;
        BigInteger e = new BigInteger(1, digest);
        BigInteger rInv = r.modInverse(N);
        BigInteger srInv = rInv.multiply(s).mod(N);
        BigInteger eInvrInv = rInv.multiply(BigInteger.ZERO.subtract(e).mod(N)).mod(N);
        return ECAlgorithms.sumOfTwoMultiplies(CURVE.getG(), eInvrInv, bigR, srInv).normalize();
    }
}
