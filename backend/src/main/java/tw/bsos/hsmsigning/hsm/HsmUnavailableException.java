package tw.bsos.hsmsigning.hsm;

/** HSM 逾時、連線失敗或暫時不能服務；對應客戶 API 的 HSM_UNAVAILABLE。 */
public class HsmUnavailableException extends RuntimeException {
    public HsmUnavailableException(String message) {
        super(message);
    }

    public HsmUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
