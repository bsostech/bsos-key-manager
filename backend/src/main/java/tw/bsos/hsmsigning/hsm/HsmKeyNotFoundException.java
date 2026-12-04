package tw.bsos.hsmsigning.hsm;

/** HSM 找不到該代號的金鑰（資料庫有、HSM 沒有）。 */
public class HsmKeyNotFoundException extends RuntimeException {
    public HsmKeyNotFoundException(String label) {
        super("HSM 找不到金鑰 " + label);
    }
}
