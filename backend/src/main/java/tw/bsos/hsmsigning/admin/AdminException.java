package tw.bsos.hsmsigning.admin;

import java.time.Instant;

/** 後台 API 的錯誤：狀態碼、錯誤碼與給管理員看的訊息；鎖定時帶解鎖時間，限流時帶 Retry-After。 */
public class AdminException extends RuntimeException {
    private final int status;
    private final String code;
    private Instant lockedUntil;
    private Integer retryAfter;

    public AdminException(int status, String code, String message) {
        super(message, null, false, false);
        this.status = status;
        this.code = code;
    }

    public AdminException lockedUntil(Instant until) {
        this.lockedUntil = until;
        return this;
    }

    public AdminException retryAfter(int seconds) {
        this.retryAfter = seconds;
        return this;
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }

    public Instant lockedUntil() {
        return lockedUntil;
    }

    public Integer retryAfter() {
        return retryAfter;
    }
}
