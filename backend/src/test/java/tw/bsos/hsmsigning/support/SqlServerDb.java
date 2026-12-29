package tw.bsos.hsmsigning.support;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;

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
        migrate();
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
    public void insertCallLogsAt(String prefix, int count, OffsetDateTime first, int bodyBytes) {
        String body = bodyBytes == 0 ? "null" : "replicate(cast('x' as varchar(max)), " + bodyBytes + ")";
        String response = bodyBytes == 0 ? "null" : "replicate(cast('r' as varchar(max)), " + Math.min(bodyBytes, 4096) + ")";
        String filled = bodyBytes == 0 ? "'/v1/ping', 'ping', null" : "replicate('p', 3000), replicate('s', 900), replicate('e', 1500)";
        owner().execute("""
            disable trigger custody.trg_call_log_force on custody.call_log;
            with n as (select top (%d) row_number() over (order by (select null)) - 1 as i from sys.all_objects a cross join sys.all_objects b)
            insert into custody.call_log (request_id, logged_at, method, path, summary, error_message, endpoint, http_status, latency_ms, ip, request_body, response_body)
              select concat('%s', i), dateadd(second, i, cast('%s' as datetimeoffset(6))), 'GET', %s, 'ping', 200, 1, '127.0.0.1', %s, %s
              from n order by i;
            enable trigger custody.trg_call_log_force on custody.call_log;""".formatted(count, prefix, first.format(LITERAL), filled, body, response));
    }

    /** 以擁有者在交易裡改保存期限表的結構不提交（拿著結構鎖）：讀它要等，資料列版本（READ_COMMITTED_SNAPSHOT）也幫不上。 */
    @Override
    public AutoCloseable holdCallLogRetention() throws SQLException {
        Connection c = DriverManager.getConnection(url(OWNER), OWNER, password(OWNER));
        c.setAutoCommit(false);
        try (Statement st = c.createStatement()) {
            st.execute("alter table custody.call_log_retention add held int null");
        }
        return () -> {
            c.rollback();
            c.close();
        };
    }
}
