package tw.bsos.hsmsigning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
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

    @Test
    void ownerCannotTruncateLogTables() {
        for (String table : List.of("admin_log", "call_log", "sign_request")) {
            assertThatThrownBy(() -> as(TestDb.OWNER).execute("truncate table custody." + table))
                .as("truncate " + table).isInstanceOf(DataAccessException.class);
        }
    }

    @Test
    void logTriggersFireEvenInReplicaMode() {
        List<String> states = as(TestDb.OWNER).queryForList("""
            select tgname || '=' || tgenabled from pg_trigger
            where not tgisinternal and tgrelid::regclass::text in ('custody.admin_log', 'custody.call_log', 'custody.sign_request')
            """, String.class);
        assertThat(states).hasSize(9).allMatch(s -> s.endsWith("=A"));
    }

    @Override
    void createPartition(LocalDate month) {
        as(TestDb.OWNER).queryForObject("select custody.call_log_create_partition(?)", Boolean.class, month);
    }

    @Override
    int ensurePartitions(String user, int monthsAhead) {
        return as(user).queryForObject("select custody.call_log_ensure_partitions(?)", Integer.class, monthsAhead);
    }

    @Override
    long dropMonth(LocalDate month, long expectedRows) {
        return as(TestDb.OWNER).queryForObject("select custody.call_log_drop_month(?, ?)", Long.class, month, expectedRows);
    }

    @Override
    LocalDate partitionMonthOf(String requestId) {
        String partition = app().queryForObject("select tableoid::regclass::text from custody.call_log where request_id = ?", String.class, requestId);
        return LocalDate.parse(partition.substring(partition.length() - 7).replace('_', '-') + "-01");
    }

    @Test
    void theCallLogSequenceKeepsItsOriginalName() {
        assertThat(as(TestDb.OWNER).queryForObject("select pg_get_serial_sequence('custody.call_log', 'seq')", String.class))
            .isEqualTo("custody.call_log_seq_seq");
    }

    @Test
    void ownerCannotDeleteOrUpdateRowsDirectlyInAMonthlyPartition() {
        ensurePartitions(TestDb.OWNER, 1);
        String requestId = "req_" + hex(14);
        db().insertCallLogAt(requestId, OffsetDateTime.now());
        String partition = "custody.call_log_" + thisMonth().toString().substring(0, 7).replace('-', '_');
        assertThatThrownBy(() -> as(TestDb.OWNER).update("delete from " + partition + " where request_id = ?", requestId))
            .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> as(TestDb.OWNER).update("update " + partition + " set summary = 'x' where request_id = ?", requestId))
            .isInstanceOf(DataAccessException.class);
    }

    @Test
    void ownerCannotTruncateAMonthlyPartitionEither() {
        ensurePartitions(TestDb.OWNER, 1);
        String partition = "custody.call_log_" + thisMonth().toString().substring(0, 7).replace('-', '_');
        assertThatThrownBy(() -> as(TestDb.OWNER).execute("truncate table " + partition)).isInstanceOf(DataAccessException.class);
    }
}
