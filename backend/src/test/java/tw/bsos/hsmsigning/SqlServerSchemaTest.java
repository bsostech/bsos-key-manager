package tw.bsos.hsmsigning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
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

    /** SQL Server 沒有欄位層 INSERT 權限，時間戳只能用觸發器檢查偏差：5 秒內可以被指定，超過就拒絕。 */
    @Test
    void timestampToleranceIsFiveSeconds() {
        String sql = "insert into custody.admin_log (logged_at, admin, admin_name, action, detail, ip, result) values (?, 'admin', 'n', 'T', 'd', '127.0.0.1', 'ok')";
        app().update(sql, OffsetDateTime.now(ZoneOffset.UTC).minusSeconds(2));
        assertThatThrownBy(() -> app().update(sql, OffsetDateTime.now(ZoneOffset.UTC).minusSeconds(30)))
            .isInstanceOf(DataAccessException.class);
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
