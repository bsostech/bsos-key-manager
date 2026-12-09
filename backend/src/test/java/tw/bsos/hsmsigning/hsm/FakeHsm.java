package tw.bsos.hsmsigning.hsm;

import java.math.BigInteger;
import java.security.SecureRandom;
import java.util.Map;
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

    @Override
    public HsmInfo health() {
        if (down) throw new HsmUnavailableException("HSM 連不上（測試）");
        return INFO;
    }

    @Override
    public byte[] generateKey(String label) {
        health();
        generateCalls.incrementAndGet();
        BigInteger d;
        do {
            d = new BigInteger(256, random);
        } while (d.signum() == 0 || d.compareTo(CURVE.getN()) >= 0);
        if (keys.putIfAbsent(label, d) != null) throw new IllegalStateException("代號重複 " + label);
        return CURVE.getG().multiply(d).getEncoded(false);
    }

    /** 測試用：放入已知私鑰，讓地址可以和公開的測試向量比對。 */
    byte[] importKey(String label, BigInteger d) {
        keys.put(label, d);
        return CURVE.getG().multiply(d).getEncoded(false);
    }

    @Override
    public byte[] publicKey(String label) {
        health();
        BigInteger d = keys.get(label);
        if (d == null) throw new HsmKeyNotFoundException(label);
        return CURVE.getG().multiply(d).getEncoded(false);
    }

    @Override
    public RawSignature sign(String label, byte[] digest) {
        signCalls.incrementAndGet();
        beforeSign.run();
        health();
        BigInteger d = keys.get(label);
        if (d == null) throw new HsmKeyNotFoundException(label);
        ECDSASigner signer = new ECDSASigner(new HMacDSAKCalculator(new SHA256Digest()));
        signer.init(true, new ECPrivateKeyParameters(d, DOMAIN));
        BigInteger[] rs = signer.generateSignature(digest);
        BigInteger s = random.nextBoolean() ? CURVE.getN().subtract(rs[1]) : rs[1];
        return new RawSignature(rs[0], s);
    }
}
