package tw.bsos.hsmsigning;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import tw.bsos.hsmsigning.support.SqlServerDb;
import tw.bsos.hsmsigning.support.TestClockConfig;
import tw.bsos.hsmsigning.support.TestDb;
import tw.bsos.hsmsigning.support.TestHsmConfig;
import tw.bsos.hsmsigning.support.TestSmtp;

@SpringBootTest
@AutoConfigureMockMvc
@Import({TestClockConfig.class, TestHsmConfig.class})
class SqlServerMailDeliveryTest extends AbstractMailDeliveryTest {
    static final TestDb DB = new SqlServerDb();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        DB.register(registry);
        gatewayProperties(registry);
        TestSmtp.register(registry);
    }

    @Override
    TestDb db() {
        return DB;
    }
}
