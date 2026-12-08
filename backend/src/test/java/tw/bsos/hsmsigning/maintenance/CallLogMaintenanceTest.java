package tw.bsos.hsmsigning.maintenance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import tw.bsos.hsmsigning.HsmSigningApplication;

/** 維護模式不需要資料庫的部分：CSV 筆數、資料庫連不上時的等待與重試、進入點（另開一個 JVM，跟容器裡一樣從 main 進來）。 */
class CallLogMaintenanceTest {
    /** 每一行都是 <UTC 時間> hsm-call-log …，沒有別的輸出（Spring 的啟動訊息、驅動程式的日誌）。 */
    static final String LINE = "\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}Z hsm-call-log .+";

    @TempDir Path archive;

    static long count(String csv) throws IOException {
        return CallLogMaintenance.countCsvRecords(new ByteArrayInputStream(csv.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void csvRecordsAreCountedByTheCsvRulesNotByLines() throws IOException {
        assertThat(count("")).isZero();
        assertThat(count("seq,summary\n")).as("只有標題列").isEqualTo(1);
        assertThat(count("seq,summary\n1,ping\n2,\"第一行\n第二行\"\n")).as("引號裡的換行不是一列的結尾").isEqualTo(3);
        assertThat(count("seq,summary\n1,\"他說 \"\"好\"\"，\n然後\"\"\"\n")).as("引號裡兩個引號是一個引號").isEqualTo(2);
        assertThat(count("seq,summary\n1,\"a,b\"\n2,")).as("最後一列沒有換行").isEqualTo(3);
        assertThat(count("seq,summary\r\n1,ping\r\n")).isEqualTo(2);
        assertThatThrownBy(() -> count("seq,summary\n1,\"斷在引號裡\n")).isInstanceOf(IOException.class).hasMessage("CSV 的引號沒有成對，備份不完整");
    }

    static int closedPort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    @Test
    void whenTheDatabaseIsDownTheRoundWaitsAboutFiveMinutesThenLogsCritAndTriesAgainFiveMinutesLater() throws Exception {
        MaintenanceSettings settings = new MaintenanceSettings("jdbc:postgresql://127.0.0.1:" + closedPort() + "/custody", "custody_owner", "x", 60);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        RecordingSleeper sleeper = new RecordingSleeper();
        CallLogMaintenance m = new CallLogMaintenance(settings::connect, 60, archive, CallLogMaintenance.LOCK_TIMEOUT, sleeper,
            new PrintStream(out, true, StandardCharsets.UTF_8));

        assertThatThrownBy(m::runForever).as("容器不會結束：迴圈只在測試的等待被打斷時停下").isInstanceOf(InterruptedException.class);

        List<Duration> expected = new ArrayList<>(Collections.nCopies(60, Duration.ofSeconds(5)));
        expected.add(Duration.ofMinutes(5));
        assertThat(sleeper.sleeps).as("每 5 秒試一次、等滿 5 分鐘（每次都馬上被拒，等的都是間隔），之後隔 5 分鐘").isEqualTo(expected);
        List<String> lines = out.toString(StandardCharsets.UTF_8).lines().toList();
        assertThat(lines).allMatch(l -> l.matches(LINE)).hasSize(2);
        assertThat(lines.get(0)).contains("hsm-call-log 連不上資料庫，每 5 秒再試，最多等 5 分鐘：Connection to 127.0.0.1:");
        assertThat(lines.get(1)).contains("hsm-call-log CRIT 分割維護沒有完成：等了 5 分鐘還是連不上資料庫（Connection to 127.0.0.1:")
            .endsWith("）；還沒卸下的月份留在資料庫，5 分鐘後再試");
    }

    /** JVM 自己會讀的環境變數：開發機上設了的話，子程序多印一行 Picked up … 或換了參數。 */
    static final Set<String> JVM_OPTIONS = Set.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS");

    static Process startMaintenanceMode(Map<String, String> env) throws IOException {
        ProcessBuilder pb = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-cp", System.getProperty("java.class.path"), HsmSigningApplication.class.getName(), CallLogMaintenance.COMMAND);
        pb.environment().keySet().removeIf(k -> k.startsWith("CUSTODY_") || k.startsWith("HSM_") || JVM_OPTIONS.contains(k));
        pb.environment().putAll(env);
        return pb.redirectErrorStream(true).start();
    }

    @Test
    void aWrongSettingStopsTheMaintenanceModeBeforeSpringOrTheDatabaseWithEachProblemNamed() throws Exception {
        Process p = startMaintenanceMode(Map.of("HSM_CALL_LOG_RETENTION_MONTHS", "0", "CUSTODY_DB_URL", "jdbc:postgresql://127.0.0.1:1/custody",
            "CUSTODY_OWNER_USER", "custody_owner", "CUSTODY_OWNER_PASSWORD", "x"));
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.exitValue()).as(output).isEqualTo(1);
        assertThat(output.lines().toList()).as("只有一行，沒有 Spring 的啟動訊息").singleElement().satisfies(l -> {
            assertThat(l).matches(LINE);
            assertThat(l).endsWith(" hsm-call-log CRIT 設定有誤，維護模式沒有啟動：HSM_CALL_LOG_RETENTION_MONTHS 要是 1 到 1200 的整數，現在是「0」");
        });
    }

    @Test
    void theMaintenanceModeKeepsRunningWithoutSpringAndExitsWithZeroOnStop() throws Exception {
        Process p = startMaintenanceMode(Map.of("CUSTODY_DB_URL", "jdbc:postgresql://127.0.0.1:" + closedPort() + "/custody",
            "CUSTODY_OWNER_USER", "custody_owner", "CUSTODY_OWNER_PASSWORD", "x"));
        List<String> lines = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch logged = new CountDownLatch(1);
        Thread reader = Thread.ofVirtual().start(() -> {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                for (String l; (l = r.readLine()) != null; ) {
                    lines.add(l);
                    logged.countDown();
                }
            } catch (IOException e) {
                // 程序結束時串流關閉
            }
        });
        try {
            // 資料庫連不上：每一輪先等資料庫，記一行「連不上資料庫」，表示已經在跑維護
            assertThat(logged.await(60, TimeUnit.SECONDS)).isTrue();
            assertThat(p.waitFor(2, TimeUnit.SECONDS)).as("等資料庫時不結束：" + lines).isFalse();
        } finally {
            p.destroy();   // SIGTERM，跟 docker stop 一樣
        }
        assertThat(p.waitFor(30, TimeUnit.SECONDS)).isTrue();
        reader.join(5000);
        assertThat(p.exitValue()).as("收到停止訊號以 0 結束").isZero();
        assertThat(lines).as("只有維護的日誌，沒有 Spring 或驅動程式的訊息").isNotEmpty().allMatch(l -> l.matches(LINE));
        assertThat(lines.get(0)).contains(" hsm-call-log 連不上資料庫，每 5 秒再試");
    }
}
