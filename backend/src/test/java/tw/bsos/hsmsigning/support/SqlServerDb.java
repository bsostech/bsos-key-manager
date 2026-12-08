package tw.bsos.hsmsigning.support;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

import org.testcontainers.mssqlserver.MSSQLServerContainer;

public class SqlServerDb extends TestDb {
    /** SQL Server 讀得懂的時間字面值：秒數一定要有（OffsetDateTime.toString 整分時會省略）。 */
    private static final DateTimeFormatter LITERAL = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSSxxx");

    // 2019 沒有 arm64 映像，Apple Silicon 以 x86_64 模擬執行；TZ 讓主機本地時間與 UTC 不同
    private final MSSQLServerContainer container = new MSSQLServerContainer(System.getProperty("mssql.image", "mcr.microsoft.com/mssql/server:2019-latest"))
        .acceptLicense()
        .withEnv("TZ", "Asia/Taipei")
        .withCreateContainerCmdModifier(cmd -> cmd.withPlatform("linux/amd64"));

    public SqlServerDb() {
        container.start();
        runAsAdmin(adminUrl(), """
            CREATE DATABASE custody COLLATE Latin1_General_100_BIN2_UTF8;  -- 伺服器層級設此定序會讓 xp_userlock 載入失敗（Flyway 的 sp_getapplock），所以只設在資料庫
            GO
            ALTER DATABASE custody SET READ_COMMITTED_SNAPSHOT ON;
            GO
            CREATE LOGIN custody_owner WITH PASSWORD = '%1$s', CHECK_POLICY = OFF;
            CREATE LOGIN custody_app WITH PASSWORD = '%2$s', CHECK_POLICY = OFF;
            CREATE LOGIN custody_readonly WITH PASSWORD = '%3$s', CHECK_POLICY = OFF;
            GO
            USE custody;
            ALTER DATABASE SCOPED CONFIGURATION SET IDENTITY_CACHE = OFF;
            CREATE USER custody_owner FOR LOGIN custody_owner;
            ALTER ROLE db_owner ADD MEMBER custody_owner;
            GO
            CREATE SCHEMA custody AUTHORIZATION custody_owner;
            GO
            CREATE USER custody_app FOR LOGIN custody_app WITH DEFAULT_SCHEMA = custody;
            CREATE USER custody_readonly FOR LOGIN custody_readonly WITH DEFAULT_SCHEMA = custody;
            ALTER USER custody_owner WITH DEFAULT_SCHEMA = custody;
            GO
            """.formatted(OWNER_PW, APP_PW, RO_PW));
    }

    @Override
    String adminUrl() {
        return "jdbc:sqlserver://%s:%d;encrypt=false;trustServerCertificate=true"
            .formatted(container.getHost(), container.getMappedPort(1433));
    }

    /** 字串參數以 varchar 送出：欄位是 varchar，預設的 nvarchar 參數會讓比對變成掃描，鎖範圍跟著變大。 */
    @Override
    public String url(String user) {
        return adminUrl() + ";databaseName=custody;sendStringParametersAsUnicode=false";
    }

    @Override
    String adminUser() {
        return container.getUsername();
    }

    @Override
    String adminPassword() {
        return container.getPassword();
    }

    @Override
    public boolean isSqlServer() {
        return true;
    }

    @Override
    public void insertCallLogAt(String requestId, OffsetDateTime at) {
        owner().execute("""
            disable trigger custody.trg_call_log_force on custody.call_log;
            insert into custody.call_log (request_id, logged_at, method, path, endpoint, http_status, latency_ms, ip, summary)
              values ('%s', '%s', 'GET', '/v1/ping', 'ping', 200, 1, '127.0.0.1', 'ping');
            enable trigger custody.trg_call_log_force on custody.call_log;""".formatted(requestId, at.format(LITERAL)));
    }

    @Override
    public List<LocalDate> callLogPartitionMonths() {
        List<LocalDate> bounds = owner().queryForList("""
            select cast(v.value as datetimeoffset(6)) from sys.partition_range_values v
            join sys.partition_functions f on f.function_id = v.function_id where f.name = 'pf_call_log_month'""", OffsetDateTime.class)
            .stream().map(t -> t.atZoneSameInstant(TAIPEI).toLocalDate()).toList();
        return bounds.stream().filter(b -> bounds.contains(b.plusMonths(1))).toList();
    }

    /** 併掉第 fromMonthsAhead 個月之後的邊界：從那個月起都沒有自己的分割（少了下個月月初那個邊界）。 */
    @Override
    public void dropFuturePartitionsFrom(int fromMonthsAhead) {
        LocalDate first = LocalDate.now(TAIPEI).withDayOfMonth(1).plusMonths(fromMonthsAhead);
        List<OffsetDateTime> bounds = owner().queryForList("""
            select cast(v.value as datetimeoffset(6)) from sys.partition_range_values v
            join sys.partition_functions f on f.function_id = v.function_id where f.name = 'pf_call_log_month'""", OffsetDateTime.class);
        for (OffsetDateTime b : bounds) {
            if (!b.atZoneSameInstant(TAIPEI).toLocalDate().isAfter(first)) continue;
            owner().execute("alter partition function pf_call_log_month() merge range ('" + b.format(LITERAL) + "')");
        }
    }

    /** 以擁有者在交易裡切一個新的邊界不提交：分割函式被鎖住，讀它的中繼資料要等。 */
    @Override
    public AutoCloseable holdCallLogPartitionMetadata() throws SQLException {
        Connection c = DriverManager.getConnection(url(OWNER), OWNER, password(OWNER));
        c.setAutoCommit(false);
        try (Statement st = c.createStatement()) {
            st.execute("alter partition scheme ps_call_log_month next used [PRIMARY]; "
                + "alter partition function pf_call_log_month() split range ('2099-01-01T00:00:00+08:00')");
        }
        return () -> {
            c.rollback();
            c.close();
        };
    }
}
