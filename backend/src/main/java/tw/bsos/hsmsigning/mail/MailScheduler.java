package tw.bsos.hsmsigning.mail;

import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "custody.mail.schedule.enabled", havingValue = "true", matchIfMissing = true)
class MailScheduler {
    private static final Logger LOG = LoggerFactory.getLogger(MailScheduler.class);

    private final MailJobs jobs;

    MailScheduler(MailJobs jobs) {
        this.jobs = jobs;
    }

    @Scheduled(cron = "0 5 * * * *", zone = "Asia/Taipei")
    void hourly() {
        try {
            jobs.checkCallAnomaly();
        } catch (RuntimeException e) {
            LOG.error("檢查呼叫異常失敗", e);
        }
        try {
            jobs.checkCertExpiry();
        } catch (RuntimeException e) {
            LOG.error("檢查憑證到期失敗", e);
        }
        try {
            jobs.checkSystemHealth();
        } catch (RuntimeException e) {
            LOG.error("檢查系統檢查結果失敗", e);
        }
    }

    // 第一次在啟動後 5 秒就檢查，不等一個間隔：客戶 API ping 的 keyStore 取自這裡（HsmService#info），重啟後不要空太久
    @Scheduled(initialDelay = 5, fixedDelayString = "${custody.mail.hsm-check-seconds:60}", timeUnit = TimeUnit.SECONDS)
    void hsm() {
        try {
            jobs.checkHsm();
        } catch (RuntimeException e) {
            LOG.error("檢查 HSM 連線失敗", e);
        }
    }
}
