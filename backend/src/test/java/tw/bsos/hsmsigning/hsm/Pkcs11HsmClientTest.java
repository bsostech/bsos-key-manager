package tw.bsos.hsmsigning.hsm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKA_CLASS;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKA_DECRYPT;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKA_DERIVE;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKA_EC_PARAMS;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKA_EC_POINT;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKA_EXTRACTABLE;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKA_KEY_TYPE;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKA_LABEL;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKA_LOCAL;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKA_MODIFIABLE;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKA_PRIVATE;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKA_SENSITIVE;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKA_SIGN;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKA_TOKEN;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKA_UNWRAP;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKA_VALUE;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKA_VERIFY;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKF_RW_SESSION;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKF_SERIAL_SESSION;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKK_EC;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKO_PRIVATE_KEY;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKO_PUBLIC_KEY;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKU_USER;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import sun.security.pkcs11.wrapper.CK_ATTRIBUTE;
import sun.security.pkcs11.wrapper.CK_C_INITIALIZE_ARGS;
import sun.security.pkcs11.wrapper.PKCS11;
import sun.security.pkcs11.wrapper.PKCS11Exception;
import sun.security.pkcs11.wrapper.PKCS11Exception.RV;


/**
 * 用 SoftHSM2（開源的軟體 PKCS#11）測 {@link Pkcs11HsmClient}：Luna 走的是同一套 PKCS#11 呼叫。
 * 沒裝 SoftHSM2 就略過（macOS：brew install softhsm；Ubuntu：apt install softhsm2；路徑不同時設 SOFTHSM2_LIB）。
 * SoftHSM2 讀環境變數 SOFTHSM2_CONF 找設定檔，由 pom.xml 的 surefire 設到 target/softhsm2.conf，這裡負責寫出來。
 */
class Pkcs11HsmClientTest {
    private static final String PIN = "1234";
    private static final BigInteger HALF_N = FakeHsm.CURVE.getN().shiftRight(1);
    private static String lib;
    private static long slot;
    private static long otherSlot;
    private static Pkcs11HsmClient client;

    @BeforeAll
    static void setUp() throws Exception {
        lib = Stream.of(System.getenv("SOFTHSM2_LIB"), "/opt/homebrew/lib/softhsm/libsofthsm2.so",
                "/usr/local/lib/softhsm/libsofthsm2.so", "/usr/lib/softhsm/libsofthsm2.so")
            .filter(p -> p != null && Files.exists(Path.of(p))).findFirst().orElse(null);
        String conf = System.getenv("SOFTHSM2_CONF");
        assumeTrue(lib != null && conf != null, "沒有 SoftHSM2，略過 PKCS#11 測試");
        Path tokens = Path.of(conf).resolveSibling("softhsm-tokens");
        if (Files.exists(tokens)) try (Stream<Path> s = Files.walk(tokens)) {
            s.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
        }
        Files.createDirectories(tokens);
        Files.writeString(Path.of(conf), "directories.tokendir = " + tokens + "\nobjectstore.backend = file\n");
        slot = initToken("pkcs11-client-test");
        otherSlot = initToken("wrong-pin");   // 登入狀態是整個程式共用的，測錯 PIN 要用另一個分割區
        client = new Pkcs11HsmClient(lib, slot, PIN.toCharArray());
    }

    @AfterAll
    static void tearDown() {
        if (client != null) client.close();
    }

    private static long initToken(String label) throws Exception {
        Process p = new ProcessBuilder("softhsm2-util", "--init-token", "--free", "--label", label, "--pin", PIN, "--so-pin", "5678")
            .redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor()).as(out).isZero();
        Matcher m = Pattern.compile("reassigned to slot (\\d+)").matcher(out);
        assertThat(m.find()).as(out).isTrue();
        return Long.parseLong(m.group(1));
    }

    @Test
    void 產生金鑰回傳未壓縮公鑰_查得到同一把_私鑰不可匯出且只能簽名_公私鑰都不可修改() throws Exception {
        byte[] pub = client.generateKey("KM-SIGN-IN-0001-1");
        assertThat(pub).hasSize(65);
        assertThat(pub[0]).isEqualTo((byte) 0x04);
        assertThat(client.publicKey("KM-SIGN-IN-0001-1")).isEqualTo(pub);

        PKCS11 p = PKCS11.getInstance(lib, "C_GetFunctionList", new CK_C_INITIALIZE_ARGS(), false);
        long s = p.C_OpenSession(slot, CKF_SERIAL_SESSION, null, null);
        try {
            p.C_FindObjectsInit(s, new CK_ATTRIBUTE[] {new CK_ATTRIBUTE(CKA_CLASS, CKO_PRIVATE_KEY),
                new CK_ATTRIBUTE(CKA_LABEL, "KM-SIGN-IN-0001-1".getBytes(StandardCharsets.UTF_8))});
            long[] keys = p.C_FindObjects(s, 2);
            p.C_FindObjectsFinal(s);
            assertThat(keys).hasSize(1);
            CK_ATTRIBUTE[] a = {new CK_ATTRIBUTE(CKA_EXTRACTABLE), new CK_ATTRIBUTE(CKA_SENSITIVE), new CK_ATTRIBUTE(CKA_MODIFIABLE)};
            p.C_GetAttributeValue(s, keys[0], a);
            assertThat(a[0].getBoolean()).as("可匯出").isFalse();
            assertThat(a[1].getBoolean()).as("敏感").isTrue();
            assertThat(a[2].getBoolean()).as("可修改").isFalse();
            CK_ATTRIBUTE[] only = {new CK_ATTRIBUTE(CKA_DERIVE), new CK_ATTRIBUTE(CKA_DECRYPT), new CK_ATTRIBUTE(CKA_UNWRAP)};
            p.C_GetAttributeValue(s, keys[0], only);
            assertThat(only).as("只能簽名：不能衍生、解密、解開別的金鑰").allSatisfy(x -> assertThat(x.getBoolean()).isFalse());

            // 分割區可能與別的服務共用：公鑰也不可修改，代號改不掉
            p.C_FindObjectsInit(s, new CK_ATTRIBUTE[] {new CK_ATTRIBUTE(CKA_CLASS, CKO_PUBLIC_KEY),
                new CK_ATTRIBUTE(CKA_LABEL, "KM-SIGN-IN-0001-1".getBytes(StandardCharsets.UTF_8))});
            long[] pubs = p.C_FindObjects(s, 2);
            p.C_FindObjectsFinal(s);
            assertThat(pubs).hasSize(1);
            CK_ATTRIBUTE[] b = {new CK_ATTRIBUTE(CKA_MODIFIABLE)};
            p.C_GetAttributeValue(s, pubs[0], b);
            assertThat(b[0].getBoolean()).as("公鑰可修改").isFalse();
        } finally {
            p.C_CloseSession(s);
        }
    }

    @Test
    void 經HsmService簽名_low_s且算回的地址等於金鑰地址() {
        HsmService hsm = new HsmService(client);
        HsmKey key = hsm.generateKey("KM-SIGN-IN-0002-1");
        for (int i = 0; i < 20; i++) {
            byte[] digest = new byte[32];
            new SecureRandom().nextBytes(digest);
            Signature sig = hsm.sign(key.label(), digest, key.publicKey());
            assertThat(new BigInteger(1, HexFormat.of().parseHex(sig.s().substring(2)))).isLessThanOrEqualTo(HALF_N);
            assertThat(Secp256k1.recoverAddress(digest, sig)).isEqualTo(key.address());
        }
    }

    @Test
    void 代號重複就拒絕_不產生第二把() {
        client.generateKey("KM-SIGN-IN-0003-1");
        assertThatThrownBy(() -> client.generateKey("KM-SIGN-IN-0003-1")).isInstanceOf(HsmKeyExistsException.class);
    }

    @Test
    void 同代號有兩把公鑰_不猜用哪一把() throws Exception {
        String label = "KM-SIGN-IN-0010-1";
        client.generateKey(label);
        onPublicKey(label, (p, s, h) -> p.C_CopyObject(s, h, new CK_ATTRIBUTE[0]));   // 複製出第二把同代號的公鑰
        assertThatThrownBy(() -> client.publicKey(label)).isInstanceOf(HsmDuplicateLabelException.class).hasMessageContaining(label);
    }

    @Test
    void 只剩私鑰_查公鑰找不到_產生時說已有() throws Exception {
        String label = "KM-SIGN-IN-0011-1";
        client.generateKey(label);
        onPublicKey(label, (p, s, h) -> p.C_DestroyObject(s, h));
        assertThatThrownBy(() -> client.publicKey(label)).isInstanceOf(HsmKeyNotFoundException.class);
        assertThatThrownBy(() -> client.generateKey(label)).isInstanceOf(HsmKeyExistsException.class).hasMessageContaining(label);
    }

    @Test
    void 沿用前確認成對_自己產生的金鑰通過() {
        HsmService hsm = new HsmService(client);
        HsmKey key = hsm.generateKey("KM-SIGN-IN-0020-1");
        hsm.requireKeyPair(hsm.getKey(key.label()));
    }

    @Test
    void 沿用前確認成對_只有公鑰沒有私鑰就拒絕() throws Exception {
        String label = "KM-SIGN-IN-0021-1";
        HsmService hsm = new HsmService(client);
        hsm.generateKey(label);
        onObject(CKO_PRIVATE_KEY, label, (p, s, h) -> p.C_DestroyObject(s, h));
        HsmKey key = hsm.getKey(label);
        assertThatThrownBy(() -> hsm.requireKeyPair(key)).isInstanceOfSatisfying(HsmKeyPairException.class,
            e -> assertThat(e.reason()).isEqualTo(HsmKeyPairException.Reason.PRIVATE_KEY_MISSING));
    }

    @Test
    void 沿用前確認成對_公鑰換成別把的就拒絕() throws Exception {
        String label = "KM-SIGN-IN-0022-1";
        HsmService hsm = new HsmService(client);
        hsm.generateKey(label);
        byte[] other = client.generateKey("KM-SIGN-IN-0022-OTHER");
        onPublicKey(label, (p, s, h) -> p.C_DestroyObject(s, h));
        withLogin((p, s, h) -> p.C_CreateObject(s, publicKeyTemplate(label, other)));
        HsmKey key = hsm.getKey(label);
        assertThat(key.address()).isEqualTo(Secp256k1.address(other));
        assertThatThrownBy(() -> hsm.requireKeyPair(key)).isInstanceOfSatisfying(HsmKeyPairException.class,
            e -> assertThat(e.reason()).isEqualTo(HsmKeyPairException.Reason.MISMATCH));
    }

    @Test
    void 沿用前確認成對_私鑰不能簽名就拒絕_不當成HSM暫時不能用() throws Exception {
        // 像匯入時沒給簽名權限：真的 HSM 在 C_SignInit 回 CKR_KEY_FUNCTION_NOT_PERMITTED
        String label = "KM-SIGN-IN-0024-1";
        BigInteger d = new BigInteger(1, HexFormat.of().parseHex("8da4ef21b864d2cc526dbdb2a120bd2874c36c9d0a1fb7f8c63d7f7a8b41de8f"));
        byte[] pub = FakeHsm.CURVE.getG().multiply(d).getEncoded(false);
        withLogin((p, s, h) -> {
            p.C_CreateObject(s, new CK_ATTRIBUTE[] {
                new CK_ATTRIBUTE(CKA_CLASS, CKO_PRIVATE_KEY), new CK_ATTRIBUTE(CKA_KEY_TYPE, CKK_EC), new CK_ATTRIBUTE(CKA_TOKEN, true),
                new CK_ATTRIBUTE(CKA_PRIVATE, true), new CK_ATTRIBUTE(CKA_SENSITIVE, true), new CK_ATTRIBUTE(CKA_SIGN, false),
                new CK_ATTRIBUTE(CKA_EC_PARAMS, SECP256K1), new CK_ATTRIBUTE(CKA_VALUE, unsigned32(d)),
                new CK_ATTRIBUTE(CKA_LABEL, label.getBytes(StandardCharsets.UTF_8))});
            p.C_CreateObject(s, publicKeyTemplate(label, pub));
        });
        HsmService hsm = new HsmService(client);
        HsmKey key = hsm.getKey(label);
        assertThatThrownBy(() -> hsm.requireKeyPair(key)).isInstanceOfSatisfying(HsmKeyPairException.class,
            e -> assertThat(e.reason()).isEqualTo(HsmKeyPairException.Reason.NOT_SIGNABLE));
        // 一般簽名照舊當成 HSM 不能用（子類別），呼叫端不受影響
        assertThatThrownBy(() -> hsm.sign(label, new byte[32], key.publicKey())).isInstanceOf(HsmUnavailableException.class)
            .isInstanceOf(HsmKeyUnusableException.class);
    }

    @Test
    void 公鑰不是secp256k1的點_當成這把金鑰不能用_不是HSM暫時不能用() throws Exception {
        // 匯入了別條曲線（P-384）的公鑰：CKA_EC_POINT 是 97 bytes 的點
        String label = "KM-SIGN-IN-0025-1";
        byte[] p384 = {0x06, 0x05, 0x2B, (byte) 0x81, 0x04, 0x00, 0x22};
        byte[] der = new byte[99];
        der[0] = 0x04;
        der[1] = 0x61;
        der[2] = 0x04;
        for (int i = 3; i < der.length; i++) der[i] = (byte) i;
        withLogin((p, s, h) -> p.C_CreateObject(s, new CK_ATTRIBUTE[] {
            new CK_ATTRIBUTE(CKA_CLASS, CKO_PUBLIC_KEY), new CK_ATTRIBUTE(CKA_KEY_TYPE, CKK_EC), new CK_ATTRIBUTE(CKA_TOKEN, true),
            new CK_ATTRIBUTE(CKA_VERIFY, true), new CK_ATTRIBUTE(CKA_EC_PARAMS, p384), new CK_ATTRIBUTE(CKA_EC_POINT, der),
            new CK_ATTRIBUTE(CKA_LABEL, label.getBytes(StandardCharsets.UTF_8))}));
        HsmService hsm = new HsmService(client);
        assertThatThrownBy(() -> hsm.getKey(label)).isInstanceOf(HsmKeyUnusableException.class).hasMessageContaining(label);
    }

    @Test
    void 沿用前確認成對_匯入的金鑰不是HSM產生的_成對就照常通過() throws Exception {
        String label = "KM-SIGN-IN-0023-1";
        BigInteger d = new BigInteger(1, HexFormat.of().parseHex("4c0883a69102937d6231471b5dbb6204fe5129617082792ae468d01a3f362318"));
        byte[] pub = FakeHsm.CURVE.getG().multiply(d).getEncoded(false);
        withLogin((p, s, h) -> {
            p.C_CreateObject(s, new CK_ATTRIBUTE[] {
                new CK_ATTRIBUTE(CKA_CLASS, CKO_PRIVATE_KEY), new CK_ATTRIBUTE(CKA_KEY_TYPE, CKK_EC), new CK_ATTRIBUTE(CKA_TOKEN, true),
                new CK_ATTRIBUTE(CKA_PRIVATE, true), new CK_ATTRIBUTE(CKA_SENSITIVE, true), new CK_ATTRIBUTE(CKA_SIGN, true),
                new CK_ATTRIBUTE(CKA_EC_PARAMS, SECP256K1), new CK_ATTRIBUTE(CKA_VALUE, unsigned32(d)),
                new CK_ATTRIBUTE(CKA_LABEL, label.getBytes(StandardCharsets.UTF_8))});
            p.C_CreateObject(s, publicKeyTemplate(label, pub));
        });
        onObject(CKO_PRIVATE_KEY, label, (p, s, h) -> {
            CK_ATTRIBUTE[] a = {new CK_ATTRIBUTE(CKA_LOCAL)};
            p.C_GetAttributeValue(s, h, a);
            assertThat(a[0].getBoolean()).as("匯入的金鑰不是 HSM 產生的").isFalse();
        });
        HsmService hsm = new HsmService(client);
        HsmKey key = hsm.getKey(label);
        assertThat(key.address()).isEqualTo(Secp256k1.address(pub));
        hsm.requireKeyPair(key);
    }

    private static final byte[] SECP256K1 = {0x06, 0x05, 0x2B, (byte) 0x81, 0x04, 0x00, 0x0A};

    private static CK_ATTRIBUTE[] publicKeyTemplate(String label, byte[] point) {
        byte[] der = new byte[67];
        der[0] = 0x04;
        der[1] = 0x41;
        System.arraycopy(point, 0, der, 2, 65);
        return new CK_ATTRIBUTE[] {
            new CK_ATTRIBUTE(CKA_CLASS, CKO_PUBLIC_KEY), new CK_ATTRIBUTE(CKA_KEY_TYPE, CKK_EC), new CK_ATTRIBUTE(CKA_TOKEN, true),
            new CK_ATTRIBUTE(CKA_VERIFY, true), new CK_ATTRIBUTE(CKA_EC_PARAMS, SECP256K1), new CK_ATTRIBUTE(CKA_EC_POINT, der),
            new CK_ATTRIBUTE(CKA_LABEL, label.getBytes(StandardCharsets.UTF_8))};
    }

    private static byte[] unsigned32(BigInteger d) {
        byte[] b = d.toByteArray(), out = new byte[32];
        System.arraycopy(b, Math.max(0, b.length - 32), out, Math.max(0, 32 - b.length), Math.min(32, b.length));
        return out;
    }

    /** 以已登入的 session 直接對 HSM 動手（登入狀態整個程式共用，client 已登入時沿用，不登出）。 */
    private static void withLogin(ObjectAction action) throws Exception {
        PKCS11 p = PKCS11.getInstance(lib, "C_GetFunctionList", new CK_C_INITIALIZE_ARGS(), false);
        long s = p.C_OpenSession(slot, CKF_SERIAL_SESSION | CKF_RW_SESSION, null, null);
        try {
            try {
                p.C_Login(s, CKU_USER, PIN.toCharArray());
            } catch (PKCS11Exception e) {
                if (!e.match(RV.CKR_USER_ALREADY_LOGGED_IN)) throw e;
            }
            action.run(p, s, 0);
        } finally {
            p.C_CloseSession(s);
        }
    }

    /** 找出這個代號、這一類的唯一物件再動手（私鑰要登入才看得到）。 */
    private static void onObject(long cls, String label, ObjectAction action) throws Exception {
        withLogin((p, s, ignored) -> {
            p.C_FindObjectsInit(s, new CK_ATTRIBUTE[] {
                new CK_ATTRIBUTE(CKA_CLASS, cls), new CK_ATTRIBUTE(CKA_LABEL, label.getBytes(StandardCharsets.UTF_8))});
            long[] found = p.C_FindObjects(s, 2);
            p.C_FindObjectsFinal(s);
            assertThat(found).hasSize(1);
            action.run(p, s, found[0]);
        });
    }

    interface ObjectAction {
        void run(PKCS11 p, long session, long handle) throws Exception;
    }

    /** 繞過 client，直接對 HSM 裡這個代號的公鑰動手，做出 client 自己不會產生的狀態。 */
    private static void onPublicKey(String label, ObjectAction action) throws Exception {
        PKCS11 p = PKCS11.getInstance(lib, "C_GetFunctionList", new CK_C_INITIALIZE_ARGS(), false);
        long s = p.C_OpenSession(slot, CKF_SERIAL_SESSION | CKF_RW_SESSION, null, null);
        try {
            p.C_FindObjectsInit(s, new CK_ATTRIBUTE[] {
                new CK_ATTRIBUTE(CKA_CLASS, CKO_PUBLIC_KEY), new CK_ATTRIBUTE(CKA_LABEL, label.getBytes(StandardCharsets.UTF_8))});
            long[] found = p.C_FindObjects(s, 2);
            p.C_FindObjectsFinal(s);
            assertThat(found).hasSize(1);
            action.run(p, s, found[0]);
        } finally {
            p.C_CloseSession(s);
        }
    }

    @Test
    void 找不到金鑰() {
        assertThatThrownBy(() -> client.publicKey("KM-SIGN-IN-9999-1")).isInstanceOf(HsmKeyNotFoundException.class);
        assertThatThrownBy(() -> client.sign("KM-SIGN-IN-9999-1", new byte[32])).isInstanceOf(HsmKeyNotFoundException.class);
    }

    @Test
    void PIN錯一次就不再登入() {
        Pkcs11HsmClient wrong = new Pkcs11HsmClient(lib, otherSlot, "0000".toCharArray());
        assertThatThrownBy(wrong::health).isInstanceOf(HsmUnavailableException.class).hasMessageContaining("已停止再登入");
        // 第二次直接回同一個錯誤，不再呼叫 C_Login
        assertThatThrownBy(wrong::health).isInstanceOf(HsmUnavailableException.class).hasMessageContaining("已停止再登入");
    }

    @Test
    void 健康檢查回報廠商型號與韌體() {
        HsmInfo info = client.health();
        assertThat(info.manufacturer()).startsWith("SoftHSM");
        assertThat(info.model()).startsWith("SoftHSM").doesNotEndWith(" ");
        assertThat(info.firmware()).matches("\\d+\\.\\d+");
    }

    @Test
    void HSM那端登入狀態被清掉_重建session後照常簽名() throws Exception {
        HsmService hsm = new HsmService(client);
        HsmKey key = hsm.generateKey("KM-SIGN-IN-0004-1");
        // 模擬 HSM 那端把登入狀態清掉（重開、網路斷過）：登出會讓同一個程式的所有 session 都變成未登入
        PKCS11 p = PKCS11.getInstance(lib, "C_GetFunctionList", new CK_C_INITIALIZE_ARGS(), false);
        long other = p.C_OpenSession(slot, CKF_SERIAL_SESSION, null, null);
        p.C_Logout(other);
        p.C_CloseSession(other);
        byte[] digest = new byte[32];
        Signature sig = hsm.sign(key.label(), digest, key.publicKey());
        assertThat(Secp256k1.recoverAddress(digest, sig)).isEqualTo(key.address());
    }

    @Test
    void 函式庫被關掉過_重新初始化後照常簽名() throws Exception {
        HsmService hsm = new HsmService(client);
        HsmKey key = hsm.generateKey("KM-SIGN-IN-0006-1");
        // 模擬連線中斷後函式庫失效：整個 PKCS#11 函式庫被關掉，開新 session 也不行，要重新初始化才接得回去
        PKCS11.getInstance(lib, "C_GetFunctionList", new CK_C_INITIALIZE_ARGS(), false).C_Finalize(null);
        byte[] digest = new byte[32];
        Signature sig = hsm.sign(key.label(), digest, key.publicKey());
        assertThat(Secp256k1.recoverAddress(digest, sig)).isEqualTo(key.address());
    }

    @Test
    void 重新初始化有最短間隔_時間到才再試() throws Exception {
        Pkcs11HsmClient quick = new Pkcs11HsmClient(lib, slot, PIN.toCharArray(), java.time.Duration.ofMillis(800));
        HsmService hsm = new HsmService(quick);
        HsmKey key = hsm.generateKey("KM-SIGN-IN-0007-1");
        byte[] digest = new byte[32];
        PKCS11 p = PKCS11.getInstance(lib, "C_GetFunctionList", new CK_C_INITIALIZE_ARGS(), false);
        p.C_Finalize(null);
        hsm.sign(key.label(), digest, key.publicKey());   // 第一次：重新初始化後成功
        p.C_Finalize(null);
        assertThatThrownBy(() -> hsm.sign(key.label(), digest, key.publicKey()))   // 間隔內：不重連，直接回不能服務
            .isInstanceOf(HsmUnavailableException.class).hasMessageContaining("稍後自動重連");
        Thread.sleep(900);
        Signature sig = hsm.sign(key.label(), digest, key.publicKey());   // 時間到：重新初始化後成功
        assertThat(Secp256k1.recoverAddress(digest, sig)).isEqualTo(key.address());
        quick.close();
    }

    @Test
    void 已被取消的呼叫不送到HSM() {
        Thread.currentThread().interrupt();   // HsmService 逾時時會中斷執行緒
        try {
            assertThatThrownBy(() -> client.generateKey("KM-SIGN-IN-0005-1")).isInstanceOf(HsmUnavailableException.class);
        } finally {
            Thread.interrupted();
        }
        assertThatThrownBy(() -> client.publicKey("KM-SIGN-IN-0005-1")).isInstanceOf(HsmKeyNotFoundException.class);
    }

}
