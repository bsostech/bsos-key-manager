package tw.bsos.hsmsigning.health;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import tw.bsos.hsmsigning.health.SystemHealth.Item;
import tw.bsos.hsmsigning.health.SystemHealth.Level;

class DataDiskCheckTest {
    @TempDir Path dir;

    @Test
    void usageIsComputedLikeDfAndRoundedUp() throws IOException {
        // 已用 800、一般使用者可用 150（另有 50 是保留給 root 的）：800 ÷ 950 = 84.2% → 85%
        assertThat(DataDiskCheck.usedPercent(1000, 200, 150)).isEqualTo(85);
        assertThat(DataDiskCheck.usedPercent(1000, 200, 200)).as("整除不進位").isEqualTo(80);
        assertThat(DataDiskCheck.usedPercent(1000, 1000, 1000)).isZero();
        assertThat(DataDiskCheck.usedPercent(1000, 1, 0)).as("一般使用者已經沒有空間").isEqualTo(100);
        // 實際大小的磁碟（約 2 TB，4 KB 一個區塊）也不會溢位
        assertThat(DataDiskCheck.usedPercent(2_000_000_000_000L, 1_000_000_000_000L, 900_000_000_000L)).isEqualTo(53);
        assertThatThrownBy(() -> DataDiskCheck.usedPercent(0, 0, 0)).isInstanceOf(IOException.class);
    }

    @Test
    void eightyPercentIsAWarningAndNinetyIsCritical() {
        assertThat(DataDiskCheck.level(79)).isEqualTo(Level.OK);
        assertThat(DataDiskCheck.level(80)).isEqualTo(Level.WARNING);
        assertThat(DataDiskCheck.level(89)).isEqualTo(Level.WARNING);
        assertThat(DataDiskCheck.level(90)).isEqualTo(Level.CRITICAL);
    }

    @Test
    void measuresTheDiskOfAnExistingFolder() throws IOException {
        HealthCheck.Outcome o = new DataDiskCheck(dir).check();
        assertThat((Integer) o.fields().get("usedPercent")).isBetween(0, 100);
    }

    /** 跟原本的主機檢查一樣：資料夾不存在時 df 失敗，算「讀不出用量」。 */
    @Test
    void aMissingFolderCannotBeMeasured() {
        DataDiskCheck missing = new DataDiskCheck(dir.resolve("health"));
        assertThatThrownBy(missing::check).isInstanceOf(IOException.class);

        SystemHealth health = new SystemHealth(Clock.systemUTC());
        new SystemHealthChecker(health, List.of(missing), Clock.systemUTC(), false, Duration.ofHours(24), Duration.ofSeconds(1)).runOnce();
        Item item = health.read().items().get(0);
        assertThat(item.key()).isEqualTo("data-disk");
        assertThat(item.level()).isEqualTo(Level.CRITICAL);
        assertThat(item.fields()).containsExactly(Map.entry("message", "讀不出用量"));
    }
}
