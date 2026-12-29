package tw.bsos.hsmsigning.support;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

import javax.sql.DataSource;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;

import tw.bsos.hsmsigning.Migrate;

public abstract class TestDb {
    public static final ZoneId TAIPEI = ZoneId.of("Asia/Taipei");
    public static final String OWNER = "custody_owner", APP = "custody_app", READONLY = "custody_readonly";
    static final String OWNER_PW = "Owner#Pass123", APP_PW = "App#Pass123", RO_PW = "Ro#Pass12345";

    public abstract String url(String user);

    abstract String adminUser();

    abstract String adminPassword();

    public String password(String user) {
        return switch (user) {
            case OWNER -> OWNER_PW;
            case APP -> APP_PW;
            case READONLY -> RO_PW;
            default -> throw new IllegalArgumentException(user);
        };
    }

    public DataSource dataSource(String user) {
        return new DriverManagerDataSource(url(user), user, password(user));
    }

    public void register(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", () -> url(APP));
        r.add("spring.datasource.username", () -> APP);
        r.add("spring.datasource.password", () -> APP_PW);
    }

    /** 跟部署一樣用 migrate 指令建表：每個測試類別的服務啟動前，結構就已經在了。 */
    void migrate() {
        Migrate.run(url(OWNER), OWNER, OWNER_PW);
    }

    void runAsAdmin(String url, String script) {
        try (Connection c = DriverManager.getConnection(url, adminUser(), adminPassword());
             Statement st = c.createStatement()) {
            for (String b : splitOnGoLines(script)) {
                if (!b.isBlank()) executeWithRetry(st, b);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<String> splitOnGoLines(String script) {
        List<String> batches = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (String line : script.split("\n")) {
            if (line.trim().equalsIgnoreCase("GO")) {
                batches.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(line).append('\n');
            }
        }
        batches.add(cur.toString());
        return batches;
    }

    /** 容器剛啟動時 SQL Server 內部工作可能與建庫互相死結（錯誤 1205），重跑即可。 */
    private static void executeWithRetry(Statement st, String batch) throws SQLException {
        for (int attempt = 1; ; attempt++) {
            try {
                st.execute(batch);
                return;
            } catch (SQLException e) {
                if (attempt >= 5 || e.getErrorCode() != 1205) throw e;
            }
        }
    }

    abstract String adminUrl();

    public abstract boolean isSqlServer();

    /** 以擁有者帳號繞過「時間由資料庫決定」的觸發器，寫一筆指定時間的呼叫紀錄。 */
    public abstract void insertCallLogAt(String requestId, OffsetDateTime at);

    /** 同上，一次寫 count 筆：請求編號是 prefix 加序號，時間從 first 起每筆晚 1 秒（流水號也照這個順序）。 */
    public void insertCallLogsAt(String prefix, int count, OffsetDateTime first) {
        insertCallLogsAt(prefix, count, first, 0);
    }

    /** 同上，路徑、說明、錯誤訊息填到欄位的上限，請求本文 bodyBytes 個字元、回應本文最多 4 KB（0 是都不填）：模擬實際大小的列。 */
    public abstract void insertCallLogsAt(String prefix, int count, OffsetDateTime first, int bodyBytes);

    /** 擋住讀保存期限（開著一個交易不放），系統檢查的保存期限那一項會等到逾時；close 時放開。 */
    public abstract AutoCloseable holdCallLogRetention() throws SQLException;

    /** 資料庫目前的期限（call_log_cutoff()，應用程式帳號有 EXECUTE）：logged_at 早於它的列是過期的。 */
    public OffsetDateTime callLogCutoff() {
        return new JdbcTemplate(dataSource(APP)).queryForObject("select custody.call_log_cutoff()", OffsetDateTime.class);
    }

    /** call_log_purge 一次的結果。 */
    public record Purged(int deleted, boolean more) { }

    /** 以這個帳號呼叫一次 call_log_purge。 */
    public Purged purgeCallLog(String user) {
        return purgeCallLog(new JdbcTemplate(dataSource(user)));
    }

    public Purged purgeCallLog(JdbcTemplate jdbc) {
        String sql = isSqlServer() ? "exec custody.call_log_purge" : "select deleted, more from custody.call_log_purge()";
        return jdbc.queryForObject(sql, (rs, n) -> new Purged(rs.getInt("deleted"), rs.getBoolean("more")));
    }

    /** 呼叫到沒有過期的列為止，回傳總共刪了幾筆。 */
    public int purgeAllExpiredCallLogs() {
        int total = 0;
        for (Purged p = purgeCallLog(APP); ; p = purgeCallLog(APP)) {
            total += p.deleted();
            if (!p.more()) return total;
        }
    }

    /** 管理帳號的資料來源，固定用同一條連線，給 {@link #appSessionsWaitingForLock} 反覆查用；用完 destroy。 */
    public SingleConnectionDataSource adminDataSource() {
        return new SingleConnectionDataSource(adminUrl(), adminUser(), adminPassword(), true);
    }

    /** 應用程式帳號有幾條連線正在等鎖。要用管理帳號查：應用程式帳號看不到別的連線在等什麼。 */
    public int appSessionsWaitingForLock(DataSource admin) {
        String sql = isSqlServer()
            ? "select count(*) from sys.dm_exec_requests r join sys.dm_exec_sessions s on s.session_id = r.session_id where s.login_name = ? and r.wait_type like 'LCK%'"
            : "select count(*) from pg_stat_activity where usename = ? and wait_event_type = 'Lock'";
        return new JdbcTemplate(admin).queryForObject(sql, Integer.class, APP);
    }

    JdbcTemplate owner() {
        return new JdbcTemplate(dataSource(OWNER));
    }
}
