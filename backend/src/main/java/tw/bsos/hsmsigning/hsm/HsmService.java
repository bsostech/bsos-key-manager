package tw.bsos.hsmsigning.hsm;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/**
 * HSM 介接層：在 {@link HsmClient} 之上統一處理逾時、地址推導與簽章格式。
 * 呼叫端（新增客戶、變更地址、簽名）只用這個類別，不直接碰 HsmClient。
 * HSM 在 timeout 內沒有回應，一律拋 {@link HsmUnavailableException}。
 */
public class HsmService implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(HsmService.class);
    /** 一般簽名只要幾十毫秒，超過 5 秒已屬異常；要比 Luna 客戶端自己的接收逾時（預設 20 秒）短，失敗時間才由本服務掌控。 */
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(5);

    private static final SecureRandom RANDOM = new SecureRandom();

    private final HsmClient client;
    private final Duration timeout;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private volatile HsmInfo info;

    public HsmService(HsmClient client) {
        this(client, DEFAULT_TIMEOUT);
    }

    public HsmService(HsmClient client, Duration timeout) {
        this.client = client;
        this.timeout = timeout;
    }

    /** 確認 HSM 可以服務，並記下它回報的廠商、型號與韌體版本（{@link #info()}）；失敗時保留上次記下的。 */
    public void health() {
        info = call(client::health);
    }

    /**
     * 最近一次健康檢查成功時 HSM 回報的資訊；還沒成功檢查過是 null。不會連到 HSM，所以 HSM 卡住時也馬上回。
     * 健康檢查由排程呼叫（MailScheduler，間隔是 custody.mail.hsm-check-seconds），關掉排程就一直是 null。
     */
    public HsmInfo info() {
        return info;
    }

    public HsmKey generateKey(String label) {
        return key(label, call(() -> client.generateKey(label)));
    }

    public HsmKey getKey(String label) {
        return key(label, call(() -> client.publicKey(label)));
    }

    /**
     * 沿用 HSM 裡已有的金鑰之前，確認同代號的私鑰在、而且跟 {@link #getKey} 拿到的公鑰是同一對：用私鑰簽一個隨機摘要，
     * 再用公鑰驗。用簽章驗而不比對 CKA_ID 或私鑰的 CKA_EC_POINT：本服務產生金鑰時不設 CKA_ID，匯入的金鑰也不一定有；
     * 私鑰上的 CKA_EC_POINT 不是 PKCS#11 標準屬性，各家 HSM 不一定有。簽得出來、驗得過才證明這把私鑰真的能替這個地址簽名。
     * 不看金鑰是不是 HSM 產生的（CKA_LOCAL 等）：有的部署用匯入的金鑰簽名。不符合拋 {@link HsmKeyPairException}。
     */
    public void requireKeyPair(HsmKey key) {
        byte[] digest = new byte[32];
        RANDOM.nextBytes(digest);
        RawSignature raw;
        try {
            raw = call(() -> client.sign(key.label(), digest));
        } catch (HsmKeyNotFoundException e) {
            throw new HsmKeyPairException(key.label(), HsmKeyPairException.Reason.PRIVATE_KEY_MISSING);
        } catch (HsmKeyUnusableException e) {
            throw new HsmKeyPairException(key.label(), HsmKeyPairException.Reason.NOT_SIGNABLE);
        }
        boolean pair;
        try {
            pair = Secp256k1.matches(raw, digest, Secp256k1.fromHex(key.publicKey()));
        } catch (IllegalStateException e) {
            // r、s 超出範圍是 HSM 或介接層的異常，不是這組金鑰的問題；呼叫端只回 503，原因要留在日誌
            LOG.warn("沿用前試簽 HSM 金鑰代號 {}：{}", key.label(), e.getMessage());
            throw new HsmUnavailableException(e.getMessage(), e);
        }
        if (!pair) throw new HsmKeyPairException(key.label(), HsmKeyPairException.Reason.MISMATCH);
    }

    /** 對 32 bytes 摘要簽名。publicKey 是這把金鑰已登記的公鑰（0x 十六進位），用來算恢復碼並確認簽章屬於這把金鑰。 */
    public Signature sign(String label, byte[] digest, String publicKey) {
        if (digest.length != 32) throw new IllegalArgumentException("摘要需為 32 bytes");
        RawSignature raw = call(() -> client.sign(label, digest));
        return Secp256k1.encode(raw, digest, Secp256k1.fromHex(publicKey));
    }

    private static HsmKey key(String label, byte[] publicKey) {
        return new HsmKey(label, Secp256k1.toHex(publicKey), Secp256k1.address(publicKey));
    }

    /** 關閉後不再接受呼叫，並中斷還在等 HSM 的請求。服務停止時呼叫。 */
    @Override
    public void close() {
        executor.shutdownNow();
    }

    private <T> T call(Supplier<T> action) {
        Future<T> future;
        try {
            // HSM 呼叫在另一條執行緒上跑，把請求編號帶過去，逾時與 HSM 錯誤的日誌才對得上請求
            Map<String, String> mdc = MDC.getCopyOfContextMap();
            future = executor.submit(() -> {
                if (mdc != null) MDC.setContextMap(mdc);
                try {
                    return action.get();
                } finally {
                    MDC.clear();
                }
            });
        } catch (RejectedExecutionException e) {
            throw new HsmUnavailableException("HSM 介接層已關閉", e);
        }
        try {
            return future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            // 連線沒斷、只是等不到回應時，介接層不會有任何錯誤日誌；這一行讓服務日誌看得到這次 503
            LOG.warn("HSM 在 {} 秒內沒有回應，回 HSM_UNAVAILABLE", timeout.toSeconds());
            throw new HsmUnavailableException("HSM 在 " + timeout.toSeconds() + " 秒內沒有回應", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new HsmUnavailableException("等待 HSM 時被中斷", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException r) throw r;
            throw new HsmUnavailableException("HSM 呼叫失敗", e.getCause());
        }
    }
}
