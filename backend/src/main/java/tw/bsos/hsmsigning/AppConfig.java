package tw.bsos.hsmsigning;

import java.time.Clock;

import javax.sql.DataSource;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

import tw.bsos.hsmsigning.db.DbVendor;

@Configuration
@EnableScheduling
class AppConfig {

    /** 現在時間的唯一來源，一律 UTC。測試換成可調的時鐘；時鐘校時由部署處理。 */
    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    DbVendor dbVendor(DataSource dataSource) {
        return DbVendor.detect(dataSource);
    }
}
