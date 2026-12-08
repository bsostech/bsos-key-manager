package tw.bsos.hsmsigning.health;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.time.ZoneId;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import tw.bsos.hsmsigning.health.SystemHealth.Level;
import tw.bsos.hsmsigning.support.SqlServerDb;
import tw.bsos.hsmsigning.support.TestDb;

@SpringBootTest
class SqlServerCallLogPartitionCheckTest extends AbstractCallLogPartitionCheckTest {
    static final TestDb DB = new SqlServerDb();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        properties(DB, registry);
    }

    @Override
    TestDb db() {
        return DB;
    }

    /** 邊界用 UTC 寫（台北月初是前一天 16:00Z）也照樣算：比對下個月的邊界前先換成台北時間。 */
    @Test
    void aBoundaryWrittenInUtcStillCounts() throws Exception {
        JdbcTemplate owner = new JdbcTemplate(DB.dataSource(TestDb.OWNER));
        LocalDate third = LocalDate.now(ZoneId.of("Asia/Taipei")).withDayOfMonth(1).plusMonths(3);
        String utc = third.minusDays(1) + "T16:00:00+00:00";
        owner.execute("alter partition function pf_call_log_month() merge range ('" + third + "T00:00:00+08:00')");
        owner.execute("alter partition scheme ps_call_log_month next used [PRIMARY]; alter partition function pf_call_log_month() split range ('" + utc + "')");
        assertThat(owner.queryForObject("""
            select count(*) from sys.partition_range_values v join sys.partition_functions f on f.function_id = v.function_id
            where f.name = 'pf_call_log_month' and datepart(tzoffset, cast(v.value as datetimeoffset(6))) = 0""", Integer.class))
            .as("邊界真的存成 UTC").isEqualTo(1);
        assertAhead(check(CallLogPartitionCheck.QUERY_TIMEOUT).check(), Level.OK, 4);
    }
}
