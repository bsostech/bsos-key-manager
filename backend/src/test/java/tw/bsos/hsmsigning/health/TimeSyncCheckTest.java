package tw.bsos.hsmsigning.health;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import tw.bsos.hsmsigning.health.SystemHealth.Item;
import tw.bsos.hsmsigning.health.SystemHealth.Level;

class TimeSyncCheckTest {
    /** 正式是 5 秒；本機的假伺服器回得很快，測試用短一點的逾時。 */
    static final Duration TIMEOUT = Duration.ofMillis(300);

    /** 本機的假校時伺服器：收到一個請求就回一個，傳送時間是現在加上 skew。 */
    static void answer(DatagramSocket server, Duration skew) {
        Thread.ofPlatform().daemon().start(() -> {
            try {
                DatagramPacket req = new DatagramPacket(new byte[48], 48);
                server.receive(req);
                Instant at = Instant.now().plus(skew);
                ByteBuffer b = ByteBuffer.allocate(48);
                b.put(0, (byte) 0x24);   // 版本 4、server 模式
                b.putInt(40, (int) (at.getEpochSecond() + 2_208_988_800L));
                b.putInt(44, (int) ((long) at.getNano() * (1L << 32) / 1_000_000_000L));
                server.send(new DatagramPacket(b.array(), 48, req.getSocketAddress()));
            } catch (Exception ignored) {
                // 測試結束時關掉 socket
            }
        });
    }

    TimeSyncCheck check(DatagramSocket server) {
        return new TimeSyncCheck("127.0.0.1", server.getLocalPort(), TIMEOUT);
    }

    @Test
    void anOffsetOverOneSecondIsAWarning() throws Exception {
        try (DatagramSocket server = new DatagramSocket(0, InetAddress.getLoopbackAddress())) {
            answer(server, Duration.ofMillis(2500));
            HealthCheck.Outcome o = check(server).check();
            assertThat(o.level()).isEqualTo(Level.WARNING);
            assertThat((Double) o.fields().get("offsetSeconds")).isBetween(2.0, 3.0);
            assertThat(SystemHealth.detail(new Item("time-sync", "校時", o.level(), o.fields()))).startsWith("時間偏差 2.");
        }
    }

    @Test
    void anAccurateClockIsOkAndTheOffsetIsRoundedToMilliseconds() throws Exception {
        try (DatagramSocket server = new DatagramSocket(0, InetAddress.getLoopbackAddress())) {
            answer(server, Duration.ZERO);
            HealthCheck.Outcome o = check(server).check();
            assertThat(o.level()).isEqualTo(Level.OK);
            double offset = (Double) o.fields().get("offsetSeconds");
            assertThat(offset).isLessThan(0.5);
            assertThat(offset * 1000).isEqualTo(Math.rint(offset * 1000));
        }
    }

    @Test
    void aServerThatNeverAnswersIsCriticalAfterTheTimeout() throws Exception {
        assertThat(TimeSyncCheck.TIMEOUT).as("正式的逾時").isEqualTo(Duration.ofSeconds(5));
        try (DatagramSocket silent = new DatagramSocket(0, InetAddress.getLoopbackAddress())) {
            TimeSyncCheck check = check(silent);
            long start = System.nanoTime();
            assertThatThrownBy(check::check).isInstanceOf(SocketTimeoutException.class);
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isBetween(Duration.ofMillis(250), Duration.ofSeconds(3));

            SystemHealth health = new SystemHealth(Clock.systemUTC());
            new SystemHealthChecker(health, List.of(check), Clock.systemUTC(), false, Duration.ofHours(24), Duration.ofSeconds(1)).runOnce();
            Item item = health.read().items().get(0);
            assertThat(item.key()).isEqualTo("time-sync");
            assertThat(item.level()).isEqualTo(Level.CRITICAL);
            assertThat(item.fields()).containsExactly(Map.entry("message", "問不到校時伺服器 127.0.0.1"));
        }
    }

    @Test
    void aReplyThatIsTooShortIsAFailure() throws Exception {
        try (DatagramSocket server = new DatagramSocket(0, InetAddress.getLoopbackAddress())) {
            Thread.ofPlatform().daemon().start(() -> {
                try {
                    DatagramPacket req = new DatagramPacket(new byte[48], 48);
                    server.receive(req);
                    server.send(new DatagramPacket(new byte[12], 12, req.getSocketAddress()));
                } catch (Exception ignored) {
                    // 測試結束時關掉 socket
                }
            });
            assertThatThrownBy(check(server)::check).hasMessageContaining("不完整");
        }
    }
}
