package tw.bsos.hsmsigning.api;

/**
 * 客戶 API 的錯誤：狀態碼、錯誤碼與給客戶看的訊息（錯誤碼清單見 docs/openapi.yaml）。
 * API Key 對得上之後才發生的錯誤，會帶著客戶與 API Key 的識別，呼叫紀錄才能記在那家客戶名下。
 */
public class ApiException extends RuntimeException {
    private final int status;
    private final String code;
    private Integer retryAfter;
    private String institutionId;
    private String apiKeyId;
    private String keyHint;
    private RateLimiter.Result rate;

    public ApiException(int status, String code, String message) {
        super(message, null, false, false);
        this.status = status;
        this.code = code;
    }

    public ApiException attributedTo(String institutionId, String apiKeyId, String keyHint) {
        this.institutionId = institutionId;
        this.apiKeyId = apiKeyId;
        this.keyHint = keyHint;
        return this;
    }

    public ApiException retryAfter(int seconds) {
        this.retryAfter = seconds;
        return this;
    }

    /** 超過速率限制：回應附 Retry-After（秒）與 X-RateLimit-* 標頭。 */
    public ApiException rateLimited(RateLimiter.Result rate) {
        this.rate = rate;
        this.retryAfter = rate.resetSeconds();
        return this;
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }

    public Integer retryAfter() {
        return retryAfter;
    }

    public String institutionId() {
        return institutionId;
    }

    public String apiKeyId() {
        return apiKeyId;
    }

    public String keyHint() {
        return keyHint;
    }

    public RateLimiter.Result rate() {
        return rate;
    }
}
