package tw.bsos.hsmsigning.health;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import tw.bsos.hsmsigning.health.SystemHealth.Level;

/**
 * 校時：直接問校時伺服器（SNTP，UDP 123），比對這台主機的時鐘。容器的時鐘就是主機的時鐘，所以量到的是主機的偏差。
 * 偏差超過 1 秒警告；送出後 5 秒內沒有回應或回應不完整為嚴重（查伺服器名稱的 DNS 不在這 5 秒裡，由系統的解析設定決定）。
 * 量的是真正的系統時鐘，不用服務裡可調的時鐘。
 */
final class TimeSyncCheck implements HealthCheck {
    static final Duration TIMEOUT = Duration.ofSeconds(5);
    static final double WARN_SECONDS = 1.0;
    /** NTP 的時間從 1900 年起算，Unix 時間從 1970 年起算，差這麼多秒。 */
    private static final long NTP_EPOCH_OFFSET = 2_208_988_800L;
    private static final Clock SYSTEM = Clock.systemUTC();

    private final String server;
    private final int port;
    private final Duration timeout;

    TimeSyncCheck(String server) {
        this(server, 123, TIMEOUT);
    }

    /** 測試用：本機的假校時伺服器與較短的逾時。 */
    TimeSyncCheck(String server, int port, Duration timeout) {
        this.server = server;
        this.port = port;
        this.timeout = timeout;
    }

    @Override
    public String key() {
        return "time-sync";
    }

    @Override
    public String name() {
        return "校時";
    }

    @Override
    public String failureMessage() {
        return "問不到校時伺服器 " + server;
    }

    @Override
    public Outcome check() throws IOException {
        double offset = offsetSeconds();
        return new Outcome(offset > WARN_SECONDS ? Level.WARNING : Level.OK, Map.of("offsetSeconds", offset));
    }

    /** 偏差的絕對值（秒），四捨五入到小數三位（只在這裡進位一次）：伺服器的傳送時間對比送出與收到的中點。 */
    double offsetSeconds() throws IOException {
        byte[] request = new byte[48];
        request[0] = 0x23;   // 版本 4、client 模式
        byte[] reply = new byte[48];
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.setSoTimeout((int) timeout.toMillis());
            socket.connect(InetAddress.getByName(server), port);
            double sent = now();
            socket.send(new DatagramPacket(request, request.length));
            DatagramPacket packet = new DatagramPacket(reply, reply.length);
            socket.receive(packet);
            double received = now();
            if (packet.getLength() < 48) throw new IOException("校時伺服器的回應不完整（" + packet.getLength() + " bytes）");
            ByteBuffer b = ByteBuffer.wrap(reply);
            long seconds = Integer.toUnsignedLong(b.getInt(40));
            long fraction = Integer.toUnsignedLong(b.getInt(44));
            double remote = (seconds - NTP_EPOCH_OFFSET) + fraction / 4294967296.0;
            return BigDecimal.valueOf(Math.abs(remote - (sent + received) / 2)).setScale(3, RoundingMode.HALF_UP).doubleValue();
        }
    }

    private static double now() {
        Instant i = SYSTEM.instant();
        return i.getEpochSecond() + i.getNano() / 1e9;
    }
}
