package tw.bsos.hsmsigning.hsm;

/**
 * 地端 HSM 的原始介面，四個動作與前端示範模式的 HSM 層（frontend/src/mock/hsm.ts）相同。
 * 金鑰以「HSM 金鑰代號」識別（{@link HsmKeyLabels}）。私鑰不可匯出，這裡只拿得到公鑰與簽章。
 * HSM 的 ECDSA 只回 r、s，不含恢復碼；low-s 與 v 由 {@link Secp256k1} 處理。
 * 逾時由 {@link HsmService} 統一處理，實作端不必自己計時。
 */
public interface HsmClient {

    /** 確認 HSM 連得上、可以服務，順便回傳它回報的廠商、型號與韌體版本；不能服務時拋 {@link HsmUnavailableException}。 */
    HsmInfo health();

    /** 建立不可匯出的 secp256k1 金鑰，回傳 65 bytes 未壓縮公鑰（0x04‖X‖Y）；代號已有私鑰拋 {@link HsmKeyExistsException}。 */
    byte[] generateKey(String label);

    /** 查詢金鑰，回傳 65 bytes 未壓縮公鑰；找不到拋 {@link HsmKeyNotFoundException}，同代號不只一把拋 {@link HsmDuplicateLabelException}。 */
    byte[] publicKey(String label);

    /** 對 32 bytes 摘要簽名，不加任何前綴。找不到金鑰拋 {@link HsmKeyNotFoundException}。 */
    RawSignature sign(String label, byte[] digest);
}
