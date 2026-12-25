package tw.bsos.hsmsigning.hsm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKA_CLASS;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKA_DECRYPT;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKA_DERIVE;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKA_EXTRACTABLE;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKA_LABEL;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKA_MODIFIABLE;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKA_SENSITIVE;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKA_UNWRAP;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKF_RW_SESSION;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKF_SERIAL_SESSION;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKO_PRIVATE_KEY;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKO_PUBLIC_KEY;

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
