package tw.bsos.hsmsigning.health;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import tw.bsos.hsmsigning.support.PostgresDb;
import tw.bsos.hsmsigning.support.TestDb;

@SpringBootTest
class PostgresqlCallLogPartitionCheckTest extends AbstractCallLogPartitionCheckTest {
    static final TestDb DB = new PostgresDb();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        properties(DB, registry);
    }

    @Override
    TestDb db() {
        return DB;
    }
}
