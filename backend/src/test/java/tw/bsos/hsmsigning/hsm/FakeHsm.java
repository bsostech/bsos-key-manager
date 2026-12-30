package tw.bsos.hsmsigning.hsm;

import java.math.BigInteger;
import java.security.SecureRandom;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.bouncycastle.asn1.x9.X9ECParameters;
import org.bouncycastle.crypto.digests.SHA256Digest;
import org.bouncycastle.crypto.ec.CustomNamedCurves;
import org.bouncycastle.crypto.params.ECDomainParameters;
import org.bouncycastle.crypto.params.ECPrivateKeyParameters;
import org.bouncycastle.crypto.signers.ECDSASigner;
import org.bouncycastle.crypto.signers.HMacDSAKCalculator;

/**
 * 測試用 HSM：記憶體金鑰、真的 secp256k1 ECDSA。約一半的簽章故意回 high-s（仍是有效簽章），
 * 讓 low-s 正規化被測到。beforeSign 讓測試卡住，down 讓 HSM 失敗。
 */
public class FakeHsm implements HsmClient {
    public static final HsmInfo INFO = new HsmInfo("測試廠商", "FakeHsm", "1.0");
    static final X9ECParameters CURVE = CustomNamedCurves.getByName("secp256k1");
    private static final ECDomainParameters DOMAIN = new ECDomainParameters(CURVE.getCurve(), CURVE.getG(), CURVE.getN(), CURVE.getH());
    private final SecureRandom random = new SecureRandom();
    private final Map<String, BigInteger> keys = new ConcurrentHashMap<>();

    public final AtomicInteger signCalls = new AtomicInteger();
    public final AtomicInteger generateCalls = new AtomicInteger();
    public volatile Runnable beforeSign = () -> {};
    public volatile boolean down;
    /** 這些代號當作 HSM 裡有兩把同代號的金鑰。 */
    public final Set<String> duplicateLabels = ConcurrentHashMap.newKeySet();
    /** 這些代號當作 HSM 裡只剩私鑰、沒有公鑰：查公鑰找不到，要產生時又說已經有了。 */
    public final Set<String> privateKeyOnlyLabels = ConcurrentHashMap.newKeySet();
    /** 這些代號當作 HSM 裡只剩公鑰、沒有私鑰：查得到公鑰，簽名時找不到私鑰。 */
    public final Set<String> publicKeyOnlyLabels = ConcurrentHashMap.newKeySet();
    /** 這些代號的公鑰換成另一把的：查到的公鑰跟同代號的私鑰不是同一對。 */
    public final Map<String, byte[]> mismatchedPublicKeys = new ConcurrentHashMap<>();
    /** 這些代號的私鑰在，但不能簽名（像匯入時沒設 CKA_SIGN）。 */
    public final Set<String> unsignableLabels = ConcurrentHashMap.newKeySet();
    /** 這些代號簽名時回 r 為 0 的簽章（HSM 或介接層異常）。 */
    public final Set<String> brokenSignatureLabels = ConcurrentHashMap.newKeySet();
    /** 這些代號的公鑰不是 secp256k1 的點（像匯入了別條曲線的金鑰），真的 HSM 介接層會拋 HsmKeyUnusableException。 */
    public final Set<String> wrongCurveLabels = ConcurrentHashMap.newKeySet();

    @Override
    public HsmInfo health() {
        if (down) throw new HsmUnavailableException("HSM 連不上（測試）");
        return INFO;
    }

    @Override
    public byte[] generateKey(String label) {
        health();
        rejectDuplicate(label);
        if (privateKeyOnlyLabels.contains(label)) throw new HsmKeyExistsException(label);
        generateCalls.incrementAndGet();
        BigInteger d;
        do {
            d = new BigInteger(256, random);
        } while (d.signum() == 0 || d.compareTo(CURVE.getN()) >= 0);
        if (keys.putIfAbsent(label, d) != null) throw new HsmKeyExistsException(label);
        return CURVE.getG().multiply(d).getEncoded(false);
    }

    /** 跟真的 HSM 一樣：找代號時發現不只一把就拒絕，不猜用哪一把。 */
    private void rejectDuplicate(String label) {
        if (duplicateLabels.contains(label)) throw new HsmDuplicateLabelException(label);
    }

    /** 測試用：放入已知私鑰（等同匯入 HSM 的金鑰，不是 HSM 產生的），讓地址可以和公開的測試向量比對。 */
    public byte[] importKey(String label, BigInteger d) {
        keys.put(label, d);
        return CURVE.getG().multiply(d).getEncoded(false);
    }

    @Override
    public byte[] publicKey(String label) {
        health();
        rejectDuplicate(label);
        BigInteger d = keys.get(label);
        if (d == null || privateKeyOnlyLabels.contains(label)) throw new HsmKeyNotFoundException(label);
        if (wrongCurveLabels.contains(label)) throw new HsmKeyUnusableException(label, "公鑰不是 secp256k1 的點（測試）");
        byte[] other = mismatchedPublicKeys.get(label);
        return other != null ? other.clone() : CURVE.getG().multiply(d).getEncoded(false);
    }

    /** 測試用：把這個代號的金鑰與特殊狀態都清掉，後面的測試用到同一個代號時從頭來。 */
    public void forget(String label) {
        keys.remove(label);
        duplicateLabels.remove(label);
        privateKeyOnlyLabels.remove(label);
        publicKeyOnlyLabels.remove(label);
        mismatchedPublicKeys.remove(label);
        unsignableLabels.remove(label);
        brokenSignatureLabels.remove(label);
        wrongCurveLabels.remove(label);
    }

    @Override
    public RawSignature sign(String label, byte[] digest) {
        signCalls.incrementAndGet();
        beforeSign.run();
        health();
        BigInteger d = keys.get(label);
        if (d == null || publicKeyOnlyLabels.contains(label)) throw new HsmKeyNotFoundException(label);
        if (unsignableLabels.contains(label)) throw new HsmKeyUnusableException(label, "CKR_KEY_FUNCTION_NOT_PERMITTED（測試）");
        if (brokenSignatureLabels.contains(label)) return new RawSignature(BigInteger.ZERO, BigInteger.ONE);
        ECDSASigner signer = new ECDSASigner(new HMacDSAKCalculator(new SHA256Digest()));
        signer.init(true, new ECPrivateKeyParameters(d, DOMAIN));
        BigInteger[] rs = signer.generateSignature(digest);
        BigInteger s = random.nextBoolean() ? CURVE.getN().subtract(rs[1]) : rs[1];
        return new RawSignature(rs[0], s);
    }
}
