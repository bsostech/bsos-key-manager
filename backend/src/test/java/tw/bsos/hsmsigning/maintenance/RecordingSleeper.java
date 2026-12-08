package tw.bsos.hsmsigning.maintenance;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/** 不真的等，只記下要等多久；輪到兩輪之間的等待（成功後 24 小時、失敗後 5 分鐘）就丟 InterruptedException，讓一直跑的迴圈停下。 */
final class RecordingSleeper implements CallLogMaintenance.Sleeper {
    final List<Duration> sleeps = new ArrayList<>();

    @Override
    public void sleep(Duration d) throws InterruptedException {
        sleeps.add(d);
        if (d.equals(CallLogMaintenance.INTERVAL) || d.equals(CallLogMaintenance.RETRY_AFTER_FAILURE)) {
            throw new InterruptedException("測試只跑到下一次等待");
        }
    }
}
