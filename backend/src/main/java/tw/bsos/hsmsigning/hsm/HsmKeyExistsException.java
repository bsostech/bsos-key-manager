package tw.bsos.hsmsigning.hsm;

/**
 * 要產生的代號在 HSM 裡已經有私鑰。可能是另一個請求剛好同時在建（稍後重試就好），
 * 也可能是只剩私鑰、沒有公鑰的殘留（重試不會好）；單看 HSM 的回應分不出來。
 */
public class HsmKeyExistsException extends RuntimeException {
    public HsmKeyExistsException(String label) {
        super("HSM 已有 HSM 金鑰代號 " + label + " 的金鑰");
    }
}
