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

    /** 清理的預存程序以擁有者執行（EXECUTE AS OWNER），程式帳號只有 EXECUTE，唯讀帳號沒有。 */
    @Test
    void thePurgeProcedureRunsAsTheOwner() {
        JdbcTemplate owner = as(TestDb.OWNER);
        assertThat(owner.queryForObject("select execute_as_principal_id from sys.sql_modules where object_id = object_id('custody.call_log_purge')", Integer.class))
            .as("-2 是 EXECUTE AS OWNER").isEqualTo(-2);
        assertThat(as(TestDb.APP).queryForObject("select has_perms_by_name('custody.call_log_purge', 'OBJECT', 'EXECUTE')", Integer.class)).isEqualTo(1);
        assertThat(as(TestDb.APP).queryForObject("select has_perms_by_name('custody.call_log', 'OBJECT', 'DELETE')", Integer.class)).isZero();
        assertThat(as(TestDb.READONLY).queryForObject("select has_perms_by_name('custody.call_log_purge', 'OBJECT', 'EXECUTE')", Integer.class)).isZero();
    }
}
