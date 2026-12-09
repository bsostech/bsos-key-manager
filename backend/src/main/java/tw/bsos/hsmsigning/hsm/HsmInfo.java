package tw.bsos.hsmsigning.hsm;

/** HSM 自己回報的廠商、型號與韌體版本（PKCS#11 的 token 資訊），已去掉補位的空白。客戶 API ping 的 keyStore 原樣輸出這三個欄位，改名就是改 API。 */
public record HsmInfo(String manufacturer, String model, String firmware) {}
