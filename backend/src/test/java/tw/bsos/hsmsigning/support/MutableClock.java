package tw.bsos.hsmsigning.support;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

/** 測試用時鐘：可以固定在某個時間點並往後撥，讓速率限制的窗口不受真實時間影響。 */
public class MutableClock extends Clock {
    private volatile Instant now = Instant.parse("2026-10-30T10:00:30Z");

    public void set(Instant t) {
        now = t;
    }

    @Override
    public ZoneId getZone() {
        return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
        return this;
    }

    @Override
    public Instant instant() {
        return now;
    }
}
