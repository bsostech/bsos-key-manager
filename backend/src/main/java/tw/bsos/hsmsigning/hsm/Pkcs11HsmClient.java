package tw.bsos.hsmsigning.hsm;

import static sun.security.pkcs11.wrapper.PKCS11Constants.CKA_CLASS;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKA_DECRYPT;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKA_DERIVE;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKA_EC_PARAMS;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKA_EC_POINT;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKA_EXTRACTABLE;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKA_LABEL;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKA_MODIFIABLE;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKA_PRIVATE;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKA_SENSITIVE;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKA_SIGN;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKA_TOKEN;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKA_UNWRAP;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKA_VERIFY;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKF_OS_LOCKING_OK;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKF_RW_SESSION;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKF_SERIAL_SESSION;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKF_USER_PIN_FINAL_TRY;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKF_USER_PIN_LOCKED;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKM_EC_KEY_PAIR_GEN;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKM_ECDSA;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKO_PRIVATE_KEY;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKO_PUBLIC_KEY;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKS_RO_USER_FUNCTIONS;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKS_RW_USER_FUNCTIONS;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKU_USER;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.math.BigInteger;
import java.time.Duration;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import sun.security.pkcs11.wrapper.CK_ATTRIBUTE;
import sun.security.pkcs11.wrapper.CK_C_INITIALIZE_ARGS;
import sun.security.pkcs11.wrapper.CK_MECHANISM;
import sun.security.pkcs11.wrapper.CK_TOKEN_INFO;
import sun.security.pkcs11.wrapper.PKCS11;
import sun.security.pkcs11.wrapper.PKCS11Exception;
import sun.security.pkcs11.wrapper.PKCS11Exception.RV;

/**
 * 以 PKCS#11 連 HSM（Luna，或任何支援 secp256k1 的 HSM）。用 JDK 的 PKCS#11 底層介面，不用 SunPKCS11 的 KeyStore：
 * KeyStore 只列得出有憑證配對的私鑰，這裡的金鑰沒有憑證。整個程式只有這個類別用 JDK 內部 API。
 *
 * <p>一條 session、一把鎖，所有呼叫排隊（Luna 一次簽名約 7 毫秒）。{@link HsmService} 逾時取消的呼叫：還在排隊的直接放棄；
 * 已經在跟 HSM 溝通的，在送出簽名或產生金鑰的指令之前再確認一次，被取消就不送。指令已經送出才逾時的，HSM 仍可能做完
 * （新增客戶時會先查有沒有現成的金鑰再沿用，不會多建）。
 *
 * <p>HSM 回任何錯誤都丟掉這條 session，下次重建；session 失效（HSM 重開、網路斷過）時當場重建一次再試。
 * 連 HSM 的連線斷過時先把 PKCS#11 函式庫重新初始化再連（Luna 沒開高可用時，只開新 session 接不回去），最多每 5 秒一次。
 *
 * <p>PIN 的保護：登入前先看 HSM 回報的狀態，「下一次錯就鎖住」或「已鎖住」就不登入；登入失敗一次就不再登入，
 * 要修好 PIN 後重啟服務（分割區預設錯 10 次鎖住）。這裡沒有刪除金鑰的功能。
 */
public class Pkcs11HsmClient implements HsmClient, AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(Pkcs11HsmClient.class);
    /** secp256k1 的 OID 1.3.132.0.10，DER 編碼 */
    private static final byte[] SECP256K1 = {0x06, 0x05, 0x2B, (byte) 0x81, 0x04, 0x00, 0x0A};
    /** 連 HSM 的連線斷了：Luna 沒開高可用時，斷線過一次就把這台標成失效，開新 session 也接不回去，要把整個函式庫重新初始化 */
    private static final Set<RV> CONNECTION_LOST = EnumSet.of(RV.CKR_DEVICE_ERROR, RV.CKR_DEVICE_REMOVED,
        RV.CKR_TOKEN_NOT_PRESENT, RV.CKR_GENERAL_ERROR, RV.CKR_CRYPTOKI_NOT_INITIALIZED);
    /** session 或連線斷了：重建 session（必要時先重新初始化）可以恢復 */
    private static final Set<RV> RECONNECT = EnumSet.copyOf(CONNECTION_LOST);
    static {
        RECONNECT.addAll(EnumSet.of(RV.CKR_SESSION_HANDLE_INVALID, RV.CKR_SESSION_CLOSED, RV.CKR_USER_NOT_LOGGED_IN,
            RV.CKR_OBJECT_HANDLE_INVALID, RV.CKR_KEY_HANDLE_INVALID));
    }
    /** CKR_USER_NOT_LOGGED_IN 的錯誤碼：自己建 PKCS11Exception 要用數字，JDK 的 RV 沒有公開它的值 */
    private static final long USER_NOT_LOGGED_IN = 0x101;
    /** HSM 還沒恢復時，請求直接回 HSM_UNAVAILABLE，不一直重連 */
    static final Duration MIN_REINIT_INTERVAL = Duration.ofSeconds(5);
    /** 停機時最多等多久拿鎖去登出；HSM 卡住時跳過登出，不讓停機卡到被強制結束 */
    private static final Duration CLOSE_WAIT = Duration.ofSeconds(3);
    /** 登入失敗：再試只會累積錯誤次數 */
    private static final Set<RV> LOGIN_FATAL = EnumSet.of(RV.CKR_PIN_INCORRECT, RV.CKR_PIN_LOCKED,
        RV.CKR_PIN_EXPIRED, RV.CKR_PIN_INVALID, RV.CKR_PIN_LEN_RANGE);

    private final String library;
    private final long slot;
    private final char[] pin;
    private final ReentrantLock lock = new ReentrantLock();
    private PKCS11 p11;
    private long session = -1;
    private String loginFailure;
    private final long reinitIntervalNanos;
    private boolean needsReinit;
    private long lastReinit;

    public Pkcs11HsmClient(String library, long slot, char[] pin) {
        this(library, slot, pin, MIN_REINIT_INTERVAL);
    }

    /** 測試用：縮短重新初始化的最短間隔。 */
    Pkcs11HsmClient(String library, long slot, char[] pin, Duration reinitInterval) {
        if (pin.length == 0) throw new IllegalArgumentException("設定了 HSM 但 PIN 是空的（祕密 CUSTODY_HSM_PIN 沒有放值）");
        this.library = library;
        this.slot = slot;
        this.pin = pin.clone();
        this.reinitIntervalNanos = reinitInterval.toNanos();
        this.lastReinit = System.nanoTime() - reinitIntervalNanos;
    }

    /** 問 HSM 分割區的狀態（一定會連到 HSM，斷線時會失敗），並確認 session 可用；回傳同一次查到的廠商、型號與韌體版本。 */
    @Override
    public HsmInfo health() {
        return run(s -> info(p11.C_GetTokenInfo(slot)));
    }

    /** PKCS#11 規定廠商與型號用空白補滿固定長度，有些 HSM 補的是 NUL；trim 兩種都去掉。 */
    static HsmInfo info(CK_TOKEN_INFO token) {
        return new HsmInfo(new String(token.manufacturerID).trim(), new String(token.model).trim(),
            Byte.toUnsignedInt(token.firmwareVersion.major) + "." + Byte.toUnsignedInt(token.firmwareVersion.minor));
    }

    @Override
    public byte[] generateKey(String label) {
        return run(s -> {
            requireLoggedIn(s);
            if (find(s, CKO_PRIVATE_KEY, label) != 0) throw new HsmKeyExistsException(label);
            byte[] l = label.getBytes(StandardCharsets.UTF_8);
            checkNotCancelled();
            long[] pair = p11.C_GenerateKeyPair(s, new CK_MECHANISM(CKM_EC_KEY_PAIR_GEN),
                new CK_ATTRIBUTE[] {
                    new CK_ATTRIBUTE(CKA_TOKEN, true), new CK_ATTRIBUTE(CKA_VERIFY, true),
                    new CK_ATTRIBUTE(CKA_MODIFIABLE, false),
                    new CK_ATTRIBUTE(CKA_EC_PARAMS, SECP256K1), new CK_ATTRIBUTE(CKA_LABEL, l)},
                new CK_ATTRIBUTE[] {
                    new CK_ATTRIBUTE(CKA_TOKEN, true), new CK_ATTRIBUTE(CKA_PRIVATE, true),
                    new CK_ATTRIBUTE(CKA_SENSITIVE, true), new CK_ATTRIBUTE(CKA_EXTRACTABLE, false),
                    new CK_ATTRIBUTE(CKA_MODIFIABLE, false), new CK_ATTRIBUTE(CKA_SIGN, true),
                    // 只能簽名：不能衍生、解密、解開別的金鑰。不可修改，產生之後補不上，不能靠 HSM 的預設值
                    // 不放 CKA_COPYABLE：Luna 7 只支援 Cryptoki 2.20，不認得這個 2.40 屬性，產生金鑰會回 CKR_ATTRIBUTE_TYPE_INVALID
                    new CK_ATTRIBUTE(CKA_DERIVE, false), new CK_ATTRIBUTE(CKA_DECRYPT, false),
                    new CK_ATTRIBUTE(CKA_UNWRAP, false),
                    new CK_ATTRIBUTE(CKA_LABEL, l)});
            return ecPoint(s, pair[0]);
        });
    }

    @Override
    public byte[] publicKey(String label) {
        return run(s -> {
            long publicKey = required(s, CKO_PUBLIC_KEY, label);
            try {
                return ecPoint(s, publicKey);
            } catch (HsmUnavailableException e) {
                // 已經在 HSM 裡的金鑰，公鑰不是 secp256k1 的點（別條曲線）：是這把金鑰的問題，不是 HSM 暫時不能用
                throw unusable(label, e.getMessage());
            }
        });
    }

    @Override
    public RawSignature sign(String label, byte[] digest) {
        return run(s -> {
            long key = required(s, CKO_PRIVATE_KEY, label);
            checkNotCancelled();
            try {
                p11.C_SignInit(s, new CK_MECHANISM(CKM_ECDSA), key);
            } catch (PKCS11Exception e) {
                // 私鑰在但不能簽：沒有簽名權限、不是 EC 金鑰。重試也不會好，跟 HSM 暫時不能用分開
                if (e.match(RV.CKR_KEY_FUNCTION_NOT_PERMITTED) || e.match(RV.CKR_KEY_TYPE_INCONSISTENT)) throw unusable(label, e.getMessage());
                throw e;
            }
            byte[] rs = p11.C_Sign(s, digest);
            if (rs.length != 64) throw new HsmUnavailableException("HSM 回傳的簽章長度 " + rs.length + "，應為 64 bytes");
            return new RawSignature(new BigInteger(1, Arrays.copyOfRange(rs, 0, 32)), new BigInteger(1, Arrays.copyOfRange(rs, 32, 64)));
        });
    }

    /** 服務停止時登出、關掉 session，並清掉記憶體裡的 PIN。HSM 卡住、拿不到鎖時跳過登出，不讓停機卡住。 */
    @Override
    public void close() {
        try {
            if (lock.tryLock(CLOSE_WAIT.toMillis(), TimeUnit.MILLISECONDS)) {
                try {
                    if (session != -1) {
                        try {
                            p11.C_Logout(session);
                        } catch (PKCS11Exception ignored) {
                            // 已經斷線就登出不了，關 session 照做
                        }
                        closeSession();
                    }
                } finally {
                    lock.unlock();
                }
            } else {
                LOG.warn("HSM 正在處理中的呼叫沒有結束，停機時跳過登出");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            Arrays.fill(pin, '\0');
        }
    }

    /** 呼叫已被 {@link HsmService} 逾時取消（執行緒被中斷）就不再往 HSM 送。 */
    private static void checkNotCancelled() {
        if (Thread.interrupted()) throw new HsmUnavailableException("等待 HSM 時已逾時");
    }

    private interface Op<T> {
        T apply(long session) throws PKCS11Exception;
    }

    private <T> T run(Op<T> op) {
        try {
            lock.lockInterruptibly();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new HsmUnavailableException("等待 HSM 時已逾時", e);
        }
        try {
            checkNotCancelled();
            try {
                return op.apply(session());
            } catch (PKCS11Exception e) {
                discard(e);
                if (RECONNECT.stream().noneMatch(e::match)) throw unavailable(e);
                LOG.warn("HSM session 失效（{}），重建後再試一次", e.getMessage());
                checkNotCancelled();
                try {
                    return op.apply(session());
                } catch (PKCS11Exception again) {
                    discard(again);
                    throw unavailable(again);
                }
            }
        } finally {
            lock.unlock();
        }
    }

    private void discard(PKCS11Exception e) {
        closeSession();
        if (CONNECTION_LOST.stream().anyMatch(e::match)) needsReinit = true;
    }

    /** 拿到可用的 session；第一次呼叫時才載入函式庫、連 HSM，所以 HSM 連不上時服務照樣啟動。 */
    private long session() throws PKCS11Exception {
        if (loginFailure != null) throw new HsmUnavailableException(loginFailure);
        if (session != -1) return session;
        if (needsReinit) reinitialize();
        if (p11 == null) {
            try {
                p11 = PKCS11.getInstance(library, "C_GetFunctionList", initArgs(), false);
            } catch (IOException e) {
                throw new HsmUnavailableException("載入 PKCS#11 函式庫失敗：" + library, e);
            }
        }
        CK_TOKEN_INFO token = p11.C_GetTokenInfo(slot);
        String blocked = pinBlocked(token.flags);
        if (blocked != null) {
            loginFailure = blocked;
            LOG.error(loginFailure);
            throw new HsmUnavailableException(loginFailure);
        }
        long s = p11.C_OpenSession(slot, CKF_SERIAL_SESSION | CKF_RW_SESSION, null, null);
        try {
            p11.C_Login(s, CKU_USER, pin);
        } catch (PKCS11Exception e) {
            if (!e.match(RV.CKR_USER_ALREADY_LOGGED_IN)) {
                closeQuietly(s);
                if (LOGIN_FATAL.stream().anyMatch(e::match)) {
                    loginFailure = "HSM 登入失敗（" + e.getMessage() + "），已停止再登入以免分割區被鎖；確認 PIN 後重啟服務";
                    LOG.error(loginFailure);
                    throw new HsmUnavailableException(loginFailure, e);
                }
                throw e;
            }
        }
        LOG.info("已連上 HSM slot {}", slot);
        session = s;
        return s;
    }

    /** HSM 回報的分割區狀態：「再錯一次就鎖住」或「已鎖住」時不自動登入，回傳原因；可以登入時回 null。 */
    static String pinBlocked(long tokenFlags) {
        if ((tokenFlags & CKF_USER_PIN_LOCKED) != 0) return "HSM 分割區的 PIN 已鎖住，不自動登入；請分割區管理員處理後重啟服務";
        if ((tokenFlags & CKF_USER_PIN_FINAL_TRY) != 0) return "HSM 分割區的 PIN 再錯一次就會鎖住，不自動登入；請分割區管理員處理後重啟服務";
        return null;
    }

    /**
     * 把 PKCS#11 函式庫整個關掉再重開（C_Finalize、C_Initialize），之後照常重新登入（同一組 PIN）。只影響這個程式與 HSM 的連線，
     * 不動 HSM 上的分割區與金鑰。JDK 沒有開放 C_Initialize，用反射呼叫（啟動參數要有 --add-opens，見 Dockerfile）。
     */
    private void reinitialize() throws PKCS11Exception {
        if (System.nanoTime() - lastReinit < reinitIntervalNanos) throw new HsmUnavailableException("HSM 連線中斷，稍後自動重連");
        lastReinit = System.nanoTime();
        LOG.warn("HSM 連線中斷過，重新初始化 PKCS#11 函式庫");
        try {
            p11.C_Finalize(null);
        } catch (PKCS11Exception ignored) {
            // 已經是未初始化的狀態也沒關係
        }
        try {
            Method initialize = PKCS11.class.getDeclaredMethod("C_Initialize", Object.class);
            initialize.setAccessible(true);
            initialize.invoke(p11, initArgs());
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof PKCS11Exception pe && !pe.match(RV.CKR_CRYPTOKI_ALREADY_INITIALIZED)) throw pe;
        } catch (ReflectiveOperationException | RuntimeException e) {
            throw new HsmUnavailableException("無法重新初始化 PKCS#11 函式庫（啟動參數要有 --add-opens jdk.crypto.cryptoki/sun.security.pkcs11.wrapper=ALL-UNNAMED）", e);
        }
        needsReinit = false;
    }

    /** 多執行緒呼叫時由作業系統的鎖保護 PKCS#11 函式庫內部 */
    private static CK_C_INITIALIZE_ARGS initArgs() {
        CK_C_INITIALIZE_ARGS init = new CK_C_INITIALIZE_ARGS();
        init.flags = CKF_OS_LOCKING_OK;
        return init;
    }

    private void closeSession() {
        if (session != -1) closeQuietly(session);
        session = -1;
    }

    private void closeQuietly(long s) {
        try {
            p11.C_CloseSession(s);
        } catch (PKCS11Exception ignored) {
            // 斷線時關不掉是正常的
        }
    }

    private void requireLoggedIn(long s) throws PKCS11Exception {
        long state = p11.C_GetSessionInfo(s).state;
        if (state != CKS_RW_USER_FUNCTIONS && state != CKS_RO_USER_FUNCTIONS) {
            throw new PKCS11Exception(USER_NOT_LOGGED_IN, "session 已不在登入狀態");
        }
    }

    /**
     * 找不到時先確認 session 還在登入狀態：HSM 那端的登入被清掉（重開、斷線恢復）時私鑰看不到，找物件不會報錯而是回空的，
     * 不能當成「沒有這把金鑰」，要當成 session 失效、重建後再找。
     */
    private long required(long s, long cls, String label) throws PKCS11Exception {
        long h = find(s, cls, label);
        if (h != 0) return h;
        requireLoggedIn(s);
        throw new HsmKeyNotFoundException(label);
    }

    /** 依代號找物件，找不到回 0；同一個代號有兩把以上代表 HSM 狀態不對，不猜用哪一把。 */
    private long find(long s, long cls, String label) throws PKCS11Exception {
        p11.C_FindObjectsInit(s, new CK_ATTRIBUTE[] {
            new CK_ATTRIBUTE(CKA_CLASS, cls), new CK_ATTRIBUTE(CKA_LABEL, label.getBytes(StandardCharsets.UTF_8))});
        long[] found;
        try {
            found = p11.C_FindObjects(s, 2);
        } finally {
            p11.C_FindObjectsFinal(s);
        }
        if (found.length > 1) throw new HsmDuplicateLabelException(label);
        return found.length == 0 ? 0 : found[0];
    }

    private byte[] ecPoint(long s, long publicKey) throws PKCS11Exception {
        CK_ATTRIBUTE[] a = {new CK_ATTRIBUTE(CKA_EC_POINT)};
        p11.C_GetAttributeValue(s, publicKey, a);
        return uncompressedPoint(a[0].getByteArray());
    }

    /** CKA_EC_POINT 依規格是 DER OCTET STRING 包著 04‖X‖Y（Luna 是這樣），有些 HSM 直接回 65 bytes。 */
    static byte[] uncompressedPoint(byte[] v) {
        if (v.length == 67 && v[0] == 0x04 && v[1] == 0x41 && v[2] == 0x04) return Arrays.copyOfRange(v, 2, 67);
        if (v.length == 65 && v[0] == 0x04) return v.clone();
        throw new HsmUnavailableException("HSM 回傳的公鑰格式不是未壓縮的 secp256k1 點（" + v.length + " bytes）");
    }

    /** 金鑰不能用的原因留在日誌：一般簽名的呼叫端只回 503，看不到原因。 */
    private static HsmKeyUnusableException unusable(String label, String reason) {
        HsmKeyUnusableException e = new HsmKeyUnusableException(label, reason);
        LOG.warn(e.getMessage());
        return e;
    }

    private static HsmUnavailableException unavailable(PKCS11Exception e) {
        LOG.warn("HSM 呼叫失敗（{}）", e.getMessage());   // 呼叫端只回 503，錯誤碼要留在日誌才查得到原因
        return new HsmUnavailableException("HSM 呼叫失敗：" + e.getMessage(), e);
    }
}
