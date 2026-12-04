package tw.bsos.hsmsigning.hsm;

/** HSM 內的一把金鑰：代號、未壓縮公鑰（0x04‖X‖Y，小寫十六進位）與對應的以太坊地址（小寫）。 */
public record HsmKey(String label, String publicKey, String address) {}
