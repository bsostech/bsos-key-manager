package tw.bsos.hsmsigning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import tw.bsos.hsmsigning.support.PostgresDb;
import tw.bsos.hsmsigning.support.TestDb;

@SpringBootTest
class PostgresqlSchemaTest extends AbstractSchemaTest {
    static final TestDb DB = new PostgresDb();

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
        assertThatThrownBy(() -> app().update(insertWithTimestamp, FORGED_TIME))
            .isInstanceOf(DataAccessException.class);
    }

    @Test
    void ownerCannotTruncateLogTables() {
        for (String table : List.of("admin_log", "call_log", "sign_request", "call_log_retention", "call_log_purge_log")) {
            assertThatThrownBy(() -> as(TestDb.OWNER).execute("truncate table custody." + table))
                .as("truncate " + table).isInstanceOf(DataAccessException.class);
        }
    }

    @Test
    void logTriggersFireEvenInReplicaMode() {
        List<String> states = as(TestDb.OWNER).queryForList("""
            select tgname || '=' || tgenabled from pg_trigger
            where not tgisinternal and tgrelid::regclass::text in ('custody.admin_log', 'custody.call_log', 'custody.sign_request',
              'custody.call_log_retention', 'custody.call_log_purge_log')
            """, String.class);
        assertThat(states).hasSize(15).allMatch(s -> s.endsWith("=A"));
    }

    @Override
    void assertCallLogIsAPlainTableWithoutPartitionObjects() {
        JdbcTemplate owner = as(TestDb.OWNER);
        assertThat(owner.queryForObject("select relkind::text from pg_class where oid = 'custody.call_log'::regclass", String.class)).isEqualTo("r");
        assertThat(owner.queryForObject("select count(*) from pg_inherits where inhparent = 'custody.call_log'::regclass", Integer.class)).isZero();
        assertThat(owner.queryForList("""
            select p.proname from pg_proc p join pg_namespace n on n.oid = p.pronamespace
            where n.nspname = 'custody' and p.proname like 'call_log%'""", String.class))
            .containsExactlyInAnyOrder("call_log_cutoff", "call_log_cutoff_for", "call_log_delete_expired_only", "call_log_retention_extend_only", "call_log_purge");
        assertThat(owner.queryForObject("select count(*) from pg_class c join pg_namespace n on n.oid = c.relnamespace where n.nspname = 'custody' and c.relname like 'call_log\\_2%'", Integer.class))
            .as("沒有月份的分割").isZero();
    }

    /** 清理函式以擁有者的權限執行，search_path 固定，程式帳號只有 EXECUTE。 */
    @Test
    void thePurgeFunctionRunsAsTheOwnerWithAFixedSearchPath() {
        Map<String, Object> f = as(TestDb.OWNER).queryForMap("""
            select p.prosecdef, pg_get_userbyid(p.proowner) as owner, array_to_string(p.proconfig, ',') as config,
                   has_function_privilege('custody_app', p.oid, 'execute') as app,
                   has_function_privilege('custody_readonly', p.oid, 'execute') as readonly
            from pg_proc p where p.oid = 'custody.call_log_purge()'::regprocedure""");
        assertThat(f).containsEntry("prosecdef", true).containsEntry("owner", TestDb.OWNER)
            .containsEntry("config", "search_path=pg_catalog, custody, pg_temp").containsEntry("app", true).containsEntry("readonly", false);
        assertThat(as(TestDb.OWNER).queryForObject("select has_table_privilege('custody_app', 'custody.call_log', 'delete')", Boolean.class)).isFalse();
        assertThat(as(TestDb.OWNER).queryForObject("select reloptions::text from pg_class where oid = 'custody.call_log'::regclass", String.class))
            .contains("autovacuum_vacuum_scale_factor=0.01");
    }

    @Test
    void theCallLogSequenceKeepsItsOriginalName() {
        assertThat(as(TestDb.OWNER).queryForObject("select pg_get_serial_sequence('custody.call_log', 'seq')", String.class))
            .isEqualTo("custody.call_log_seq_seq");
    }
}
