package tw.bsos.hsmsigning;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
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

    private static LocalDate taipeiDay(OffsetDateTime t) {
        return t.atZoneSameInstant(TAIPEI).toLocalDate();
    }

    @Override
    void createPartition(LocalDate month) {
        as(TestDb.OWNER).execute("declare @n int; exec custody.call_log_create_partition '" + month + "', @n output");
    }

    @Override
    int ensurePartitions(String user, int monthsAhead) {
        return as(user).queryForObject("exec custody.call_log_ensure_partitions ?", Integer.class, monthsAhead);
    }

    @Override
    long dropMonth(LocalDate month, long expectedRows) {
        return as(TestDb.OWNER).queryForObject("exec custody.call_log_drop_month ?, ?", Long.class, month, expectedRows);
    }

    @Override
    LocalDate partitionMonthOf(String requestId) {
        OffsetDateTime lower = as(TestDb.OWNER).queryForObject("""
            select cast(v.value as datetimeoffset(6)) from custody.call_log c
            join sys.partition_functions f on f.name = 'pf_call_log_month'
            join sys.partition_range_values v on v.function_id = f.function_id and v.boundary_id = $PARTITION.pf_call_log_month(c.logged_at) - 1
            where c.request_id = ?""", OffsetDateTime.class, requestId);
        return taipeiDay(lower);
    }
}
