package tw.bsos.hsmsigning.support;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.OffsetDateTime;

import org.testcontainers.postgresql.PostgreSQLContainer;

public class PostgresDb extends TestDb {
    private final PostgreSQLContainer container = new PostgreSQLContainer("postgres:14");  // 最低支援版

    public PostgresDb() {
        container.start();
        runAsAdmin(container.getJdbcUrl(), """
            create role custody_owner login password '%1$s';
            create role custody_app login password '%2$s';
            create role custody_readonly login password '%3$s';
            grant create on database %4$s to custody_owner;
            alter role custody_app set search_path = custody;
            alter role custody_readonly set search_path = custody;
            """.formatted(OWNER_PW, APP_PW, RO_PW, container.getDatabaseName()));
        migrate();
    }

    @Override
    public String url(String user) {
        return container.getJdbcUrl();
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
    String adminUrl() {
        return container.getJdbcUrl();
    }

    @Override
    public boolean isSqlServer() {
        return false;
    }

    @Override
    public void insertCallLogAt(String requestId, OffsetDateTime at) {
        owner().execute("""
            begin;
            alter table custody.call_log disable trigger trg_call_log_force;
            insert into custody.call_log (request_id, logged_at, method, path, endpoint, http_status, latency_ms, ip, summary)
              values ('%s', '%s', 'GET', '/v1/ping', 'ping', 200, 1, '127.0.0.1', 'ping');
            alter table custody.call_log enable always trigger trg_call_log_force;
            commit;""".formatted(requestId, at));
    }

    @Override
    public void insertCallLogsAt(String prefix, int count, OffsetDateTime first, int bodyBytes) {
        String body = bodyBytes == 0 ? "null" : "repeat('x', " + bodyBytes + ")";
        String response = bodyBytes == 0 ? "null" : "repeat('r', " + Math.min(bodyBytes, 4096) + ")";
        String filled = bodyBytes == 0 ? "'/v1/ping', 'ping', null" : "repeat('p', 1000), repeat('s', 300), repeat('e', 500)";
        owner().execute("""
            begin;
            alter table custody.call_log disable trigger trg_call_log_force;
            insert into custody.call_log (request_id, logged_at, method, path, summary, error_message, endpoint, http_status, latency_ms, ip, request_body, response_body)
              select '%s' || i, timestamptz '%s' + make_interval(secs => i), 'GET', %s, 'ping', 200, 1, '127.0.0.1', %s, %s
              from generate_series(0, %d) i order by i;
            alter table custody.call_log enable always trigger trg_call_log_force;
            commit;""".formatted(prefix, first, filled, body, response, count - 1));
    }

    /** 以擁有者拿保存期限表最強的鎖不放：應用程式帳號讀它要等。 */
    @Override
    public AutoCloseable holdCallLogRetention() throws SQLException {
        Connection c = DriverManager.getConnection(url(OWNER), OWNER, password(OWNER));
        c.setAutoCommit(false);
        try (Statement st = c.createStatement()) {
            st.execute("lock table custody.call_log_retention in access exclusive mode");
        }
        return () -> {
            c.rollback();
            c.close();
        };
    }
}
