package tw.bsos.hsmsigning.health;

import java.io.IOException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import tw.bsos.hsmsigning.health.SystemHealth.Level;

/**
 * 資料磁碟的用量：量資料磁碟上的一個資料夾（compose 部署時是唯讀掛進來的 data/health），80% 警告、90% 嚴重。
 * 算法與 df 的 Use% 相同：已用＝總量－剩餘，用量＝已用 ÷（已用＋一般使用者可用），無條件進位到整數。
 * 資料夾不存在或讀不出大小都算「讀不出用量」。
 */
final class DataDiskCheck implements HealthCheck {
    static final int WARN_PERCENT = 80, CRITICAL_PERCENT = 90;

    private final Path path;

    DataDiskCheck(Path path) {
        this.path = path;
    }

    @Override
    public String key() {
        return "data-disk";
    }

    @Override
    public String name() {
        return "資料磁碟";
    }

    @Override
    public String failureMessage() {
        return "讀不出用量";
    }

    @Override
    public Outcome check() throws IOException {
        FileStore store = Files.getFileStore(path);
        int used = usedPercent(store.getTotalSpace(), store.getUnallocatedSpace(), store.getUsableSpace());
        return new Outcome(level(used), Map.of("usedPercent", used));
    }

    static Level level(int usedPercent) {
        return usedPercent >= CRITICAL_PERCENT ? Level.CRITICAL : usedPercent >= WARN_PERCENT ? Level.WARNING : Level.OK;
    }

    /** total、free、available 對應 statvfs 的 f_blocks、f_bfree、f_bavail（乘上區塊大小），df 用的也是這三個。 */
    static int usedPercent(long total, long free, long available) throws IOException {
        long used = total - free;
        long base = used + available;
        if (used < 0 || base <= 0) throw new IOException("磁碟大小不合理：total=" + total + " free=" + free + " available=" + available);
        return (int) Math.ceilDiv(used * 100, base);
    }
}
