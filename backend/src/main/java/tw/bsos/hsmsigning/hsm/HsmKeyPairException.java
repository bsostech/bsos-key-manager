package tw.bsos.hsmsigning.hsm;

/**
 * HSM 裡這個代號的公鑰在，但私鑰不能沿用：找不到私鑰、私鑰跟公鑰不是同一對，或私鑰不能用來簽名。重試也不會好，要維運人員處理。
 */
public class HsmKeyPairException extends RuntimeException {
    /** 不能沿用的原因，{@link #text} 接在「HSM 金鑰代號 X 」後面。 */
    public enum Reason {
        PRIVATE_KEY_MISSING("只有公鑰、找不到私鑰"),
        MISMATCH("的私鑰與公鑰不是同一對"),
        NOT_SIGNABLE("的私鑰不能用來簽名（沒有簽名權限，或金鑰類型、曲線不對）");

        public final String text;

        Reason(String text) {
            this.text = text;
        }
    }

    private final Reason reason;

    public HsmKeyPairException(String label, Reason reason) {
        super("HSM 金鑰代號 " + label + " " + reason.text);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
