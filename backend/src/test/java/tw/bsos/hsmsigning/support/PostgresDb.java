package tw.bsos.hsmsigning.support;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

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
    public List<LocalDate> callLogPartitionMonths() {
        return owner().queryForList("select month from custody.call_log_partition_months()", LocalDate.class);
    }
}
