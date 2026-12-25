package tw.bsos.hsmsigning.hsm;

/** HSM 裡同一個代號有兩把以上的金鑰：HSM 狀態不對，不猜用哪一把，重試也不會好，要維運人員處理。 */
public class HsmDuplicateLabelException extends RuntimeException {
    public HsmDuplicateLabelException(String label) {
        super("HSM 有不只一把 HSM 金鑰代號 " + label + " 的金鑰");
    }
}
