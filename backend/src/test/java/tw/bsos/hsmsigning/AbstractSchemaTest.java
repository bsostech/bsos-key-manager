package tw.bsos.hsmsigning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import tw.bsos.hsmsigning.support.TestDb;

abstract class AbstractSchemaTest {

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
            "institution", "institution_ip_allowlist", "signing_address", "activation_code", "api_key",
            "sign_request", "call_log", "admin_log", "mail_notification", "mail_notification_recipient", "mail_message", "mail_message_recipient", "mail_delivery", "system_health_level",
            "address_sign_lock", "sign_lock_key", "sign_request_approval");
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
        assertThatThrownBy(() -> app().update(
            "insert into custody.admin_log (logged_at, admin, admin_name, action, detail, ip, result) values (?, 'admin', 'n', 'T', 'd', '127.0.0.1', 'ok')",
            OffsetDateTime.of(2001, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC)))
            .isInstanceOf(DataAccessException.class);
    }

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
        // 登記的簽核鎖每一個都要簽，設定只剩要求與否（V3 拿掉 threshold 欄位）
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

    static final ZoneId TAIPEI = TestDb.TAIPEI;

    static LocalDate thisMonth() {
        return LocalDate.now(TAIPEI).withDayOfMonth(1);
    }

    abstract void createPartition(LocalDate month);

    /** 回傳新建幾個（PostgreSQL 是分割數，SQL Server 是邊界數）。 */
    abstract int ensurePartitions(String user, int monthsAhead);

    abstract long dropMonth(LocalDate month, long expectedRows);

    abstract LocalDate partitionMonthOf(String requestId);

    long callLogsIn(LocalDate month) {
        return app().queryForObject("select count(*) from custody.call_log where logged_at >= ? and logged_at < ?", Long.class,
            month.atStartOfDay(TAIPEI).toOffsetDateTime(), month.plusMonths(1).atStartOfDay(TAIPEI).toOffsetDateTime());
    }

    @Test
    void callLogHasAPartitionForEveryMonthUpToFourMonthsAhead() {
        ensurePartitions(TestDb.OWNER, 4);
        LocalDate m = thisMonth();
        assertThat(db().callLogPartitionMonths()).contains(m, m.plusMonths(1), m.plusMonths(2), m.plusMonths(3), m.plusMonths(4));
        assertThat(ensurePartitions(TestDb.OWNER, 4)).as("已經建好的不會重建").isZero();
    }

    @Test
    void aRowLandsInItsTaipeiMonthAndMidnightBelongsToTheNewMonth() {
        LocalDate m = thisMonth().minusMonths(6);
        createPartition(m.minusMonths(1));
        createPartition(m);
        String atMidnight = "req_" + hex(14), justBefore = "req_" + hex(14);
        db().insertCallLogAt(atMidnight, m.atStartOfDay(TAIPEI).toOffsetDateTime());
        db().insertCallLogAt(justBefore, m.atStartOfDay(TAIPEI).minusNanos(1000).toOffsetDateTime());
        assertThat(partitionMonthOf(atMidnight)).isEqualTo(m);
        assertThat(partitionMonthOf(justBefore)).isEqualTo(m.minusMonths(1));
    }

    @Test
    void aMonthIsDroppedOnlyWhenTheArchiveCountMatchesAndOtherMonthsStay() {
        LocalDate m = thisMonth().minusMonths(9);
        createPartition(m);
        createPartition(m.plusMonths(1));
        db().insertCallLogAt("req_" + hex(14), m.atStartOfDay(TAIPEI).plusDays(1).toOffsetDateTime());
        db().insertCallLogAt("req_" + hex(14), m.atStartOfDay(TAIPEI).plusDays(2).toOffsetDateTime());
        db().insertCallLogAt("req_" + hex(14), m.plusMonths(1).atStartOfDay(TAIPEI).plusDays(1).toOffsetDateTime());

        assertThatThrownBy(() -> dropMonth(m, 1)).as("備份筆數不符").isInstanceOf(DataAccessException.class);
        assertThat(callLogsIn(m)).as("不符就不卸下").isEqualTo(2);
        assertThat(dropMonth(m, 2)).isEqualTo(2);
        assertThat(callLogsIn(m)).isZero();
        assertThat(db().callLogPartitionMonths()).doesNotContain(m);
        assertThat(callLogsIn(m.plusMonths(1))).as("隔壁月份不動").isEqualTo(1);
    }

    @Test
    void theCurrentMonthCannotBeDroppedAndOnlyTheOwnerMaintainsPartitions() {
        ensurePartitions(TestDb.OWNER, 1);
        assertThatThrownBy(() -> dropMonth(thisMonth(), 0)).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> dropMonth(thisMonth().plusMonths(1), 0)).isInstanceOf(DataAccessException.class);
        for (String user : List.of(TestDb.APP, TestDb.READONLY)) {
            assertThatThrownBy(() -> ensurePartitions(user, 6)).as(user).isInstanceOf(DataAccessException.class);
        }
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
        app().update("""
            insert into custody.call_log (request_id, method, path, endpoint, http_status, latency_ms, ip, summary)
            values (?, 'GET', '/v1/ping', 'ping', 200, 3, '127.0.0.1', 'ping')""", "req_" + shortId());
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
