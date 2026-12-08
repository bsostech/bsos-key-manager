package tw.bsos.hsmsigning.maintenance;

import java.io.BufferedOutputStream;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import org.postgresql.PGConnection;

/**
 * 呼叫紀錄的分割維護（維護模式）。compose 的 call-log-maintenance 容器用後端的映像檔、command 給 {@value #COMMAND}，
 * {@code HsmSigningApplication.main} 看到這個參數就跑這裡，不建立 Spring context（不開 18080 埠）。只支援 PostgreSQL。
 * <p>
 * 每一輪：
 * <ol>
 * <li>等資料庫連得上（每 5 秒試一次，最多等 5 分鐘），用擁有者帳號開一條連線，{@code lock_timeout} 設 5 秒。</li>
 * <li>預建到四個月後的分割（PostgreSQL 沒有分割的月份寫不進去，月初所有 API 呼叫都會失敗）。這一步不碰備份資料夾，
 *     資料夾有問題（沒掛上、沒權限）也照樣預建，之後的步驟才失敗。</li>
 * <li>清掉上次中斷留下的暫存檔（備份資料夾裡 {@code .call_log_} 開頭的檔）。</li>
 * <li>超過保存期限的月份依序：匯出成 CSV.gz 暫存檔，用 CSV 的規則逐筆數過、跟資料庫一致才換成正式檔名，寫 {@code .sha256}，
 *     檔案與資料夾都 fsync 之後才卸下（卸下由資料庫函式再數一次，不一致也不卸）。</li>
 * </ol>
 * 預建與卸下都要拿 call_log 最強的鎖，等不到時隔 10 秒再試，最多重試 3 次（卸下時不重新匯出）。
 * 任何一步失敗就停在那裡，那個月份留在資料庫：記一行 {@code hsm-call-log CRIT}，5 分鐘後整輪重來（重新匯出，換掉同名的備份）。
 * 成功就隔 24 小時再跑。
 * <p>
 * 日誌直接印到 stdout，格式沿用原本的腳本：{@code <UTC 時間> hsm-call-log …}。擁有者的每一句都進資料庫的語句日誌（見 {@link MaintenanceSettings#connect}）。
 */
public final class CallLogMaintenance {
    public static final String COMMAND = "call-log-maintenance";
    static final Path ARCHIVE = Path.of("/archive");
    static final int MONTHS_AHEAD = 4;
    static final Duration INTERVAL = Duration.ofHours(24);
    static final Duration RETRY_AFTER_FAILURE = Duration.ofMinutes(5);
    /** 等資料庫連得上：每隔這麼久試一次。 */
    static final Duration DB_WAIT_INTERVAL = Duration.ofSeconds(5);
    /** 等資料庫連得上：最多等這麼久（含每次連線本身花的時間）。 */
    static final Duration DB_WAIT = Duration.ofMinutes(5);
    static final Duration LOCK_TIMEOUT = Duration.ofSeconds(5);
    static final Duration LOCK_RETRY_DELAY = Duration.ofSeconds(10);
    static final int LOCK_RETRIES = 3;
    /** 等鎖逾時（lock_timeout）的 SQLState。 */
    static final String LOCK_NOT_AVAILABLE = "55P03";
    /** 資料庫啟動或關閉中、還不接受連線的 SQLState。 */
    static final String CANNOT_CONNECT_NOW = "57P03";
    /** 暫存檔都以這個開頭，正式的備份不會（call_log_ 開頭）。 */
    static final String TEMP_PREFIX = ".call_log_";
    private static final DateTimeFormatter MONTH_SUFFIX = DateTimeFormatter.ofPattern("uuuu_MM");
    private static final int BUFFER = 1 << 16;

    /** 開一條擁有者帳號的連線；測試換成連不上的位址或指定次數才連得上。 */
    interface Connector {
        Connection connect() throws SQLException;
    }

    /** 等待；測試換成只記下要等多久、不真的等。 */
    interface Sleeper {
        void sleep(Duration d) throws InterruptedException;
    }

    /** 這一輪沒有完成的原因，訊息就是 CRIT 那一行的內容。 */
    static final class Failure extends Exception {
        Failure(String message) {
            super(message);
        }
    }

    /** 寫進暫存檔的內容。 */
    private interface Content {
        void writeTo(OutputStream out) throws Exception;
    }

    /** 寫完、換成正式檔名之前的檢查；不通過就丟例外，暫存檔刪掉。 */
    private interface Check {
        void check(Path written) throws Exception;
    }

    private final Connector connector;
    private final int retentionMonths;
    private final Path archive;
    private final Duration lockTimeout;
    private final Sleeper sleeper;
    private final PrintStream out;

    /** lockTimeout 要是整數秒；正式是 {@link #LOCK_TIMEOUT}，測試調短。 */
    CallLogMaintenance(Connector connector, int retentionMonths, Path archive, Duration lockTimeout, Sleeper sleeper, PrintStream out) {
        this.connector = connector;
        this.retentionMonths = retentionMonths;
        this.archive = archive;
        this.lockTimeout = lockTimeout;
        this.sleeper = sleeper;
        this.out = out;
    }

    /**
     * 維護模式的進入點，不會回來。設定不對就印出每一個錯的設定、以 1 結束（容器結束，compose 會再啟動它）；設定對就一直跑下去。
     * 收到停止訊號（docker stop）以 0 結束，跟原本的排程腳本一樣。中途停下也安全：暫存檔下一輪會清掉；卸下已經送出的話，
     * 資料庫可能照樣做完，但那個月份的備份在送出卸下之前就已經寫進磁碟。其他意外的錯誤記一行 CRIT，以 1 結束；記憶體不夠時可能連這一行都配置不出來，所以容器另外給 JVM -XX:+ExitOnOutOfMemoryError，由 JVM 印出原因再結束。
     */
    public static void run(Map<String, String> env) {
        PrintStream out = new PrintStream(new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8);
        try {
            start(MaintenanceSettings.load(env, MaintenanceSettings.SECRETS), out);
        } catch (MaintenanceSettings.Invalid e) {
            for (String problem : e.problems()) log(out, "CRIT 設定有誤，維護模式沒有啟動：" + problem);
            System.exit(1);
        }
    }

    private static void start(MaintenanceSettings settings, PrintStream out) {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> Runtime.getRuntime().halt(0)));
        try {
            new CallLogMaintenance(settings::connect, settings.retentionMonths(), ARCHIVE, LOCK_TIMEOUT, Thread::sleep, out).runForever();
        } catch (Throwable t) {
            try {
                log(out, "CRIT 維護模式意外停止：" + oneLine(String.valueOf(t)));
            } finally {
                // 用 halt 結束：不跑上面停止訊號的 hook（它以 0 結束）
                Runtime.getRuntime().halt(1);
            }
        }
    }

    void runForever() throws InterruptedException {
        while (true) {
            sleeper.sleep(runRoundAndLog() ? INTERVAL : RETRY_AFTER_FAILURE);
        }
    }

    /** 跑一輪；沒有完成就記一行 CRIT，不往外丟。回傳這一輪有沒有完成。 */
    boolean runRoundAndLog() throws InterruptedException {
        try {
            runRound();
            return true;
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception e) {
            log("CRIT 分割維護沒有完成：" + reason(e) + "；還沒卸下的月份留在資料庫，" + RETRY_AFTER_FAILURE.toMinutes() + " 分鐘後再試");
            return false;
        }
    }

    void runRound() throws Exception {
        try (Connection c = waitForDatabase(); Statement st = c.createStatement()) {
            st.execute("set lock_timeout = '" + lockTimeout.toSeconds() + "s'");
            // 先預建，之後才碰備份資料夾：資料夾有問題也不影響下個月寫得進呼叫紀錄
            long created = withLockRetry("預建分割", st, "select custody.call_log_ensure_partitions(" + MONTHS_AHEAD + ")");
            if (created > 0) log("預建 " + created + " 個月份的分割");
            removeTempFiles();
            for (LocalDate month : expiredMonths(st)) archiveAndDrop(c, st, month);
        }
        log("完成");
    }

    private void removeTempFiles() throws IOException {
        try (DirectoryStream<Path> leftovers = Files.newDirectoryStream(archive, TEMP_PREFIX + "*")) {
            for (Path p : leftovers) {
                if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) continue;
                Files.delete(p);
                log("清掉上次中斷留下的暫存檔 " + p.getFileName());
            }
        }
    }

    /**
     * 資料庫還沒起來就每 5 秒再試，最多等 5 分鐘（開機時各容器起來的順序不一定）。等了多久算的是每次連線花的時間加上
     * 中間的間隔：資料庫的容器停掉時，每次連線要等作業系統回報連不到才失敗。只等連不上（SQLState 08 類）與
     * 資料庫還不接受連線（{@value #CANNOT_CONNECT_NOW}）；帳號密碼不對之類的不等，這一輪直接算失敗。
     */
    private Connection waitForDatabase() throws Failure, SQLException, InterruptedException {
        Duration waited = Duration.ZERO;
        while (true) {
            long start = System.nanoTime();
            try {
                return connector.connect();
            } catch (SQLException e) {
                if (!unreachable(e)) throw e;
                if (waited.isZero()) log("連不上資料庫，每 " + DB_WAIT_INTERVAL.toSeconds() + " 秒再試，最多等 " + DB_WAIT.toMinutes() + " 分鐘：" + oneLine(e.getMessage()));
                waited = waited.plusNanos(System.nanoTime() - start);
                if (waited.compareTo(DB_WAIT) >= 0) {
                    throw new Failure("等了 " + DB_WAIT.toMinutes() + " 分鐘還是連不上資料庫（" + oneLine(e.getMessage()) + "）");
                }
                sleeper.sleep(DB_WAIT_INTERVAL);
                waited = waited.plus(DB_WAIT_INTERVAL);
            }
        }
    }

    static boolean unreachable(SQLException e) {
        String state = e.getSQLState();
        return state != null && (state.startsWith("08") || state.equals(CANNOT_CONNECT_NOW));
    }

    /**
     * 執行一句要拿 call_log 母表最強的鎖的 SQL（預建分割、卸下月份）。其他連線佔著 call_log（例如還沒結束的查詢）時，
     * 等 lock_timeout 就放棄，排在後面的客戶 API 寫入最多也只多等這麼久。隔 10 秒再試，最多重試 3 次；還是拿不到，這一輪算失敗。
     */
    private long withLockRetry(String what, Statement st, String sql) throws Exception {
        for (int retry = 1; ; retry++) {
            try {
                return queryLong(st, sql);
            } catch (SQLException e) {
                if (!LOCK_NOT_AVAILABLE.equals(e.getSQLState())) throw e;
                if (retry > LOCK_RETRIES) throw new Failure(what + "：等不到鎖，重試 " + LOCK_RETRIES + " 次都沒有成功");
                log(what + "：等不到鎖（其他連線佔著 call_log，等了 " + lockTimeout.toSeconds() + " 秒），"
                    + LOCK_RETRY_DELAY.toSeconds() + " 秒後重試（第 " + retry + " 次，最多 " + LOCK_RETRIES + " 次）");
                sleeper.sleep(LOCK_RETRY_DELAY);
            }
        }
    }

    /** 超過保存期限的月份（舊的在前）。期限的算法與原本的腳本相同：台北時間的這個月月初往前推保存月數，比它早的月份到期。 */
    private List<LocalDate> expiredMonths(Statement st) throws SQLException {
        List<LocalDate> months = new ArrayList<>();
        try (ResultSet rs = st.executeQuery("select month from custody.call_log_partition_months() where month < "
                + "(date_trunc('month', clock_timestamp() at time zone 'Asia/Taipei') - make_interval(months => " + retentionMonths + "))::date order by month")) {
            while (rs.next()) months.add(rs.getObject(1, LocalDate.class));
        }
        return months;
    }

    private void archiveAndDrop(Connection c, Statement st, LocalDate month) throws Exception {
        String name = "call_log_" + month.format(MONTH_SUFFIX);
        Path file = archive.resolve(name + ".csv.gz");
        long expected = queryLong(st, "select count(*) from custody." + name);

        // 雜湊邊寫邊算（寫進檔案的就是壓縮後的位元組）；筆數寫完再從檔案解壓數，跟資料庫一致才換成正式檔名
        MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
        replaceFile(file, raw -> {
            try (OutputStream gz = new GZIPOutputStream(new DigestOutputStream(raw, sha256), BUFFER)) {
                c.unwrap(PGConnection.class).getCopyAPI()
                    .copyOut("copy (select * from custody." + name + " order by seq) to stdout with (format csv, header)", gz);
            }
        }, written -> {
            long records;
            try (InputStream in = new GZIPInputStream(Files.newInputStream(written), BUFFER)) {
                records = countCsvRecords(in);
            }
            if (records == 0) throw new Failure(name + " 備份沒有標題列，沒有卸下");
            long archived = records - 1;
            if (archived != expected) throw new Failure(name + " 備份筆數 " + archived + " 與資料庫 " + expected + " 不一致，沒有卸下");
        });
        // 跟 sha256sum 的輸出相同（雜湊、兩個空白、檔名），在備份資料夾裡可以直接 sha256sum -c 驗證
        byte[] checksum = (HexFormat.of().formatHex(sha256.digest()) + "  " + file.getFileName() + "\n").getBytes(StandardCharsets.US_ASCII);
        replaceFile(file.resolveSibling(file.getFileName() + ".sha256"), raw -> raw.write(checksum), written -> { });
        fsyncDirectory(archive);

        long dropped = withLockRetry("卸下 " + name, st, "select custody.call_log_drop_month('" + month + "', " + expected + ")");
        log("卸下 " + name + "：" + dropped + " 筆，備份在 " + file);
    }

    /**
     * 先寫成暫存檔（{@code .call_log_} 開頭、權限 600），檢查過、寫進磁碟（fsync）才換成正式檔名：正式檔名的檔一定是完整的。
     * 失敗時刪掉暫存檔；被停掉來不及刪的，下一輪清掉。
     */
    private void replaceFile(Path target, Content content, Check check) throws Exception {
        Path tmp = Files.createTempFile(archive, "." + target.getFileName() + ".", "");
        try {
            try (OutputStream raw = new BufferedOutputStream(Files.newOutputStream(tmp), BUFFER)) {
                content.writeTo(raw);
            }
            check.check(tmp);
            fsync(tmp);
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /**
     * 數 CSV 有幾列（含標題列）：引號裡的換行不算一列的結尾（呼叫紀錄的本文可能有換行），所以不能數行數。
     * PostgreSQL 匯出的 CSV 只有用引號包起來的欄位裡才會出現引號（裡面的引號寫成兩個），只要記住現在是不是在引號裡。
     * UTF-8 的多位元組字元裡不會出現引號與換行這兩個位元組，可以直接數位元組。引號沒有成對表示檔案不完整。
     */
    static long countCsvRecords(InputStream in) throws IOException {
        byte[] buf = new byte[BUFFER];
        long records = 0;
        boolean quoted = false;
        boolean partial = false;
        for (int n; (n = in.read(buf)) > 0; ) {
            for (int i = 0; i < n; i++) {
                byte b = buf[i];
                if (b == '\n' && !quoted) {
                    records++;
                    partial = false;
                } else {
                    if (b == '"') quoted = !quoted;
                    partial = true;
                }
            }
        }
        if (quoted) throw new IOException("CSV 的引號沒有成對，備份不完整");
        return partial ? records + 1 : records;   // 最後一列後面沒有換行
    }

    private static long queryLong(Statement st, String sql) throws SQLException {
        try (ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    static void fsync(Path file) throws IOException {
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.WRITE)) {
            ch.force(true);
        }
    }

    /** 換名要等資料夾也寫進磁碟才算數。維護模式在 Linux 的容器裡跑，資料夾可以唯讀開啟再 fsync。 */
    static void fsyncDirectory(Path dir) throws IOException {
        try (FileChannel ch = FileChannel.open(dir, StandardOpenOption.READ)) {
            ch.force(true);
        }
    }

    private static String reason(Exception e) {
        if (e instanceof Failure) return e.getMessage();
        if (e instanceof SQLException s) return "資料庫回應 " + s.getSQLState() + "：" + oneLine(s.getMessage());
        return oneLine(e.toString());
    }

    /** 資料庫的錯誤訊息可能有好幾行（Where: …），日誌一件事一行。 */
    private static String oneLine(String s) {
        return s == null ? "" : s.strip().replaceAll("\\s*\\R\\s*", " ");
    }

    private void log(String message) {
        log(out, message);
    }

    /** 格式同原本的腳本：date -u +%FT%TZ 的時間，再接 hsm-call-log。 */
    private static void log(PrintStream out, String message) {
        out.println(Instant.now().truncatedTo(ChronoUnit.SECONDS) + " hsm-call-log " + message);
    }
}
