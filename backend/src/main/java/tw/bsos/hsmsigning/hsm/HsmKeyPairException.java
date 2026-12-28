package tw.bsos.hsmsigning.hsm;

/**
 * HSM 裡這個代號的公鑰在，但沒有同代號的私鑰，或私鑰跟公鑰不是同一對：這組金鑰不能沿用，重試也不會好，要維運人員處理。
 */
public class HsmKeyPairException extends RuntimeException {
    private final boolean privateKeyMissing;

    public HsmKeyPairException(String label, boolean privateKeyMissing) {
        super(privateKeyMissing ? "HSM 金鑰代號 " + label + " 只有公鑰，找不到私鑰" : "HSM 金鑰代號 " + label + " 的私鑰與公鑰不是同一對");
        this.privateKeyMissing = privateKeyMissing;
    }

    /** true：只有公鑰、找不到私鑰；false：私鑰在，但跟公鑰不是同一對。 */
    public boolean privateKeyMissing() {
        return privateKeyMissing;
    }
}
