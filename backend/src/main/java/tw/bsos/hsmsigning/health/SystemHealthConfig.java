package tw.bsos.hsmsigning.health;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import tw.bsos.hsmsigning.db.DbVendor;

/**
 * 每日系統檢查要查哪幾項：檔案與資料夾的路徑、校時伺服器由設定給，沒給的項目不檢查，給了但檔案不存在算嚴重。
 * 呼叫紀錄的保存期限一定查；不用 compose 部署、什麼都沒設時就只查它。compose 部署時的設定在 deploy/compose.yaml。
 * 呼叫紀錄的清理（{@link CallLogPurge}）也排在同一條執行緒上，排程打開時才跑。
 */
@Configuration
class SystemHealthConfig {
    private static final Logger LOG = LoggerFactory.getLogger(SystemHealthConfig.class);

    @Bean
    SystemHealthChecker systemHealthChecker(SystemHealth health, Clock clock, DataSource dataSource, DbVendor vendor,
                                            @Value("${custody.health.schedule.enabled:true}") boolean schedule,
                                            @Value("${custody.health.interval:24h}") Duration interval,
                                            @Value("${custody.health.client-ca-crl-file:}") String crl,
                                            @Value("${custody.health.client-ca-file:}") String clientCa,
                                            @Value("${custody.health.server-ip-cert-file:}") String serverIp,
                                            @Value("${custody.health.admin-cert-file:}") String adminCert,
                                            @Value("${custody.health.server-domain-cert-file:}") String serverDomain,
                                            @Value("${custody.health.data-disk-path:}") String dataDisk,
                                            @Value("${custody.health.ntp-server:}") String ntpServer) {
        List<HealthCheck> checks = new ArrayList<>();
        if (!crl.isBlank()) checks.add(new CrlExpiryCheck("client-ca-crl", "撤銷清單", Path.of(crl.strip()), clock));
        if (!clientCa.isBlank()) checks.add(new CertificateExpiryCheck("client-ca", "客戶端憑證的 CA 憑證", Path.of(clientCa.strip()), clock));
        if (!serverIp.isBlank()) checks.add(new CertificateExpiryCheck("server-ip", "伺服器憑證（用 IP 連）", Path.of(serverIp.strip()), clock));
        if (!serverDomain.isBlank()) checks.add(new CertificateExpiryCheck("server-domain", "伺服器憑證（用網域連）", Path.of(serverDomain.strip()), clock));
        // 後台預設跟客戶 API 共用 server-ip：同一個檔就不重複列
        if (isSeparateFile(adminCert, serverIp)) checks.add(new CertificateExpiryCheck("admin-cert", "後台憑證（用 IP 連）", Path.of(adminCert.strip()), clock));
        if (!dataDisk.isBlank()) checks.add(new DataDiskCheck(Path.of(dataDisk.strip())));
        if (!ntpServer.isBlank()) checks.add(new TimeSyncCheck(ntpServer.strip()));
        checks.add(new CallLogRetentionCheck(dataSource, vendor));
        if (schedule) {
            LOG.info("每日系統檢查：{}；間隔 {}；呼叫紀錄的清理在啟動後 {} 分鐘第一次，之後同樣的間隔",
                checks.stream().map(HealthCheck::name).collect(Collectors.joining("、")), interval, SystemHealthChecker.PURGE_FIRST_DELAY.toMinutes());
        }
        CallLogPurge purge = new CallLogPurge(dataSource, vendor);
        return new SystemHealthChecker(health, checks, clock, schedule, interval, SystemHealthChecker.FIRST_RUN_WAIT,
            purge::run, SystemHealthChecker.PURGE_FIRST_DELAY);
    }

    /** 有設 file 而且跟 other 不是同一個路徑（other 沒設也算不同） */
    static boolean isSeparateFile(String file, String other) {
        if (file.isBlank()) return false;
        if (other.isBlank()) return true;
        return !Path.of(file.strip()).normalize().equals(Path.of(other.strip()).normalize());
    }
}
