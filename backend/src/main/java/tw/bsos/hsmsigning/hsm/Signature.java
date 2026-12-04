package tw.bsos.hsmsigning.hsm;

/** 客戶 API 回傳的簽章格式（docs/openapi.yaml 的 Signature）。r、s、hex 為 0x 開頭的小寫十六進位。 */
public record Signature(String r, String s, int v, int yParity, String hex) {}
