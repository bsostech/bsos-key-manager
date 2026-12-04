package tw.bsos.hsmsigning.db;

import java.sql.SQLException;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * 客戶列鎖：同一個客戶的狀態變更（啟用、輪替、撤銷…）一次只有一個在做，鎖內重讀再判斷，不變條件在並發下也守得住。
 * 必須在交易內呼叫。PostgreSQL 用 FOR NO KEY UPDATE，與簽名交易的外鍵檢查（FOR KEY SHARE）相容，簽名不被擋；
 * SQL Server 用 UPDLOCK、HOLDLOCK、ROWLOCK，只鎖這一列。等不到鎖時逾時並丟 {@link RowLockTimeoutException}：
 * Spring 不會轉譯 SQL Server 的鎖逾時錯誤（1222），所以在這裡自己判斷。
 */
@Component
public class InstitutionLock {
    private final JdbcClient jdbc;
    private final DbVendor vendor;
    private final int timeoutMs;

    InstitutionLock(JdbcClient jdbc, DbVendor vendor, @Value("${custody.sql.lock-timeout-ms:5000}") int timeoutMs) {
        this.jdbc = jdbc;
        this.vendor = vendor;
        this.timeoutMs = timeoutMs;
    }

    public void lock(String institutionId) {
        try {
            switch (vendor) {
                case POSTGRESQL -> {
                    jdbc.sql("set local lock_timeout = '" + timeoutMs + "ms'").update();
                    jdbc.sql("select id from custody.institution where id = :id for no key update").param("id", institutionId).query().listOfRows();
                }
                case SQLSERVER -> {
                    // SET 要和鎖語句放在同一批：單獨送出的 SET 在該語句結束時就還原，鎖會無限期等下去
                    jdbc.sql("set lock_timeout " + timeoutMs + "; select id from custody.institution with (updlock, holdlock, rowlock) where id = :id")
                        .param("id", institutionId).query().listOfRows();
                }
            }
        } catch (DataAccessException e) {
            if (isLockTimeout(e)) throw new RowLockTimeoutException(e);
            throw e;
        }
    }

    private static final String POSTGRESQL_LOCK_NOT_AVAILABLE = "55P03";
    private static final int SQLSERVER_LOCK_REQUEST_TIMEOUT = 1222;

    public static boolean isLockTimeout(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLException s && (POSTGRESQL_LOCK_NOT_AVAILABLE.equals(s.getSQLState()) || s.getErrorCode() == SQLSERVER_LOCK_REQUEST_TIMEOUT)) return true;
        }
        return false;
    }
}
