package tw.bsos.hsmsigning;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import tw.bsos.hsmsigning.support.SqlServerDb;
import tw.bsos.hsmsigning.support.TestClockConfig;
import tw.bsos.hsmsigning.support.TestDb;

@SpringBootTest
@AutoConfigureMockMvc
@Import(TestClockConfig.class)
class SqlServerCertificateModeTest extends AbstractCertificateModeTest {
    static final TestDb DB = new SqlServerDb();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        DB.register(registry);
        certificateProperties(registry);
    }

    @Override
    TestDb db() {
        return DB;
    }
}
