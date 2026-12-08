package tw.bsos.hsmsigning.maintenance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

import tw.bsos.hsmsigning.support.PostgresDb;
import tw.bsos.hsmsigning.support.TestDb;

/**
 * 維護模式的每一輪，對真的 PostgreSQL 跑（不起 Spring，跟容器裡一樣）。到期的月份用 2020 年的月份：保存 60 個月時一定到期。
 * 每個測試用自己的月份，跑完都會卸下，不留給下一個測試。
 */
class PostgresqlCallLogMaintenanceTest {
    static final TestDb DB = new PostgresDb();
    static final int RETENTION = 60;
    /** 等鎖的測試不必每次等 5 秒。 */
    static final Duration LOCK_TIMEOUT = Duration.ofSeconds(1);

    @TempDir Path archive;
    final ByteArrayOutputStream out = new ByteArrayOutputStream();
    final RecordingSleeper sleeper = new RecordingSleeper();

    @BeforeAll
    static void migrate() {
        Flyway.configure().dataSource(DB.url(TestDb.OWNER), TestDb.OWNER, DB.password(TestDb.OWNER)).defaultSchema("custody")
            .locations("classpath:db/migration/common", "classpath:db/migration/postgresql").failOnMissingLocations(false)
            .load().migrate();
    }

    /** 前一個測試沒跑完時，把預建的分割補回來。 */
    @BeforeEach
    void precreatePartitions() {
        owner().queryForObject("select custody.call_log_ensure_partitions(4)", Integer.class);
    }

    static MaintenanceSettings settings() {
        return new MaintenanceSettings(DB.url(TestDb.OWNER), TestDb.OWNER, DB.password(TestDb.OWNER), RETENTION);
    }

    CallLogMaintenance maintenance(CallLogMaintenance.Connector connector, Path archive) {
        return new CallLogMaintenance(connector, RETENTION, archive, LOCK_TIMEOUT, sleeper, new PrintStream(out, true, StandardCharsets.UTF_8));
    }

    CallLogMaintenance maintenance(CallLogMaintenance.Connector connector) {
        return maintenance(connector, archive);
    }

    CallLogMaintenance maintenance() {
        return maintenance(settings()::connect);
    }

    /** 這次輸出的日誌，去掉時間與 hsm-call-log。 */
    List<String> logged() {
        return out.toString(StandardCharsets.UTF_8).lines()
            .peek(l -> assertThat(l).matches(CallLogMaintenanceTest.LINE))
            .map(l -> l.substring(l.indexOf(" hsm-call-log ") + " hsm-call-log ".length())).toList();
    }

    static JdbcTemplate owner() {
        return new JdbcTemplate(DB.dataSource(TestDb.OWNER));
    }

    /** 建一個月份的分割，以擁有者帳號繞過「時間由資料庫決定」的觸發器寫幾筆那個月的呼叫紀錄（本文是 SQL 的字串常值）。 */
    static void createMonth(LocalDate month, String... requestBodies) {
        owner().queryForObject("select custody.call_log_create_partition('" + month + "')", Boolean.class);
        StringBuilder sql = new StringBuilder("begin; alter table custody.call_log disable trigger trg_call_log_force;");
        for (int i = 0; i < requestBodies.length; i++) {
            sql.append("insert into custody.call_log (request_id, logged_at, method, path, endpoint, http_status, latency_ms, ip, summary, request_body) values ('req_")
                .append(month).append('_').append(i).append("', '").append(month.withDayOfMonth(15)).append(" 12:00:00+08', 'POST', '/v1/sign', 'sign', 200, 3, '127.0.0.1', '簽名', ")
                .append(requestBodies[i]).append(");");
        }
        sql.append("alter table custody.call_log enable always trigger trg_call_log_force; commit;");
        owner().execute(sql.toString());
    }

    static String name(LocalDate month) {
        return "call_log_" + month.toString().substring(0, 7).replace('-', '_');
    }

    static String gunzip(Path file) throws IOException {
        try (InputStream in = new GZIPInputStream(Files.newInputStream(file))) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** 跟 sha256sum -c 一樣：照 .sha256 裡寫的檔名找檔案、算雜湊比對。格式也要跟 sha256sum 的輸出一模一樣。 */
    static void assertChecksumVerifies(Path file) throws Exception {
        String line = Files.readString(file.resolveSibling(file.getFileName() + ".sha256"), StandardCharsets.US_ASCII);
        assertThat(line).matches("[0-9a-f]{64}  call_log_\\d{4}_\\d{2}\\.csv\\.gz\n");
        Path named = file.resolveSibling(line.substring(66, line.length() - 1));
        String actual = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(named)));
        assertThat(line.substring(0, 64)).isEqualTo(actual);
    }

    static String perms(Path p) throws IOException {
        return PosixFilePermissions.toString(Files.getPosixFilePermissions(p));
    }

    @Test
    void anExpiredMonthIsArchivedCheckedAndDroppedAndFourMonthsAheadArePrecreated() throws Exception {
        LocalDate month = LocalDate.of(2020, 1, 1);
        createMonth(month, "null", "'第一行' || chr(10) || '他說 \"好\"，然後, 結束'", "''");
        DB.dropFuturePartitionsFrom(3);

        maintenance().runRound();

        Path file = archive.resolve("call_log_2020_01.csv.gz");
        assertThat(logged()).containsExactly("預建 2 個月份的分割", "卸下 call_log_2020_01：3 筆，備份在 " + file, "完成");
        try (Stream<Path> files = Files.list(archive)) {
            assertThat(files.map(p -> p.getFileName().toString())).containsExactlyInAnyOrder("call_log_2020_01.csv.gz", "call_log_2020_01.csv.gz.sha256");
        }
        assertThat(perms(file)).isEqualTo("rw-------");
        assertThat(perms(file.resolveSibling("call_log_2020_01.csv.gz.sha256"))).isEqualTo("rw-------");
        assertChecksumVerifies(file);

        String csv = gunzip(file);
        assertThat(csv).startsWith("seq,request_id,logged_at,institution_id,");
        assertThat(csv).contains(",\"第一行\n他說 \"\"好\"\"，然後, 結束\",\n").contains("req_2020-01-01_2,");
        assertThat(csv.lines()).as("本文有換行：5 行是標題加 3 筆").hasSize(5);

        LocalDate thisMonth = LocalDate.now(TestDb.TAIPEI).withDayOfMonth(1);
        assertThat(DB.callLogPartitionMonths()).doesNotContain(month)
            .containsAll(IntStream.rangeClosed(0, 4).mapToObj(thisMonth::plusMonths).toList());
    }

    @Test
    void aRoundStartsByRemovingTempFilesLeftByAnInterruptedOneAndThenFinishesThatMonth() throws Exception {
        LocalDate month = LocalDate.of(2020, 3, 1);
        createMonth(month, "'{}'");
        // 上一輪匯出到一半被停掉：暫存檔留著，月份還在資料庫
        Files.writeString(archive.resolve(".call_log_2020_03.1234567890"), "匯出到一半");
        Files.writeString(archive.resolve(".call_log_2020_03.csv.gz.sha256.987654321"), "");
        Files.writeString(archive.resolve("call_log_2019_12.csv.gz"), "更早以前的備份不動");

        maintenance().runRound();

        List<String> lines = logged();
        assertThat(lines.subList(0, 2)).as("清的順序看資料夾怎麼列").containsExactlyInAnyOrder(
            "清掉上次中斷留下的暫存檔 .call_log_2020_03.1234567890", "清掉上次中斷留下的暫存檔 .call_log_2020_03.csv.gz.sha256.987654321");
        assertThat(lines.subList(2, lines.size())).containsExactly(
            "卸下 call_log_2020_03：1 筆，備份在 " + archive.resolve("call_log_2020_03.csv.gz"), "完成");
        try (Stream<Path> files = Files.list(archive)) {
            assertThat(files.map(p -> p.getFileName().toString()))
                .containsExactlyInAnyOrder("call_log_2019_12.csv.gz", "call_log_2020_03.csv.gz", "call_log_2020_03.csv.gz.sha256");
        }
        assertChecksumVerifies(archive.resolve("call_log_2020_03.csv.gz"));
        assertThat(DB.callLogPartitionMonths()).doesNotContain(month);
    }

    /** 維護正在等鎖（同一個擁有者帳號，pg_stat_activity 看得到它在等什麼）。 */
    static boolean maintenanceIsWaitingForALock() {
        return owner().queryForObject("select count(*) from pg_stat_activity where application_name = 'call-log-maintenance' and wait_event_type = 'Lock'",
            Integer.class) > 0;
    }

    /** 另一條連線（應用程式帳號）開著交易、拿著 call_log 母表的鎖，像還沒結束的查詢；close 時放開。預建與卸下都要母表最強的鎖。 */
    static Connection holdCallLog() throws SQLException {
        Connection holder = DriverManager.getConnection(DB.url(TestDb.APP), TestDb.APP, DB.password(TestDb.APP));
        holder.setAutoCommit(false);
        try (Statement st = holder.createStatement()) {
            st.execute("lock table only custody.call_log in access share mode");
        }
        return holder;
    }

    static List<String> lockRetries(String what) {
        return IntStream.rangeClosed(1, 3)
            .mapToObj(i -> what + "：等不到鎖（其他連線佔著 call_log，等了 1 秒），10 秒後重試（第 " + i + " 次，最多 3 次）").toList();
    }

    @Test
    void whileAnotherConnectionHoldsCallLogEachDropGivesUpAtTheLockTimeoutAndAfterThreeRetriesTheRoundFails() throws Exception {
        LocalDate month = LocalDate.of(2020, 2, 1);
        createMonth(month, "'{}'", "'{}'");
        Path file = archive.resolve("call_log_2020_02.csv.gz");
        CallLogMaintenance m = maintenance();

        long started, finished, insertWaited;
        Throwable failure;
        try (Connection holder = holdCallLog();
             Connection api = DriverManager.getConnection(DB.url(TestDb.APP), TestDb.APP, DB.password(TestDb.APP))) {
            started = System.nanoTime();
            CompletableFuture<Void> round = CompletableFuture.runAsync(() -> {
                try {
                    m.runRound();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!maintenanceIsWaitingForALock()) {
                assertThat(System.nanoTime()).as("維護沒有在等鎖").isLessThan(deadline);
                Thread.sleep(20);
            }
            // 客戶 API 的寫入排在卸下後面，最多等到卸下放棄（lock_timeout）
            long t = System.nanoTime();
            try (Statement st = api.createStatement()) {
                st.execute("insert into custody.call_log (request_id, method, path, endpoint, http_status, latency_ms, ip, summary) "
                    + "values ('req_during_maintenance', 'GET', '/v1/ping', 'ping', 200, 1, '127.0.0.1', 'ping')");
            }
            insertWaited = System.nanoTime() - t;
            failure = catchCause(round);
            finished = System.nanoTime();
        }

        assertThat(Duration.ofNanos(insertWaited)).as("客戶 API 的寫入").isLessThan(LOCK_TIMEOUT.plusSeconds(1));
        assertThat(failure).isInstanceOf(CallLogMaintenance.Failure.class).hasMessage("卸下 call_log_2020_02：等不到鎖，重試 3 次都沒有成功");
        // 卸下試了 4 次（第一次加重試 3 次），每次等滿 lock_timeout 才放棄；測試的重試間隔不真的等
        assertThat(Duration.ofNanos(finished - started)).isGreaterThanOrEqualTo(LOCK_TIMEOUT.multipliedBy(4).minusMillis(100));
        assertThat(sleeper.sleeps).containsExactly(Duration.ofSeconds(10), Duration.ofSeconds(10), Duration.ofSeconds(10));
        assertThat(logged()).isEqualTo(lockRetries("卸下 call_log_2020_02"));
        assertThat(DB.callLogPartitionMonths()).as("沒卸下").contains(month);
        assertChecksumVerifies(file);
        String backup = gunzip(file);

        // 鎖放開之後的下一輪：重新匯出（內容相同，換掉同名的備份）再卸下
        out.reset();
        maintenance().runRound();
        assertThat(logged()).containsExactly("卸下 call_log_2020_02：2 筆，備份在 " + file, "完成");
        assertThat(gunzip(file)).isEqualTo(backup);
        assertChecksumVerifies(file);
        assertThat(DB.callLogPartitionMonths()).doesNotContain(month);
    }

    @Test
    void precreatingPartitionsRetriesTheSameWayWhenAnotherConnectionHoldsCallLog() throws Exception {
        LocalDate fourAhead = LocalDate.now(TestDb.TAIPEI).withDayOfMonth(1).plusMonths(4);
        DB.dropFuturePartitionsFrom(4);

        Throwable failure;
        try (Connection holder = holdCallLog()) {
            failure = catchThrowable(() -> maintenance().runRound());
        }

        assertThat(failure).isInstanceOf(CallLogMaintenance.Failure.class).hasMessage("預建分割：等不到鎖，重試 3 次都沒有成功");
        assertThat(sleeper.sleeps).containsExactly(Duration.ofSeconds(10), Duration.ofSeconds(10), Duration.ofSeconds(10));
        assertThat(logged()).isEqualTo(lockRetries("預建分割"));
        assertThat(DB.callLogPartitionMonths()).doesNotContain(fourAhead);

        out.reset();
        maintenance().runRound();
        assertThat(logged()).containsExactly("預建 1 個月份的分割", "完成");
        assertThat(DB.callLogPartitionMonths()).contains(fourAhead);
    }

    @Test
    void aMissingArchiveFolderDoesNotStopPrecreatingPartitionsTheRoundFailsAfterThat() throws Exception {
        DB.dropFuturePartitionsFrom(3);
        Path missing = archive.resolve("not-mounted");

        assertThat(maintenance(settings()::connect, missing).runRoundAndLog()).isFalse();

        assertThat(logged()).containsExactly("預建 2 個月份的分割",
            "CRIT 分割維護沒有完成：java.nio.file.NoSuchFileException: " + missing + "；還沒卸下的月份留在資料庫，5 分鐘後再試");
        LocalDate thisMonth = LocalDate.now(TestDb.TAIPEI).withDayOfMonth(1);
        assertThat(DB.callLogPartitionMonths()).containsAll(IntStream.rangeClosed(0, 4).mapToObj(thisMonth::plusMonths).toList());
    }

    static Throwable catchCause(CompletableFuture<?> f) throws Exception {
        try {
            f.get(60, TimeUnit.SECONDS);
            return null;
        } catch (ExecutionException e) {
            Throwable c = e.getCause();
            return c instanceof RuntimeException && c.getCause() != null ? c.getCause() : c;
        }
    }

    @Test
    void afterTheDatabaseComesBackTheRoundCompletesAndTheNextOneIsInTwentyFourHours() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        CallLogMaintenance m = maintenance(() -> {
            if (attempts.incrementAndGet() <= 3) throw new SQLException("Connection refused", "08001");
            return settings().connect();
        });

        assertThatThrownBy(m::runForever).isInstanceOf(InterruptedException.class);

        assertThat(sleeper.sleeps).containsExactly(Duration.ofSeconds(5), Duration.ofSeconds(5), Duration.ofSeconds(5), Duration.ofHours(24));
        assertThat(logged()).containsExactly("連不上資料庫，每 5 秒再試，最多等 5 分鐘：Connection refused", "完成");
    }

    @Test
    void aWrongPasswordIsNotWaitedOnTheRoundFailsAtOnce() throws Exception {
        MaintenanceSettings wrong = new MaintenanceSettings(DB.url(TestDb.OWNER), TestDb.OWNER, "wrong", RETENTION);
        assertThatThrownBy(maintenance(wrong::connect)::runForever).isInstanceOf(InterruptedException.class);

        assertThat(sleeper.sleeps).containsExactly(Duration.ofMinutes(5));
        assertThat(logged()).singleElement().asString()
            .startsWith("CRIT 分割維護沒有完成：資料庫回應 28P01：").contains("password authentication failed")
            .endsWith("；還沒卸下的月份留在資料庫，5 分鐘後再試");
    }
}
