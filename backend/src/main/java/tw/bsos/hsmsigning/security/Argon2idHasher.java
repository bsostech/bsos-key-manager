package tw.bsos.hsmsigning.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicLong;

import org.bouncycastle.crypto.generators.Argon2BytesGenerator;
import org.bouncycastle.crypto.params.Argon2Parameters;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 啟用碼、備援碼等低熵祕密的雜湊：argon2id，PHC 字串（含參數與鹽）。
 * 驗證時參數取自字串本身，所以日後調整成本不影響既有的雜湊。
 */
@Component
public class Argon2idHasher {
    private static final int HASH_BYTES = 32;
    private static final int SALT_BYTES = 16;
    private static final Base64.Encoder B64 = Base64.getEncoder().withoutPadding();

    private final SecureRandom random = new SecureRandom();
    private final int memoryKb;
    private final int iterations;
    private final AtomicLong verifications = new AtomicLong();

    public Argon2idHasher(@Value("${custody.argon2.memory-kb:65536}") int memoryKb,
                          @Value("${custody.argon2.iterations:3}") int iterations) {
        this.memoryKb = memoryKb;
        this.iterations = iterations;
    }

    public String hash(String secret) {
        byte[] salt = new byte[SALT_BYTES];
        random.nextBytes(salt);
        byte[] out = derive(secret, salt, memoryKb, iterations, 1);
        return "$argon2id$v=19$m=%d,t=%d,p=1$%s$%s".formatted(memoryKb, iterations, B64.encodeToString(salt), B64.encodeToString(out));
    }

    /** 格式不對一律回 false，不丟例外。 */
    public boolean verify(String secret, String phc) {
        verifications.incrementAndGet();
        try {
            String[] p = phc.split("\\$");
            if (p.length != 6 || !p[1].equals("argon2id") || !p[2].equals("v=19")) return false;
            int m = 0, t = 0, par = 0;
            for (String kv : p[3].split(",")) {
                String[] x = kv.split("=");
                switch (x[0]) {
                    case "m" -> m = Integer.parseInt(x[1]);
                    case "t" -> t = Integer.parseInt(x[1]);
                    case "p" -> par = Integer.parseInt(x[1]);
                    default -> { return false; }
                }
            }
            // 參數取自資料庫字串：被竄改的一列不能讓 JVM 配置出超大的記憶體
            if (m < 8 || m > Math.max(memoryKb, 65536) * 4 || t < 1 || t > 10 || par != 1) return false;
            byte[] expected = Base64.getDecoder().decode(p[5]);
            byte[] actual = derive(secret, Base64.getDecoder().decode(p[4]), m, t, par);
            return MessageDigest.isEqual(expected, actual);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** 已做過的比對次數，測試用來確認「前面的檢查沒過就不做慢雜湊」。 */
    public long verifications() {
        return verifications.get();
    }

    private static byte[] derive(String secret, byte[] salt, int memoryKb, int iterations, int parallelism) {
        Argon2Parameters params = new Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
            .withVersion(Argon2Parameters.ARGON2_VERSION_13).withSalt(salt)
            .withMemoryAsKB(memoryKb).withIterations(iterations).withParallelism(parallelism).build();
        Argon2BytesGenerator gen = new Argon2BytesGenerator();
        gen.init(params);
        byte[] out = new byte[HASH_BYTES];
        gen.generateBytes(secret.getBytes(StandardCharsets.UTF_8), out);
        return out;
    }
}
