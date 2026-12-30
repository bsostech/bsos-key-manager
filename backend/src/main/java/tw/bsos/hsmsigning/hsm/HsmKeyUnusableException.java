package tw.bsos.hsmsigning.hsm;

/**
 * HSM 裡這個代號的金鑰在，但不能拿來做 secp256k1 ECDSA 簽名：私鑰沒有簽名權限（CKA_SIGN 為 false）、不是 EC 金鑰，或公鑰不是 secp256k1 的點。
 * 多半是匯入時設錯，重試也不會好。繼承 {@link HsmUnavailableException}，原本只認 HSM 不能用的呼叫端照舊回 503。
 */
public class HsmKeyUnusableException extends HsmUnavailableException {
    public HsmKeyUnusableException(String label, String reason) {
        super("HSM 金鑰代號 " + label + " 的私鑰不能用來簽名（" + reason + "）");
    }
}
