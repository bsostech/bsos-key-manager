package tw.bsos.hsmsigning.db;

public class RowLockTimeoutException extends RuntimeException {
    public RowLockTimeoutException(Throwable cause) {
        super("等不到客戶列鎖", cause);
    }
}
