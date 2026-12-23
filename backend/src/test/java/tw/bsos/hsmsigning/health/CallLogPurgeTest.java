package tw.bsos.hsmsigning.health;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import tw.bsos.hsmsigning.health.CallLogPurge.Batch;
import tw.bsos.hsmsigning.health.CallLogPurge.Run;

@ExtendWith(OutputCaptureExtension.class)
class CallLogPurgeTest {
    /** 依序回這些結果；用完之後丟出 error（沒給就回沒有剩）。 */
    static final class Scripted implements CallLogPurge.Database {
        final Deque<Batch> batches;
        final Exception error;
        int calls;

        Scripted(Exception error, Batch... batches) {
            this.batches = new ArrayDeque<>(List.of(batches));
            this.error = error;
        }

        @Override
        public Batch purge() throws Exception {
            calls++;
            if (batches.isEmpty()) {
                if (error != null) throw error;
                return new Batch(0, false);
            }
            return batches.poll();
        }
    }

    final List<Duration> sleeps = new ArrayList<>();

    CallLogPurge purge(CallLogPurge.Database db, Duration maxRun) {
        return new CallLogPurge(db, sleeps::add, CallLogPurge.PAUSE, maxRun);
    }

    @Test
    void itKeepsCallingUntilNothingIsLeftAndPausesBetweenBatches(CapturedOutput out) {
        Scripted db = new Scripted(null, new Batch(2000, true), new Batch(2000, true), new Batch(1, false));
        assertThat(purge(db, CallLogPurge.MAX_RUN).run()).isEqualTo(new Run(4001, false));
        assertThat(db.calls).isEqualTo(3);
        assertThat(sleeps).containsExactly(Duration.ofMillis(200), Duration.ofMillis(200));
        assertThat(out.getOut()).contains("hsm-call-log 清理呼叫紀錄：刪了 4001 筆過期的資料");
    }

    @Test
    void nothingExpiredOrAnotherPurgeHoldingTheLockIsOneCallAndNoLog(CapturedOutput out) {
        Scripted db = new Scripted(null, new Batch(0, false));
        assertThat(purge(db, CallLogPurge.MAX_RUN).run()).isEqualTo(new Run(0, false));
        assertThat(db.calls).isEqualTo(1);
        assertThat(sleeps).isEmpty();
        assertThat(out.getOut()).doesNotContain("hsm-call-log");
    }

    @Test
    void itStopsAfterTheMaximumRunTimeAndLeavesTheRestForNextTime(CapturedOutput out) {
        Scripted db = new Scripted(null, new Batch(2000, true), new Batch(2000, true));
        // 上限比一次暫停還短：第一批之後就停
        assertThat(purge(db, Duration.ofMillis(100)).run()).isEqualTo(new Run(2000, false));
        assertThat(db.calls).isEqualTo(1);
        assertThat(out.getOut()).contains("還有過期的資料下次再清");
        assertThat(CallLogPurge.MAX_RUN).isEqualTo(Duration.ofMinutes(5));
    }

    @Test
    void anErrorIsOneLogLineAndNothingIsThrown(CapturedOutput out) {
        Scripted db = new Scripted(new SQLException("permission denied for function call_log_purge\nsecond line"), new Batch(2000, true));
        assertThat(purge(db, CallLogPurge.MAX_RUN).run()).isEqualTo(new Run(2000, true));
        List<String> lines = out.getOut().lines().filter(l -> l.contains("hsm-call-log")).toList();
        assertThat(lines).hasSize(1);
        assertThat(lines.get(0)).contains("hsm-call-log user.warning 清理呼叫紀錄失敗，這次刪了 2000 筆：java.sql.SQLException: permission denied for function call_log_purge second line");
        assertThat(out.getOut()).doesNotContain("\tat ");
    }

    @Test
    void anInterruptStopsQuietly(CapturedOutput out) {
        Scripted db = new Scripted(null, new Batch(5, true), new Batch(5, true));
        CallLogPurge p = new CallLogPurge(db, d -> { throw new InterruptedException(); }, CallLogPurge.PAUSE, CallLogPurge.MAX_RUN);
        try {
            assertThat(p.run()).isEqualTo(new Run(5, false));
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
        assertThat(out.getOut()).doesNotContain("hsm-call-log");
    }
}
