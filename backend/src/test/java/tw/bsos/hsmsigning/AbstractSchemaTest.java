package tw.bsos.hsmsigning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import tw.bsos.hsmsigning.support.TestDb;

abstract class AbstractSchemaTest {
    /** 應用程式試著指定的紀錄時間：明顯不是現在，存進去的如果是它就看得出來 */
    static final OffsetDateTime FORGED_TIME = OffsetDateTime.of(2001, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC);

    abstract TestDb db();

    JdbcTemplate as(String user) {
        return new JdbcTemplate(db().dataSource(user));
    }

    JdbcTemplate app() {
        return as(TestDb.APP);
    }

    @Test
    void migrationsCreateEveryTable() {
        List<String> tables = as(TestDb.OWNER).queryForList(
            "select lower(TABLE_NAME) from INFORMATION_SCHEMA.TABLES where lower(TABLE_SCHEMA) = 'custody' and TABLE_TYPE = 'BASE TABLE'",
            String.class);
        assertThat(tables).contains(
            "institution", "institution_ip_allowlist", "institution_previous_contact", "signing_address", "activation_code", "api_key",
            "sign_request", "call_log", "admin_log", "mail_notification", "mail_notification_recipient", "mail_message", "mail_message_recipient", "mail_delivery", "system_health_level",
            "address_sign_lock", "sign_lock_key", "sign_request_approval", "pending_change", "call_log_retention", "call_log_purge_log");
    }

    @Test
    void timestampsRoundTripAsUtcInstants() {
        Instant expires = Instant.parse("2027-03-04T05:06:07.123456Z");
        String id = newInstitution(expires);
        OffsetDateTime stored = app().queryForObject(
            "select cert_expires_at from custody.institution where id = ?", OffsetDateTime.class, id);
        assertThat(stored.toInstant()).isEqualTo(expires);

        OffsetDateTime created = app().queryForObject(
            "select created_at from custody.institution where id = ?", OffsetDateTime.class, id);
        assertThat(Duration.between(created.toInstant(), Instant.now()).abs()).isLessThan(Duration.ofSeconds(5));
    }

    @Test
    void logRowsGetSequenceNumberAndTimestampFromTheDatabase() {
        insertAdminLog("first");
        insertAdminLog("second");
        List<Long> seqs = app().queryForList(
            "select seq from custody.admin_log where detail in ('first', 'second') order by seq", Long.class);
        assertThat(seqs).hasSizeGreaterThanOrEqualTo(2);
        assertThat(seqs.get(1)).isGreaterThan(seqs.get(0));

        OffsetDateTime at = app().queryForObject(
            "select logged_at from custody.admin_log where seq = ?", OffsetDateTime.class, seqs.get(0));
        assertThat(Duration.between(at.toInstant(), Instant.now()).abs()).isLessThan(Duration.ofSeconds(5));
    }

    @Test
    void logTablesRejectUpdateAndDeleteForEveryAccount() {
        insertAdminLog("append-only");
        insertCallLog();
        String signRequestId = newSignRequest();
        app().update("insert into custody.sign_request_approval (sign_request_id, lock_address) values (?, ?)", signRequestId, "0x" + "ab".repeat(20));

        for (String user : List.of(TestDb.APP, TestDb.OWNER)) {
            JdbcTemplate jdbc = as(user);
            assertThatThrownBy(() -> jdbc.update("update custody.admin_log set detail = 'x' where detail = 'append-only'"))
                .as(user + " update admin_log").isInstanceOf(DataAccessException.class);
            assertThatThrownBy(() -> jdbc.update("delete from custody.admin_log where detail = 'append-only'"))
                .as(user + " delete admin_log").isInstanceOf(DataAccessException.class);
            assertThatThrownBy(() -> jdbc.update("update custody.call_log set summary = 'x'"))
                .as(user + " update call_log").isInstanceOf(DataAccessException.class);
            assertThatThrownBy(() -> jdbc.update("delete from custody.call_log"))
                .as(user + " delete call_log").isInstanceOf(DataAccessException.class);
            assertThatThrownBy(() -> jdbc.update("update custody.sign_request set status = 'rejected' where id = ?", signRequestId))
                .as(user + " update sign_request").isInstanceOf(DataAccessException.class);
            assertThatThrownBy(() -> jdbc.update("delete from custody.sign_request where id = ?", signRequestId))
                .as(user + " delete sign_request").isInstanceOf(DataAccessException.class);
            assertThatThrownBy(() -> jdbc.update("update custody.sign_request_approval set lock_address = ? where sign_request_id = ?", "0x" + "cd".repeat(20), signRequestId))
                .as(user + " update sign_request_approval").isInstanceOf(DataAccessException.class);
            assertThatThrownBy(() -> jdbc.update("delete from custody.sign_request_approval where sign_request_id = ?", signRequestId))
                .as(user + " delete sign_request_approval").isInstanceOf(DataAccessException.class);
        }
        assertThat(app().queryForObject("select count(*) from custody.sign_request_approval where sign_request_id = ?", Integer.class, signRequestId)).isEqualTo(1);
        assertThat(app().queryForObject(
            "select count(*) from custody.admin_log where detail = 'append-only'", Integer.class)).isEqualTo(1);
    }

    @Test
    void applicationCannotTruncateLogTables() {
        for (String table : List.of("admin_log", "call_log", "sign_request", "sign_request_approval")) {
            assertThatThrownBy(() -> app().execute("truncate table custody." + table))
                .as("truncate " + table).isInstanceOf(DataAccessException.class);
        }
    }

    @Test
    void applicationCannotChooseSequenceNumberOrTimestamp() {
        assertThatThrownBy(() -> app().update(
            "insert into custody.admin_log (seq, admin, admin_name, action, detail, ip, result) values (999999, 'admin', 'n', 'T', 'd', '127.0.0.1', 'ok')"))
            .isInstanceOf(DataAccessException.class);
        String detail = "forged-" + shortId();
        assertSuppliedLogTimestampIsNotKept("insert into custody.admin_log (logged_at, admin, admin_name, action, detail, ip, result) values (?, 'admin', 'n', 'T', '" + detail + "', '127.0.0.1', 'ok')",
            "select logged_at from custody.admin_log where detail = '" + detail + "'");
    }

    /** 應用程式送了紀錄表的時間戳：PostgreSQL 沒有那個欄位的 INSERT 權限，直接拒絕；SQL Server 沒有欄位層權限，寫得進去但換成資料庫的時間。 */
    abstract void assertSuppliedLogTimestampIsNotKept(String insertWithTimestamp, String selectStoredTimestamp);

    @Test
    void readonlyAccountSeesNoHashes() {
        newInstitution(Instant.now().plusSeconds(86_400));
        JdbcTemplate ro = as(TestDb.READONLY);
        assertThat(ro.queryForObject("select count(*) from custody.admin_log", Integer.class)).isNotNull();
        assertThat(ro.queryForList("select hint from custody.v_api_key")).isNotNull();
        assertThat(ro.queryForList("select hint from custody.v_activation_code")).isNotNull();
        assertThatThrownBy(() -> ro.queryForList("select key_hash from custody.api_key")).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> ro.queryForList("select code_hash from custody.activation_code")).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> ro.update(
            "insert into custody.admin_log (admin, admin_name, action, detail, ip, result) values ('a', 'n', 'T', 'd', '127.0.0.1', 'ok')"))
            .isInstanceOf(DataAccessException.class);
    }

    /** 寄送紀錄：只能改寄送狀態的欄位，不能改是哪封信、寄給誰，也不能刪；唯讀帳號看得到。通知信本身仍然只能新增。 */
    @Test
    void mailDeliveryOnlyLetsTheApplicationUpdateDeliveryState() {
        String notification = "mail-" + shortId(), message = "msg-" + shortId();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        app().update("insert into custody.mail_notification (id, subject, body, enabled, to_institution_contact) values (?, 's', 'b', ?, ?)", notification, true, false);
        app().update("insert into custody.mail_message (id, notification_id, dedupe_key, subject, body, created_at) values (?, ?, ?, 's', 'b', ?)", message, notification, message, now);
        app().update("insert into custody.mail_message_recipient (message_id, email) values (?, 'a@bank.example')", message);
        app().update("insert into custody.mail_delivery (message_id, email, status, attempts, next_attempt_at, created_at) values (?, 'a@bank.example', 'pending', 0, ?, ?)",
            message, now, now);

        assertThatThrownBy(() -> app().update("insert into custody.mail_delivery (message_id, email, status, attempts, next_attempt_at, created_at) values (?, 'other@bank.example', 'pending', 0, ?, ?)",
            message, now, now)).as("收件人要是這封信的收件人").isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> app().update("update custody.mail_delivery set status = 'lost' where message_id = ?", message)).isInstanceOf(DataAccessException.class);

        assertThatCode(() -> app().update("""
            update custody.mail_delivery set status = 'failed', attempts = 3, next_attempt_at = ?, lease_until = ?, last_error = 'x', sent_at = ?, failed_at = ?
            where message_id = ?""", now, now, now, now, message)).doesNotThrowAnyException();
        assertThatThrownBy(() -> app().update("update custody.mail_delivery set email = 'b@bank.example' where message_id = ?", message))
            .as("不能改收件人").isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> app().update("update custody.mail_delivery set created_at = ? where message_id = ?", now, message))
            .as("不能改產生時間").isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> app().update("delete from custody.mail_delivery where message_id = ?", message)).as("不能刪").isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> app().execute("truncate table custody.mail_delivery")).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> app().update("update custody.mail_message set subject = 'x' where id = ?", message)).as("信本身仍然只能新增").isInstanceOf(DataAccessException.class);

        JdbcTemplate ro = as(TestDb.READONLY);
        assertThat(ro.queryForObject("select count(*) from custody.mail_delivery where message_id = ?", Integer.class, message)).isEqualTo(1);
        assertThatThrownBy(() -> ro.update("update custody.mail_delivery set status = 'sent' where message_id = ?", message)).isInstanceOf(DataAccessException.class);
    }

    /** 部署每次啟動都先跑 migrate：已經是最新版時什麼都不做。 */
    @Test
    void migratingAnUpToDateDatabaseDoesNothing() {
        assertThat(Migrate.run(db().url(TestDb.OWNER), TestDb.OWNER, db().password(TestDb.OWNER)).migrationsExecuted).isZero();
    }

    /** migrate 指令從祕密檔讀設定（跟 compose 掛進來的一樣）：成功回 0，擁有者密碼錯回 1，部署就不會接著啟動服務。 */
    @Test
    void theMigrateCommandReadsSecretFilesAndReturnsOneOnFailure(@TempDir Path secrets) throws Exception {
        Files.writeString(secrets.resolve(Migrate.DB_URL), db().url(TestDb.OWNER));
        Files.writeString(secrets.resolve(Migrate.OWNER_USER), TestDb.OWNER + "\n");
        Files.writeString(secrets.resolve(Migrate.OWNER_PASSWORD), db().password(TestDb.OWNER) + "\n");
        assertThat(Migrate.command(secrets)).isZero();
        Files.writeString(secrets.resolve(Migrate.OWNER_PASSWORD), "wrong-password");
        assertThat(Migrate.command(secrets)).isEqualTo(1);
    }

    @Test
    void applicationCannotTouchMigrationHistory() {
        assertThatThrownBy(() -> app().queryForList("select * from custody.flyway_schema_history"))
            .isInstanceOf(DataAccessException.class);
    }

    @Test
    void longChineseTextRoundTrips() {
        String text = "測試".repeat(2500);
        insertAdminLog(text);
        assertThat(app().queryForObject("select count(*) from custody.admin_log where detail = ?", Integer.class, text)).isEqualTo(1);

        String id = "mail-" + shortId();
        app().update("insert into custody.mail_notification (id, subject, body, enabled, to_institution_contact) values (?, ?, ?, ?, ?)",
            id, "主旨", text, true, false);
        assertThat(app().queryForObject("select body from custody.mail_notification where id = ?", String.class, id)).isEqualTo(text);
    }

    @Test
    void constraintsRejectBadRows() {
        String id = newInstitution(Instant.now().plusSeconds(86_400));
        assertThatThrownBy(() -> app().update("update custody.institution set status = 'bogus' where id = ?", id))
            .isInstanceOf(DataAccessException.class);
        String address = newAddress(id, 1);
        app().update("update custody.signing_address set retired_at = ? where address = ?", OffsetDateTime.now(ZoneOffset.UTC), address);
        assertThatThrownBy(() -> insertAddress(id, 2, address)).as("同一個地址不能出現在兩把金鑰上").isInstanceOf(DataAccessException.class);
    }

    @Test
    void signLockKeysAreOnlyAddedOrMarkedRemovedAndActiveOnesAreUnique() {
        String address = newAddress(newInstitution(Instant.now().plusSeconds(86_400)), 1);
        String lock = "0x" + "ab".repeat(20);
        insertLockKey("slk_" + shortId(), address, lock, "m1");
        assertThatThrownBy(() -> insertLockKey("slk_" + shortId(), address, lock, "m2")).as("未移除的位址不重複").isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> insertLockKey("slk_" + shortId(), address, "0x" + "AB".repeat(20), "m3")).as("一律小寫").isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> app().update("update custody.sign_lock_key set lock_address = ? where address = ?", "0x" + "cd".repeat(20), address))
            .as("只能標記移除").isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> app().update("delete from custody.sign_lock_key where address = ?", address)).isInstanceOf(DataAccessException.class);
        app().update("update custody.sign_lock_key set removed_at = ? where address = ?", OffsetDateTime.now(ZoneOffset.UTC), address);
        assertThatCode(() -> insertLockKey("slk_" + shortId(), address, lock, "m4")).as("移除後可以再登記").doesNotThrowAnyException();
        assertThatThrownBy(() -> insertLockKey("slk_" + shortId(), address, "0x" + "ef".repeat(20), "m4")).as("同一段綁定文字只能用一次").isInstanceOf(DataAccessException.class);
    }

    @Test
    void theSignLockSettingIsOnlyWhetherItIsRequired() {
        // 登記的簽核鎖每一個都要簽，設定只有要求與否（沒有門檻欄位）
        List<String> columns = as(TestDb.OWNER).queryForList(
            "select lower(COLUMN_NAME) from INFORMATION_SCHEMA.COLUMNS where lower(TABLE_SCHEMA) = 'custody' and lower(TABLE_NAME) = 'address_sign_lock'", String.class);
        assertThat(columns).containsExactlyInAnyOrder("address", "required", "updated_at", "updated_by");
        String address = newAddress(newInstitution(Instant.now().plusSeconds(86_400)), 1);
        app().update("insert into custody.address_sign_lock (address, required, updated_at, updated_by) values (?, ?, ?, 'admin')",
            address, true, OffsetDateTime.now(ZoneOffset.UTC));
        assertThat(app().queryForObject("select required from custody.address_sign_lock where address = ?", Boolean.class, address)).isTrue();
    }

    void insertLockKey(String id, String address, String lock, String proof) {
        app().update("insert into custody.sign_lock_key (id, address, lock_address, note, proof_message, proof_signature, bound_at) values (?, ?, ?, '經辦', ?, ?, ?)",
            id, address, lock, proof, "0x" + "11".repeat(65), OffsetDateTime.now(ZoneOffset.UTC));
    }

    @Test
    void oneActiveAddressPerInstitutionUntilTheOldOneRetires() {
        String id = newInstitution(Instant.now().plusSeconds(86_400));
        String first = newAddress(id, 1);
        assertThatThrownBy(() -> newAddress(id, 2)).isInstanceOf(DataAccessException.class);

        app().update("update custody.signing_address set retired_at = ? where address = ?",
            OffsetDateTime.now(ZoneOffset.UTC), first);
        newAddress(id, 2);
        assertThat(app().queryForObject(
            "select count(*) from custody.signing_address where institution_id = ? and retired_at is null", Integer.class, id)).isEqualTo(1);
    }

    // ---- 呼叫紀錄：一般的資料表；過期的列只能經由擁有者的 call_log_purge 刪 ----
    // 保存期限只能延長，同一個類別的測試共用一個資料庫：期限一律讀目前生效的（延長的那個測試跑過之後是 80）。

    /** call_log 是一般的資料表，分割用的物件都不在了。 */
    abstract void assertCallLogIsAPlainTableWithoutPartitionObjects();

    @Test
    void callLogIsAPlainTableAndTheRequestIdIsUniqueAcrossTheWholeTable() {
        assertCallLogIsAPlainTableWithoutPartitionObjects();
        String requestId = "req_" + hex(14);
        insertCallLog(requestId);
        assertThatThrownBy(() -> insertCallLog(requestId)).isInstanceOf(DataAccessException.class);
        String old = "req_" + hex(14);
        db().insertCallLogAt(old, OffsetDateTime.now().minusMonths(7));
        assertThatThrownBy(() -> insertCallLog(old)).as("不同月份也不能重複").isInstanceOf(DataAccessException.class);
    }

    /** 生效的保存月數：所有列裡最長的。 */
    int retentionMonths() {
        return app().queryForObject("select max(months) from custody.call_log_retention", Integer.class);
    }

    OffsetDateTime cutoff() {
        return db().callLogCutoff();
    }

    /** 期限以天為單位：UTC 今天減掉保存月數的那一天 00:00，同一天裡不會動，也不會在月底跨過午夜時倒退。 */
    @Test
    void theCutoffIsMidnightUtcOfTodayMinusTheRetentionMonths() {
        OffsetDateTime cutoff = cutoff();
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        assertThat(cutoff.toInstant()).isIn(
            today.minusMonths(retentionMonths()).atStartOfDay(ZoneOffset.UTC).toInstant(),
            LocalDate.now(ZoneOffset.UTC).minusMonths(retentionMonths()).atStartOfDay(ZoneOffset.UTC).toInstant());
        // 月底：3/29、3/30、3/31 減 1 個月都是 2/28（夾到較短月份的最後一天），先取日期再減，期限只會往後走
        String sql = db().isSqlServer()
            ? "select cast(dateadd(month, -1, cast(cast(? as date) as datetime2(6))) as date)"
            : "select (date_trunc('day', cast(? as timestamp)) - interval '1 month')::date";
        JdbcTemplate owner = as(TestDb.OWNER);
        LocalDate prev = null;
        for (String day : List.of("2027-03-28", "2027-03-29", "2027-03-30", "2027-03-31", "2027-04-01")) {
            LocalDate c = owner.queryForObject(sql, LocalDate.class, day + (db().isSqlServer() ? "" : " 23:59:59"));
            if (prev != null) assertThat(c).as(day).isAfterOrEqualTo(prev);
            prev = c;
        }
    }

    boolean callLogExists(String requestId) {
        return app().queryForObject("select count(*) from custody.call_log where request_id = ?", Integer.class, requestId) == 1;
    }

    @Test
    void thePurgeDeletesExpiredRowsAndKeepsTheRest() {
        db().purgeAllExpiredCallLogs();
        String expired = "req_" + hex(14), kept = "req_" + hex(14), recent = "req_" + hex(14);
        db().insertCallLogAt(expired, cutoff().minusDays(2));
        db().insertCallLogAt(kept, cutoff().plusDays(2));
        insertCallLog(recent);
        assertThat(db().purgeCallLog(TestDb.APP)).isEqualTo(new TestDb.Purged(1, false));
        assertThat(callLogExists(expired)).isFalse();
        assertThat(callLogExists(kept)).as("還在保存期限內").isTrue();
        assertThat(callLogExists(recent)).isTrue();
        assertThat(db().purgeCallLog(TestDb.APP)).as("沒有過期的就什麼都不刪").isEqualTo(new TestDb.Purged(0, false));
    }

    /** 一次最多 2,000 筆、最舊的先刪；清理紀錄的筆數、流水號與時間範圍、期限、保存月數與呼叫的帳號都跟實際相符。 */
    @Test
    void oneCallDeletesAtMost2000OldestFirstAndThePurgeLogMatches() {
        db().purgeAllExpiredCallLogs();
        String prefix = "req_b" + hex(8) + "_";
        OffsetDateTime first = cutoff().minusDays(10).withOffsetSameInstant(ZoneOffset.UTC);
        db().insertCallLogsAt(prefix, 2001, first);
        List<Long> seqs = app().queryForList("select seq from custody.call_log where request_id like ? order by seq", Long.class, prefix + "%");
        assertThat(seqs).hasSize(2001);
        int months = retentionMonths();

        OffsetDateTime before = OffsetDateTime.now(ZoneOffset.UTC);
        assertThat(db().purgeCallLog(TestDb.APP)).isEqualTo(new TestDb.Purged(2000, true));
        OffsetDateTime after = OffsetDateTime.now(ZoneOffset.UTC);
        assertThat(app().queryForList("select request_id from custody.call_log where request_id like ?", String.class, prefix + "%"))
            .as("最新的那一筆留到下一次").containsExactly(prefix + 2000);

        Map<String, Object> log = app().queryForMap(db().isSqlServer()
            ? "select top (1) * from custody.call_log_purge_log order by seq desc"
            : "select * from custody.call_log_purge_log order by seq desc limit 1");
        assertThat(((Number) log.get("deleted")).intValue()).isEqualTo(2000);
        assertThat(((Number) log.get("min_seq")).longValue()).isEqualTo(seqs.get(0));
        assertThat(((Number) log.get("max_seq")).longValue()).isEqualTo(seqs.get(1999));
        assertThat(((Number) log.get("months")).intValue()).isEqualTo(months);
        assertThat(log.get("caller")).isEqualTo(TestDb.APP);
        assertThat(instant(log.get("min_logged_at"))).isEqualTo(first.toInstant());
        assertThat(instant(log.get("max_logged_at"))).isEqualTo(first.plusSeconds(1999).toInstant());
        // 期限跟紀錄的保存月數由同一個值算出來
        OffsetDateTime cutoffForMonths = as(TestDb.OWNER).queryForObject("select custody.call_log_cutoff_for(?)", OffsetDateTime.class, months);
        assertThat(instant(log.get("cutoff"))).isEqualTo(cutoffForMonths.toInstant());
        assertThat(instant(log.get("purged_at"))).isBetween(before.toInstant().minusSeconds(5), after.toInstant().plusSeconds(5));

        assertThat(db().purgeCallLog(TestDb.APP)).isEqualTo(new TestDb.Purged(1, false));
        assertThat(callLogExists(prefix + 2000)).isFalse();
    }

    /** queryForMap 拿到的時間：PostgreSQL 是 Timestamp，SQL Server 是驅動程式自己的 DateTimeOffset（不在編譯期的 classpath，用反射拿）。 */
    static Instant instant(Object value) {
        if (value instanceof java.sql.Timestamp t) return t.toInstant();
        if (value instanceof OffsetDateTime o) return o.toInstant();
        try {
            return ((OffsetDateTime) value.getClass().getMethod("getOffsetDateTime").invoke(value)).toInstant();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("認不得的時間型別：" + value.getClass(), e);
        }
    }

    @Test
    void theApplicationCannotDeleteUpdateOrTruncateCallLogDirectlyAndTheReadonlyAccountCannotPurge() {
        db().purgeAllExpiredCallLogs();
        String expired = "req_" + hex(14);
        db().insertCallLogAt(expired, cutoff().minusMonths(1));
        assertThatThrownBy(() -> app().update("delete from custody.call_log where request_id = ?", expired)).as("過期的也不行").isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> app().update("update custody.call_log set summary = 'x' where request_id = ?", expired)).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> app().execute("truncate table custody.call_log")).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> db().purgeCallLog(TestDb.READONLY)).isInstanceOf(DataAccessException.class);
        assertThat(callLogExists(expired)).isTrue();
        db().purgeAllExpiredCallLogs();
    }

    @Test
    void theOwnerCanDeleteOnlyExpiredRowsAndCannotUpdateAny() {
        db().purgeAllExpiredCallLogs();
        String expired = "req_" + hex(14), recent = "req_" + hex(14), withinRetention = "req_" + hex(14);
        db().insertCallLogAt(expired, cutoff().minusDays(1));
        db().insertCallLogAt(withinRetention, cutoff().plusDays(1));
        insertCallLog(recent);
        JdbcTemplate owner = as(TestDb.OWNER);
        for (String id : List.of(recent, withinRetention, expired)) {
            assertThatThrownBy(() -> owner.update("update custody.call_log set summary = 'x' where request_id = ?", id)).as("update " + id).isInstanceOf(DataAccessException.class);
        }
        assertThatThrownBy(() -> owner.update("delete from custody.call_log where request_id = ?", recent)).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> owner.update("delete from custody.call_log where request_id = ?", withinRetention)).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> owner.update("delete from custody.call_log where request_id in (?, ?)", expired, withinRetention))
            .as("有一列沒過期就整句不刪").isInstanceOf(DataAccessException.class);
        assertThat(callLogExists(expired)).isTrue();
        assertThat(owner.update("delete from custody.call_log where request_id = ?", expired)).as("過期的列擁有者可以直接刪").isEqualTo(1);
        assertThat(callLogExists(recent)).isTrue();
        assertThat(callLogExists(withinRetention)).isTrue();
    }

    @Test
    void retentionAndPurgeLogAreReadOnlyForTheApplicationAndAppendOnlyForTheOwner() {
        db().purgeCallLog(TestDb.APP);   // 清理紀錄至少有一列
        for (String user : List.of(TestDb.APP, TestDb.READONLY)) {
            JdbcTemplate jdbc = as(user);
            assertThat(jdbc.queryForObject("select count(*) from custody.call_log_retention", Integer.class)).as(user).isPositive();
            assertThat(jdbc.queryForObject("select count(*) from custody.call_log_purge_log", Integer.class)).as(user).isPositive();
            assertThatThrownBy(() -> jdbc.update("insert into custody.call_log_retention (months) values (1200)")).as(user).isInstanceOf(DataAccessException.class);
            assertThatThrownBy(() -> jdbc.update("update custody.call_log_retention set months = 1")).as(user).isInstanceOf(DataAccessException.class);
            assertThatThrownBy(() -> jdbc.update("delete from custody.call_log_retention")).as(user).isInstanceOf(DataAccessException.class);
            assertThatThrownBy(() -> jdbc.update("insert into custody.call_log_purge_log (cutoff, months, deleted, caller) values (?, 24, 0, 'x')", OffsetDateTime.now(ZoneOffset.UTC)))
                .as(user).isInstanceOf(DataAccessException.class);
            assertThatThrownBy(() -> jdbc.update("update custody.call_log_purge_log set deleted = 0")).as(user).isInstanceOf(DataAccessException.class);
            assertThatThrownBy(() -> jdbc.update("delete from custody.call_log_purge_log")).as(user).isInstanceOf(DataAccessException.class);
            assertThatThrownBy(() -> jdbc.execute("truncate table custody.call_log_retention")).as(user).isInstanceOf(DataAccessException.class);
            assertThatThrownBy(() -> jdbc.execute("truncate table custody.call_log_purge_log")).as(user).isInstanceOf(DataAccessException.class);
        }
        JdbcTemplate owner = as(TestDb.OWNER);
        assertThatThrownBy(() -> owner.update("update custody.call_log_retention set months = 1")).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> owner.update("update custody.call_log_retention set note = 'x'")).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> owner.update("delete from custody.call_log_retention")).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> owner.update("update custody.call_log_purge_log set deleted = 0")).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> owner.update("delete from custody.call_log_purge_log")).isInstanceOf(DataAccessException.class);
        assertThat(owner.queryForObject("select count(*) from custody.call_log_retention", Integer.class)).isPositive();
    }

    /**
     * 保存期限的一生：初始 24 個月；只能延長（24 → 12、80 → 60 被拒），上限 1200；延長後下一次清理就照新的期限。
     * 這是唯一會改期限的測試（改了就改不回來）。
     */
    @Test
    void retentionStartsAt24MonthsCanOnlyBeExtendedUpTo1200AndTheNextPurgeUsesIt() {
        JdbcTemplate owner = as(TestDb.OWNER);
        Map<String, Object> initial = owner.queryForMap(db().isSqlServer()
            ? "select top (1) months, set_by, note from custody.call_log_retention order by seq"
            : "select months, set_by, note from custody.call_log_retention order by seq limit 1");
        assertThat(initial).containsEntry("months", 24).containsEntry("set_by", TestDb.OWNER).containsEntry("note", "initial");
        assertThat(retentionMonths()).isEqualTo(24);
        String sql = "insert into custody.call_log_retention (months, note) values (?, ?)";
        assertThatThrownBy(() -> owner.update(sql, 12, "shorter")).as("24 → 12").isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> owner.update(sql, 23, "shorter")).as("24 → 23").isInstanceOf(DataAccessException.class);

        db().purgeAllExpiredCallLogs();
        String now30 = "req_" + hex(14), now81 = "req_" + hex(14);
        OffsetDateTime utcNow = OffsetDateTime.now(ZoneOffset.UTC);
        db().insertCallLogAt(now30, utcNow.minusMonths(30));
        db().insertCallLogAt(now81, utcNow.minusMonths(81));

        owner.update(sql, 80, "compliance asked for longer");
        assertThat(retentionMonths()).isEqualTo(80);
        Map<String, Object> latest = owner.queryForMap(db().isSqlServer()
            ? "select top (1) set_by, set_at from custody.call_log_retention order by seq desc"
            : "select set_by, set_at from custody.call_log_retention order by seq desc limit 1");
        assertThat(latest.get("set_by")).isEqualTo(TestDb.OWNER);
        assertThat(Duration.between(instant(latest.get("set_at")), Instant.now()).abs()).isLessThan(Duration.ofSeconds(5));
        assertThatThrownBy(() -> owner.update(sql, 60, "shorter")).as("80 → 60").isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> owner.update(sql, 1201, "too long")).as("超過 1200").isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> owner.update(sql, 0, "zero")).isInstanceOf(DataAccessException.class);
        assertThat(retentionMonths()).isEqualTo(80);

        assertThat(db().purgeCallLog(TestDb.APP)).isEqualTo(new TestDb.Purged(1, false));
        assertThat(callLogExists(now81)).isFalse();
        assertThat(callLogExists(now30)).as("24 個月時會刪，延長到 80 之後留著").isTrue();
        assertThat(app().queryForObject(db().isSqlServer()
            ? "select top (1) months from custody.call_log_purge_log order by seq desc"
            : "select months from custody.call_log_purge_log order by seq desc limit 1", Integer.class)).isEqualTo(80);
        assertThatThrownBy(() -> owner.update("delete from custody.call_log where request_id = ?", now30)).as("擁有者也照新的期限").isInstanceOf(DataAccessException.class);
    }

    /**
     * 清理的交易還沒結束時：寫呼叫紀錄不用等；另一個清理拿不到鎖，什麼都不做。過期的列是實際的大小（請求本文到上限 64 KB、
     * 路徑與說明填滿）：SQL Server 一句拿到約 5,000 個鎖會升級成表鎖，那時寫入就要等。
     */
    @Test
    void writesAreNotBlockedWhileAPurgeIsOpenAndASecondPurgeDoesNothing() throws Exception {
        db().purgeAllExpiredCallLogs();
        db().insertCallLogsAt("req_c" + hex(8) + "_", 2001, cutoff().minusDays(5), 64 * 1024);
        try (Connection purging = db().dataSource(TestDb.APP).getConnection()) {
            purging.setAutoCommit(false);
            JdbcTemplate purger = new JdbcTemplate(new SingleConnectionDataSource(purging, true));
            assertThat(db().purgeCallLog(purger)).isEqualTo(new TestDb.Purged(2000, true));
            assertNoTableLockOnCallLog(purger);

            JdbcTemplate writer = app();
            writer.setQueryTimeout(5);
            long start = System.nanoTime();
            String requestId = "req_" + hex(14);
            insertCallLog(writer, requestId);
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(3));

            JdbcTemplate other = app();
            other.setQueryTimeout(5);
            assertThat(db().purgeCallLog(other)).as("同時只跑一個").isEqualTo(new TestDb.Purged(0, false));
            purging.commit();
        }
        assertThat(db().purgeCallLog(TestDb.APP)).isEqualTo(new TestDb.Purged(1, false));
    }

    /** 清理的交易還開著時，它在 call_log 上沒有整張表的鎖（SQL Server 的鎖升級）；PostgreSQL 刪除只拿列鎖，不用查。 */
    void assertNoTableLockOnCallLog(JdbcTemplate purger) {
    }

    static String hex(int length) {
        StringBuilder sb = new StringBuilder();
        while (sb.length() < length) sb.append(UUID.randomUUID().toString().replace("-", ""));
        return sb.substring(0, length);
    }

    static String shortId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    String newInstitution(Instant certExpires) {
        String id = "inst-" + shortId();
        app().update("""
            insert into custody.institution (id, code, name, tax_id, contact_name, contact_email, status,
              cert_fingerprint, cert_expires_at, cert_registered_at)
            values (?, ?, ?, ?, ?, ?, 'active', ?, ?, ?)""",
            id, "T" + shortId().substring(0, 8), "測試客戶", shortId().substring(0, 8), "王小明", "tech@client.example",
            hex(64),
            OffsetDateTime.ofInstant(certExpires, ZoneOffset.UTC), OffsetDateTime.now(ZoneOffset.UTC));
        return id;
    }

    void insertAddress(String institutionId, int seq, String address) {
        app().update("""
            insert into custody.signing_address (id, institution_id, seq, hsm_key_label, address, public_key)
            values (?, ?, ?, ?, ?, ?)""",
            "adr_" + shortId(), institutionId, seq, "KM-SIGN-" + shortId() + "-" + seq, address, "0x04" + "ab".repeat(64));
    }

    String newAddress(String institutionId, int seq) {
        String address = "0x" + hex(40);
        insertAddress(institutionId, seq, address);
        return address;
    }

    void insertAdminLog(String detail) {
        app().update("insert into custody.admin_log (admin, admin_name, action, detail, ip, result) values ('admin', '管理員', 'TEST', ?, '127.0.0.1', 'ok')", detail);
    }

    void insertCallLog() {
        insertCallLog("req_" + shortId());
    }

    void insertCallLog(String requestId) {
        insertCallLog(app(), requestId);
    }

    static void insertCallLog(JdbcTemplate jdbc, String requestId) {
        jdbc.update("""
            insert into custody.call_log (request_id, method, path, endpoint, http_status, latency_ms, ip, summary)
            values (?, 'GET', '/v1/ping', 'ping', 200, 3, '127.0.0.1', 'ping')""", requestId);
    }

    String newSignRequest() {
        String institutionId = newInstitution(Instant.now().plusSeconds(86_400));
        String address = newAddress(institutionId, 1);
        String keyId = "key_" + shortId();
        app().update("""
            insert into custody.api_key (id, institution_id, key_hash, hint, status, created_by)
            values (?, ?, ?, 'ak_live_…test', 'active', 'activation')""",
            keyId, institutionId, hex(64));
        String id = "sr_" + shortId();
        app().update("""
            insert into custody.sign_request (id, request_id, institution_id, api_key_id, address, digest, status, signature_hex, latency_ms)
            values (?, ?, ?, ?, ?, ?, 'signed', ?, 5)""",
            id, "req_" + shortId(), institutionId, keyId, address, "0x" + "00".repeat(32), "0x" + "11".repeat(65));
        return id;
    }
}
