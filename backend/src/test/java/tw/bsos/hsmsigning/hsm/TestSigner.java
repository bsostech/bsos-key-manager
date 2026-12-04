package tw.bsos.hsmsigning.hsm;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;

import org.bouncycastle.crypto.digests.SHA256Digest;
import org.bouncycastle.crypto.params.ECDomainParameters;
import org.bouncycastle.crypto.params.ECPrivateKeyParameters;
import org.bouncycastle.crypto.signers.ECDSASigner;
import org.bouncycastle.crypto.signers.HMacDSAKCalculator;

/**
 * 測試用的簽核鎖：以已知私鑰做 EIP-191（personal_sign）簽名，等同錢包的 signMessage。
 * k 用 RFC 6979（與 viem／ethers 相同的確定性簽章），s 正規化為 low-s，所以同一把私鑰、同一段內容簽出來的簽章與錢包逐位元組相同。
 * 正式程式碼不碰私鑰；這個類別只在測試裡。
 */
public final class TestSigner {
    private static final ECDomainParameters DOMAIN = new ECDomainParameters(FakeHsm.CURVE.getCurve(), FakeHsm.CURVE.getG(), FakeHsm.CURVE.getN(), FakeHsm.CURVE.getH());

    private final BigInteger key;
    private final byte[] publicKey;

    public TestSigner(String privateKeyHex) {
        this(new BigInteger(1, Secp256k1.fromHex(privateKeyHex)));
    }

    public TestSigner(BigInteger key) {
        this.key = key;
        this.publicKey = FakeHsm.CURVE.getG().multiply(key).getEncoded(false);
    }

    /** 隨機的一把（測試要很多個不同的簽核鎖時用）。 */
    public static TestSigner random() {
        java.security.SecureRandom r = new java.security.SecureRandom();
        BigInteger d;
        do {
            d = new BigInteger(256, r);
        } while (d.signum() == 0 || d.compareTo(FakeHsm.CURVE.getN()) >= 0);
        return new TestSigner(d);
    }

    /** 小寫地址。 */
    public String address() {
        return Secp256k1.address(publicKey);
    }

    /** personal_sign 位元組（viem 的 signMessage({ message: { raw } })）：0x 開頭的 65 bytes，v 為 27／28。 */
    public String signBytes(byte[] message) {
        return signDigest(Secp256k1.personalMessageHash(message));
    }

    /** personal_sign 文字（viem 的 signMessage({ message: '…' })，UTF-8）。 */
    public String signText(String text) {
        return signBytes(text.getBytes(StandardCharsets.UTF_8));
    }

    private String signDigest(byte[] digest) {
        ECDSASigner signer = new ECDSASigner(new HMacDSAKCalculator(new SHA256Digest()));
        signer.init(true, new ECPrivateKeyParameters(key, DOMAIN));
        BigInteger[] rs = signer.generateSignature(digest);
        return Secp256k1.encode(new RawSignature(rs[0], rs[1]), digest, publicKey).hex();
    }
}
