package tw.bsos.hsmsigning.admin;

import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 冷卻期到了的變更，每 30 秒套用一次（測試關掉，直接呼叫 {@link PendingChangeService#applyDue}）。生效最多晚 30 秒。 */
@Component
@ConditionalOnProperty(name = "custody.security.schedule.enabled", havingValue = "true", matchIfMissing = true)
class PendingChangeScheduler {
    private static final Logger LOG = LoggerFactory.getLogger(PendingChangeScheduler.class);

    private final PendingChangeService changes;

    PendingChangeScheduler(PendingChangeService changes) {
        this.changes = changes;
    }

    @Scheduled(initialDelay = 10, fixedDelay = 30, timeUnit = TimeUnit.SECONDS)
    void applyDue() {
        try {
            int n = changes.applyDue();
            if (n > 0) LOG.info("套用了 {} 筆冷卻期到了的變更", n);
        } catch (RuntimeException e) {
            LOG.error("套用冷卻期到了的變更失敗", e);
        }
    }
}
