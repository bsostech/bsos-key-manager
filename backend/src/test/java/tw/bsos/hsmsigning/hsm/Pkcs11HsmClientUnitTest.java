package tw.bsos.hsmsigning.hsm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKF_LOGIN_REQUIRED;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKF_TOKEN_INITIALIZED;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKF_USER_PIN_COUNT_LOW;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKF_USER_PIN_FINAL_TRY;
import static sun.security.pkcs11.wrapper.PKCS11Constants.CKF_USER_PIN_LOCKED;

import java.util.Arrays;

import org.junit.jupiter.api.Test;

/** 不需要 HSM 的部分：公鑰格式解析、PIN 空白、分割區狀態旗標。 */
class Pkcs11HsmClientUnitTest {
    private static final byte[] POINT = new byte[65];
    static {
        Arrays.fill(POINT, (byte) 7);
        POINT[0] = 0x04;
    }

    @Test
    void DER包著的公鑰_拆掉外層() {
        byte[] der = new byte[67];
        der[0] = 0x04;
        der[1] = 0x41;
        System.arraycopy(POINT, 0, der, 2, 65);
        assertThat(Pkcs11HsmClient.uncompressedPoint(der)).isEqualTo(POINT);
    }

    @Test
    void 直接回65bytes的公鑰_照用() {
        assertThat(Pkcs11HsmClient.uncompressedPoint(POINT)).isEqualTo(POINT);
    }

    @Test
    void 壓縮格式或其他長度_拒絕() {
        assertThatThrownBy(() -> Pkcs11HsmClient.uncompressedPoint(new byte[33])).isInstanceOf(HsmUnavailableException.class);
    }

    @Test
    void 分割區再錯一次就鎖或已鎖住_不自動登入() {
        assertThat(Pkcs11HsmClient.pinBlocked(CKF_USER_PIN_FINAL_TRY)).contains("再錯一次");
        assertThat(Pkcs11HsmClient.pinBlocked(CKF_USER_PIN_LOCKED)).contains("已鎖住");
        // 曾經輸錯（COUNT_LOW）不擋：分割區與其他服務共用，別人輸錯也會亮；其他一般旗標（需要登入、已初始化）也不擋
        assertThat(Pkcs11HsmClient.pinBlocked(CKF_USER_PIN_COUNT_LOW | CKF_LOGIN_REQUIRED | CKF_TOKEN_INITIALIZED)).isNull();
    }

    @Test
    void PIN空白_建立時就失敗() {
        assertThatThrownBy(() -> new Pkcs11HsmClient("/x.so", 0, new char[0])).isInstanceOf(IllegalArgumentException.class);
    }
}
