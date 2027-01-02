package tw.bsos.hsmsigning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import tw.bsos.hsmsigning.support.SqlServerDb;
import tw.bsos.hsmsigning.support.TestDb;

@SpringBootTest
class SqlServerSchemaTest extends AbstractSchemaTest {
    static final TestDb DB = new SqlServerDb();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        tw.bsos.hsmsigning.support.TestProperties.adminKey(registry);
        DB.register(registry);
    }

    @Override
    TestDb db() {
        return DB;
    }

    @Override
    void assertSuppliedLogTimestampIsNotKept(String insertWithTimestamp, String selectStoredTimestamp) {
        app().update(insertWithTimestamp, FORGED_TIME);
        assertIsDatabaseTimeNow(app().queryForObject(selectStoredTimestamp, OffsetDateTime.class));
    }

    /** 四張表送來的時間都不算數，一律換成資料庫的時間（SQL Server 沒有欄位層 INSERT 權限，由 INSTEAD OF INSERT 觸發器自己寫入）。 */
    @Test
    void suppliedTimestampsAreReplacedByTheDatabaseClock() {
        String requestId = "req_" + shortId();
        app().update("""
            insert into custody.call_log (request_id, method, path, endpoint, http_status, latency_ms, ip, summary, logged_at)
            values (?, 'GET', '/v1/ping', 'ping', 200, 3, '127.0.0.1', 'ping', ?)""", requestId, FORGED_TIME);
        assertIsDatabaseTimeNow(app().queryForObject("select logged_at from custody.call_log where request_id = ?", OffsetDateTime.class, requestId));

        String id = newSignRequest();
        String institutionId = app().queryForObject("select institution_id from custody.sign_request where id = ?", String.class, id);
        Map<String, Object> row = app().queryForMap("select api_key_id, address from custody.sign_request where id = ?", id);
        String forgedId = "sr_" + shortId();
        app().update("""
            insert into custody.sign_request (id, request_id, institution_id, api_key_id, address, digest, status, signature_hex, latency_ms, created_at)
            values (?, ?, ?, ?, ?, ?, 'signed', ?, 5, ?)""",
            forgedId, "req_" + shortId(), institutionId, row.get("api_key_id"), row.get("address"), "0x" + "00".repeat(32), "0x" + "11".repeat(65), FORGED_TIME);
        assertIsDatabaseTimeNow(app().queryForObject("select created_at from custody.sign_request where id = ?", OffsetDateTime.class, forgedId));

        JdbcTemplate owner = as(TestDb.OWNER);
        int months = owner.queryForObject("select max(months) from custody.call_log_retention", Integer.class);   // 同樣的月數：不改變生效的保存期限
        owner.update("insert into custody.call_log_retention (months, note, set_at, set_by) values (?, 'forged time', ?, 'someone-else')", months, FORGED_TIME);
        assertIsDatabaseTimeNow(owner.queryForObject("select set_at from custody.call_log_retention where note = 'forged time'", OffsetDateTime.class));
        assertThat(owner.queryForObject("select set_by from custody.call_log_retention where note = 'forged time'", String.class)).isEqualTo(TestDb.OWNER);
    }

    /**
     * 寫入時外鍵檢查等別人的鎖超過 5 秒，仍然寫得進去。預設值在 INSERT 開始時就算好，以前用「跟資料庫差超過 5 秒就拒絕」檢查時，
     * 這種正常的寫入會被當成偽造的時間擋下。
     */
    @Test
    void aWriteThatWaitsLongOnAForeignKeyLockIsNotRejected() throws Exception {
        String id = newSignRequest();
        Map<String, Object> row = app().queryForMap("select institution_id, api_key_id, address from custody.sign_request where id = ?", id);
        try (Connection c = db().dataSource(TestDb.OWNER).getConnection()) {
            c.setAutoCommit(false);
            try (var st = c.prepareStatement("update custody.institution set updated_at = sysdatetimeoffset() where id = ?")) {
                st.setString(1, (String) row.get("institution_id"));
                st.executeUpdate();
            }
            Thread release = new Thread(() -> {
                try {
                    Thread.sleep(7_000);
                    c.commit();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            release.start();
            String waited = "sr_" + shortId();
            Instant started = Instant.now();
            app().update("""
                insert into custody.sign_request (id, request_id, institution_id, api_key_id, address, digest, status, signature_hex, latency_ms)
                values (?, ?, ?, ?, ?, ?, 'signed', ?, 5)""",
                waited, "req_" + shortId(), row.get("institution_id"), row.get("api_key_id"), row.get("address"), "0x" + "00".repeat(32), "0x" + "11".repeat(65));
            release.join();
            Instant finished = Instant.now();
            assertThat(Duration.between(started, finished)).isGreaterThan(Duration.ofSeconds(6));
            // 時間是開始寫入的那一刻（等鎖之前），跟 PostgreSQL 一樣；兩邊時鐘可能差一點，前後各放 2 秒
            Instant createdAt = app().queryForObject("select created_at from custody.sign_request where id = ?", OffsetDateTime.class, waited).toInstant();
            assertThat(createdAt).isBetween(started.minusSeconds(2), finished.plusSeconds(2));
        }
    }

    /**
     * 紀錄表的 INSTEAD OF INSERT 觸發器要列出每個欄位：表加了欄位、觸發器沒跟著改，那個欄位的值會被丟掉。
     * 寫入的欄位清單要是除了自動編號以外的每一欄；SELECT 清單同一個位置要是同名欄位，只有資料庫填的欄位換成函式。
     */
    @Test
    void insertTriggersCopyEveryColumnToItself() {
        JdbcTemplate owner = as(TestDb.OWNER);
        for (String[] t : new String[][] {{"admin_log", "trg_admin_log_force"}, {"call_log", "trg_call_log_force"},
                                          {"sign_request", "trg_sign_request_force"}, {"call_log_retention", "trg_call_log_retention_extend_only"}}) {
            String body = owner.queryForObject("select lower(definition) from sys.sql_modules where object_id = object_id(?)", String.class, "custody." + t[1]);
            String insert = body.substring(body.indexOf("insert into custody." + t[0] + " ("));
            List<String> targets = split(insert.substring(insert.indexOf('(') + 1, insert.indexOf(')')));
            List<String> sources = split(insert.substring(insert.indexOf("select ") + 7, insert.indexOf(" from inserted")));
            List<String> columns = owner.queryForList("""
                select lower(name) from sys.columns where object_id = object_id(?) and is_identity = 0 order by column_id""", String.class, "custody." + t[0]);
            assertThat(targets).as(t[1]).containsExactlyInAnyOrderElementsOf(columns);
            assertThat(sources).as(t[1]).hasSameSizeAs(targets);
            for (int i = 0; i < targets.size(); i++) {
                if (!sources.get(i).endsWith("()")) assertThat(sources.get(i)).as(t[1] + " 第 " + (i + 1) + " 欄").isEqualTo(targets.get(i));
            }
        }
    }

    private static List<String> split(String list) {
        return Arrays.stream(list.split(",")).map(String::strip).toList();
    }

    /** 存進去的是資料庫填的時間，不是送來的 FORGED_TIME。兩邊的時鐘與測試的快慢都不影響：只比到分鐘級。 */
    private static void assertIsDatabaseTimeNow(OffsetDateTime stored) {
        assertThat(Duration.between(stored.toInstant(), Instant.now()).abs()).isLessThan(Duration.ofMinutes(10));
    }

    @Override
    void assertCallLogIsAPlainTableWithoutPartitionObjects() {
        JdbcTemplate owner = as(TestDb.OWNER);
        assertThat(owner.queryForObject("select count(*) from sys.partition_functions", Integer.class)).isZero();
        assertThat(owner.queryForObject("select count(*) from sys.partition_schemes", Integer.class)).isZero();
        assertThat(owner.queryForObject("select count(*) from sys.partitions where object_id = object_id('custody.call_log') and index_id in (0, 1)", Integer.class)).isEqualTo(1);
        assertThat(owner.queryForList("select name from sys.objects where schema_id = schema_id('custody') and name like 'call_log%' and type in ('U', 'P', 'FN')", String.class))
            .containsExactlyInAnyOrder("call_log", "call_log_retention", "call_log_purge_log", "call_log_cutoff", "call_log_cutoff_for", "call_log_purge");
    }

    @Override
    void assertNoTableLockOnCallLog(JdbcTemplate purger) {
        int spid = purger.queryForObject("select @@spid", Integer.class);
        // 看別的連線拿的鎖要 VIEW SERVER STATE，用管理帳號查
        SingleConnectionDataSource admin = DB.adminDataSource();
        try {
            JdbcTemplate jdbc = new JdbcTemplate(admin);
            List<Map<String, Object>> locks = jdbc.queryForList("""
                select resource_type, request_mode, count(*) as n from sys.dm_tran_locks
                where request_session_id = ? group by resource_type, request_mode""", spid);
            System.out.println("清理的交易拿著的鎖：" + locks);
            assertThat(jdbc.queryForObject("""
                select count(*) from sys.dm_tran_locks where request_session_id = ? and resource_database_id = db_id('custody') and resource_type = 'OBJECT'
                  and resource_associated_entity_id = object_id('custody.custody.call_log') and request_mode in ('X', 'S', 'SIX')""", Integer.class, spid))
                .as("call_log 沒有升級成表鎖").isZero();
        } finally {
            admin.destroy();
        }
    }

    /**
     * 清理的預存程序不用 EXECUTE AS，靠擁有權鏈：schema custody 裡每個物件都沒有另外指定擁有者（principal_id 是 NULL，就是 schema 的擁有者），
     * 程式帳號只有預存程序的 EXECUTE，對 call_log 沒有 DELETE；唯讀帳號不能執行。
     */
    @Test
    void thePurgeProcedureReliesOnOwnershipChainingWithoutExecuteAs() {
        JdbcTemplate owner = as(TestDb.OWNER);
        assertThat(owner.queryForObject("select count(*) from sys.sql_modules where object_id = object_id('custody.call_log_purge') and execute_as_principal_id is null", Integer.class))
            .as("沒有 EXECUTE AS").isEqualTo(1);
        assertThat(owner.queryForObject("select count(*) from sys.sql_modules m join sys.objects o on o.object_id = m.object_id where o.schema_id = schema_id('custody') and m.execute_as_principal_id is not null", Integer.class))
            .as("schema 裡沒有任何模組用 EXECUTE AS").isZero();
        assertThat(owner.queryForObject("select user_name(principal_id) from sys.schemas where name = 'custody'", String.class)).isEqualTo(TestDb.OWNER);
        assertThat(owner.queryForList("select name from sys.objects where schema_id = schema_id('custody') and principal_id is not null", String.class))
            .as("沒有物件另外指定擁有者（表、預存程序、函式、觸發器）").isEmpty();
        assertThat(owner.queryForObject("select count(*) from sys.objects where schema_id = schema_id('custody') and type in ('U', 'P', 'FN', 'TR', 'V')", Integer.class)).isPositive();
        assertThat(as(TestDb.APP).queryForObject("select has_perms_by_name('custody.call_log_purge', 'OBJECT', 'EXECUTE')", Integer.class)).isEqualTo(1);
        assertThat(as(TestDb.APP).queryForObject("select has_perms_by_name('custody.call_log', 'OBJECT', 'DELETE')", Integer.class)).isZero();
        assertThat(as(TestDb.READONLY).queryForObject("select has_perms_by_name('custody.call_log_purge', 'OBJECT', 'EXECUTE')", Integer.class)).isZero();
    }

    /**
     * 資料庫還原到別台、擁有者的使用者對不上登入（孤立使用者）時，程式帳號照樣清得了：擁有權鏈不換身分。
     * 做法：刪掉 custody_owner 這個登入、用新的 SID 重建（資料庫使用者還是舊的 SID），清完再對回去。
     * 順便記下 EXECUTE AS OWNER 的寫法在這個情況下會怎樣（只印出來，不判斷）。
     */
    @Test
    void theApplicationCanStillPurgeWhenTheOwnerUserIsOrphaned() {
        db().purgeAllExpiredCallLogs();
        String expired = "req_" + hex(14);
        db().insertCallLogAt(expired, cutoff().minusDays(3));
        SingleConnectionDataSource admin = DB.adminDataSource();
        JdbcTemplate sa = new JdbcTemplate(admin);
        try {
            for (Integer spid : sa.queryForList("select session_id from sys.dm_exec_sessions where login_name = ?", Integer.class, TestDb.OWNER)) {
                sa.execute("kill " + spid);
            }
            sa.execute("drop login custody_owner");
            sa.execute("create login custody_owner with password = '" + DB.password(TestDb.OWNER) + "', check_policy = off");
            assertThat(sa.queryForObject("""
                select count(*) from custody.sys.database_principals d join sys.server_principals s on s.sid = d.sid
                where d.name = 'custody_owner'""", Integer.class)).as("擁有者的使用者成了孤立使用者").isZero();

            assertThat(db().purgeCallLog(TestDb.APP)).isEqualTo(new TestDb.Purged(1, false));
            assertThat(callLogExists(expired)).isFalse();

            sa.execute("use custody");
            sa.execute("create procedure custody.tmp_execute_as_owner with execute as owner as select user_name() as u");
            sa.execute("grant execute on custody.tmp_execute_as_owner to custody_app");
            String outcome;
            try {
                outcome = "成功，user_name() = " + app().queryForObject("exec custody.tmp_execute_as_owner", String.class);
            } catch (DataAccessException e) {
                outcome = "失敗：" + e.getMostSpecificCause().getMessage();
            }
            System.out.println("孤立使用者時 EXECUTE AS OWNER 的預存程序：" + outcome);
            sa.execute("drop procedure custody.tmp_execute_as_owner");
        } finally {
            sa.execute("use custody");
            sa.execute("alter user custody_owner with login = custody_owner");
            sa.execute("use master");
            admin.destroy();
        }
        assertThat(as(TestDb.OWNER).queryForObject("select user_name()", String.class)).as("對回去之後擁有者照常登入").isEqualTo(TestDb.OWNER);
    }
}
