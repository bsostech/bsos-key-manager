package tw.bsos.hsmsigning.support;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

import javax.sql.DataSource;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;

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
        r.add("spring.flyway.user", () -> OWNER);
        r.add("spring.flyway.password", () -> OWNER_PW);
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

    public abstract List<LocalDate> callLogPartitionMonths();

    /** 卸下這個月之後第 fromMonthsAhead 個月起所有預建的分割（以擁有者帳號），系統檢查的分割那一項就會變少。 */
    public abstract void dropFuturePartitionsFrom(int fromMonthsAhead);

    /** 擋住查分割的中繼資料（開著一個交易不放），系統檢查的分割那一項會等到逾時；close 時放開。 */
    public abstract AutoCloseable holdCallLogPartitionMetadata() throws SQLException;

    JdbcTemplate owner() {
        return new JdbcTemplate(dataSource(OWNER));
    }
}
