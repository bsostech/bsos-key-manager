package tw.bsos.hsmsigning.admin;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** 管理員帳號、登入狀態與管理員操作紀錄的資料存取（手寫 SQL，兩個資料庫共用同一份語法）。 */
@Component
public class AdminStore {
    public record AccountRow(String username, String displayName, String passwordHash, Instant initialPasswordExpiresAt, byte[] totpSecretEnc,
                             Long totpLastStep, Instant lockedUntil) {}

    public record SessionRow(String tokenHash, String username, String state, byte[] pendingTotpEnc, Instant rescueKitAt, Instant pendingAt, String ip,
                             Instant createdAt, Instant lastSeenAt) {}

    /** 救援信封裡的一組碼（只有雜湊）。issuedAt 認得是哪一套：信封換新後，舊套的流程不能再用。 */
    public record RescueRow(String kind, int slot, String codeHash, Instant issuedAt) {}

    /** 信封的現況：沒發過 issued 為 false；remainingBackup 是還沒用掉的備援碼組數。 */
    public record RescueStatus(boolean issued, Instant issuedAt, int remainingBackup, boolean resetAvailable) {}

    private static final String ACCOUNT = """
        select username, display_name, password_hash, initial_password_expires_at, totp_secret_enc, totp_last_step, locked_until
        from custody.admin_account""";
    private static final String SESSION = "select token_hash, username, state, pending_totp_enc, rescue_kit_at, pending_at, ip, created_at, last_seen_at from custody.admin_session";

    /** 新的失敗次數：窗口已過（或還沒有）就從 1 算起，否則加 1。 */
    private static final String NEW_COUNT = "case when failure_window_start is null or failure_window_start <= :windowStart then 1 else failure_count + 1 end";

    private final JdbcClient jdbc;

    AdminStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    AccountRow findAccount(String username) {
        return jdbc.sql(ACCOUNT + " where username = :u").param("u", username).query(AdminStore::account).optional().orElse(null);
    }

    /** 新帳號：密碼是一次性的初始密碼，同一個雜湊也記成「最近一次發放的初始密碼」。 */
    void insertAccount(String username, String displayName, String passwordHash, Instant initialExpiresAt) {
        jdbc.sql("""
            insert into custody.admin_account (username, display_name, password_hash, initial_password_expires_at, initial_password_seed_hash)
            values (:u, :n, :h, :e, :h)""")
            .param("u", username).param("n", displayName).param("h", passwordHash).param("e", utc(initialExpiresAt)).update();
    }

    /** 最近一次發放的初始密碼的雜湊（綁定、作廢後都留著）；沒有就回 null。 */
    String lastInitialPasswordHash(String username) {
        return jdbc.sql("select initial_password_seed_hash from custody.admin_account where username = :u").param("u", username)
            .query(String.class).optional().orElse(null);
    }

    /**
     * 作廢一個帳號的登入要件：密碼換成沒人知道的值、清掉驗證器與初始密碼、刪掉救援信封與登入狀態。帳號那一列留著（操作紀錄要對得上），
     * 之後要再用就跟還沒綁定的帳號一樣重新發初始密碼，但要換一組（initial_password_seed_hash 留著比對）。
     * 已經作廢過（沒有驗證器、沒有初始密碼）就不動，回 false。要在交易內呼叫。
     */
    boolean revokeCredentials(String username, String unusablePasswordHash, Instant now) {
        boolean changed = jdbc.sql("""
            update custody.admin_account set password_hash = :h, initial_password_expires_at = null, totp_secret_enc = null, totp_key_version = null,
              totp_last_step = null, failure_count = 0, failure_window_start = null, locked_until = null, updated_at = :now
            where username = :u and (totp_secret_enc is not null or initial_password_expires_at is not null)""")
            .param("h", unusablePasswordHash).param("now", utc(now)).param("u", username).update() == 1;
        if (changed) {
            jdbc.sql("delete from custody.admin_rescue_code where username = :u").param("u", username).update();
            deleteSessionsOf(username);
        }
        return changed;
    }

    /** 還沒綁定驗證器的帳號重新發一組初始密碼（也記成最近一次發放的初始密碼）；已綁定的不動。回傳是否真的改了。 */
    boolean reseedInitialPassword(String username, String passwordHash, Instant expiresAt, Instant now) {
        return jdbc.sql("""
            update custody.admin_account set password_hash = :h, initial_password_expires_at = :e, initial_password_seed_hash = :h,
              failure_count = 0, failure_window_start = null,
              locked_until = null, updated_at = :now where username = :u and totp_secret_enc is null""")
            .param("h", passwordHash).param("e", utc(expiresAt)).param("now", utc(now)).param("u", username).update() == 1;
    }

    /**
     * 記一次失敗：窗口內第 max 次就鎖定 lockMinutes 分鐘並把計數歸零。一條 UPDATE 原子完成，不先讀後寫，
     * 同時進來的失敗不會互相覆蓋，也不會因為重啟或多個實例而歸零。
     */
    void recordFailure(String username, Instant now, Instant windowStart, Instant lockedUntil, int max) {
        jdbc.sql("""
            update custody.admin_account set
              failure_count = case when (%1$s) >= :max then 0 else (%1$s) end,
              failure_window_start = case when (%1$s) >= :max then null
                                          when failure_window_start is null or failure_window_start <= :windowStart then :now
                                          else failure_window_start end,
              locked_until = case when (%1$s) >= :max then :lockedUntil else locked_until end,
              updated_at = :now
            where username = :u""".formatted(NEW_COUNT))
            .param("max", max).param("windowStart", utc(windowStart)).param("now", utc(now)).param("lockedUntil", utc(lockedUntil)).param("u", username).update();
    }

    Instant lockedUntil(String username) {
        return jdbc.sql("select locked_until from custody.admin_account where username = :u").param("u", username)
            .query((rs, n) -> instant(rs, "locked_until")).optional().orElse(null);
    }

    /** 登入成功清掉失敗計數。帳號這時已經被鎖住就不動（回 false）：不能因為一次成功把剛生效的鎖清掉。 */
    boolean clearFailures(String username, Instant now) {
        return jdbc.sql("""
            update custody.admin_account set failure_count = 0, failure_window_start = null, locked_until = null, updated_at = :now
            where username = :u and (locked_until is null or locked_until <= :now)""")
            .param("now", utc(now)).param("u", username).update() == 1;
    }

    /**
     * 首次綁定完成：寫入新密碼與加密後的驗證器密鑰，初始密碼就此作廢。
     * 條件寫在 UPDATE 裡：還沒綁定、初始密碼還在有效期內、沒有被鎖住，三者缺一回 false。
     * 兩個人同時完成綁定，只有一個會寫進去，後到的不會蓋掉先到的密碼與密鑰。
     */
    boolean enroll(String username, String passwordHash, byte[] totpSecretEnc, int keyVersion, long step, Instant now) {
        return jdbc.sql("""
            update custody.admin_account set password_hash = :h, totp_secret_enc = :s, totp_key_version = :v, totp_last_step = :step,
              initial_password_expires_at = null, password_changed_at = :now, failure_count = 0, failure_window_start = null, locked_until = null,
              updated_at = :now
            where username = :u and totp_secret_enc is null and initial_password_expires_at is not null and initial_password_expires_at > :now
              and (locked_until is null or locked_until <= :now)""")
            .param("h", passwordHash).param("s", totpSecretEnc).param("v", keyVersion).param("step", step).param("now", utc(now)).param("u", username).update() == 1;
    }

    /** 這一組驗證碼只能用一次：只有比上次用過的組別新才算數。回傳 false 表示重放。 */
    boolean advanceTotpStep(String username, long step) {
        return jdbc.sql("update custody.admin_account set totp_last_step = :step where username = :u and (totp_last_step is null or totp_last_step < :step)")
            .param("step", step).param("u", username).update() == 1;
    }

    /** 換密碼；帳號鎖住時不改、回 false（鎖定可能在慢雜湊的期間落下，條件寫在 UPDATE 裡才不會漏掉）。 */
    boolean setPassword(String username, String passwordHash, Instant now) {
        return jdbc.sql("""
            update custody.admin_account set password_hash = :h, password_changed_at = :now, updated_at = :now
            where username = :u and (locked_until is null or locked_until <= :now)""")
            .param("h", passwordHash).param("now", utc(now)).param("u", username).update() == 1;
    }

    void insertSession(String tokenHash, String username, String state, byte[] pendingTotpEnc, String ip, Instant now) {
        if (pendingTotpEnc == null) {
            jdbc.sql("insert into custody.admin_session (token_hash, username, state, ip, created_at, last_seen_at) values (:t, :u, :s, :ip, :now, :now)")
                .param("t", tokenHash).param("u", username).param("s", state).param("ip", ip).param("now", utc(now)).update();
        } else {
            jdbc.sql("insert into custody.admin_session (token_hash, username, state, pending_totp_enc, ip, created_at, last_seen_at) values (:t, :u, :s, :p, :ip, :now, :now)")
                .param("t", tokenHash).param("u", username).param("s", state).param("p", pendingTotpEnc).param("ip", ip).param("now", utc(now)).update();
        }
    }

    /** 忘記密碼：密碼重設碼通過後的暫時登入狀態，記下是哪一套信封。 */
    void insertResetSession(String tokenHash, String username, String ip, Instant rescueKitAt, Instant now) {
        jdbc.sql("insert into custody.admin_session (token_hash, username, state, rescue_kit_at, ip, created_at, last_seen_at) values (:t, :u, 'reset', :k, :ip, :now, :now)")
            .param("t", tokenHash).param("u", username).param("k", utc(rescueKitAt)).param("ip", ip).param("now", utc(now)).update();
    }

    /** 重新綁定驗證器的中途：把還沒生效的新密鑰暫存在目前這個登入狀態上。 */
    void setPendingTotp(String tokenHash, byte[] enc, Instant now) {
        jdbc.sql("update custody.admin_session set pending_totp_enc = :p, pending_at = :now where token_hash = :t").param("p", enc).param("now", utc(now)).param("t", tokenHash).update();
    }

    void clearPendingTotp(String tokenHash) {
        jdbc.sql("update custody.admin_session set pending_totp_enc = null, pending_at = null where token_hash = :t").param("t", tokenHash).update();
    }

    /** 重新綁定驗證器：換掉密鑰；只有已綁定、沒有鎖住的帳號才改得到。 */
    boolean replaceTotp(String username, byte[] totpSecretEnc, int keyVersion, long step, Instant now) {
        return jdbc.sql("""
            update custody.admin_account set totp_secret_enc = :s, totp_key_version = :v, totp_last_step = :step, updated_at = :now
            where username = :u and totp_secret_enc is not null and (locked_until is null or locked_until <= :now)""")
            .param("s", totpSecretEnc).param("v", keyVersion).param("step", step).param("now", utc(now)).param("u", username).update() == 1;
    }

    /** 整套救援信封換新：舊的全部刪掉，寫入 8 組備援碼與 1 組密碼重設碼的雜湊。要在交易內呼叫。 */
    void replaceRescueKit(String username, java.util.List<String> backupHashes, String resetHash, Instant now) {
        jdbc.sql("delete from custody.admin_rescue_code where username = :u").param("u", username).update();
        for (int i = 0; i < backupHashes.size(); i++) insertRescue(username, "backup", i + 1, backupHashes.get(i), now);
        insertRescue(username, "reset", 1, resetHash, now);
    }

    private void insertRescue(String username, String kind, int slot, String hash, Instant now) {
        jdbc.sql("insert into custody.admin_rescue_code (username, kind, slot, code_hash, issued_at) values (:u, :k, :s, :h, :at)")
            .param("u", username).param("k", kind).param("s", slot).param("h", hash).param("at", utc(now)).update();
    }

    java.util.List<RescueRow> unusedRescue(String username, String kind) {
        return jdbc.sql("select kind, slot, code_hash, issued_at from custody.admin_rescue_code where username = :u and kind = :k and used_at is null order by slot")
            .param("u", username).param("k", kind)
            .query((rs, n) -> new RescueRow(rs.getString("kind"), rs.getInt("slot"), rs.getString("code_hash"), instant(rs, "issued_at"))).list();
    }

    /** 這一組只能用一次：條件寫在 UPDATE 裡（還沒用過、而且是同一套信封），同時兩個人用同一組只有一個成功。 */
    boolean consumeRescue(String username, RescueRow row, Instant now) {
        return jdbc.sql("""
            update custody.admin_rescue_code set used_at = :now
            where username = :u and kind = :k and slot = :s and issued_at = :at and used_at is null""")
            .param("now", utc(now)).param("u", username).param("k", row.kind()).param("s", row.slot()).param("at", utc(row.issuedAt())).update() == 1;
    }

    RescueStatus rescueStatus(String username) {
        int[] unusedBackup = {0};
        boolean[] reset = {false};
        Instant[] issued = {null};
        jdbc.sql("""
            select kind, count(*) as total, sum(case when used_at is null then 1 else 0 end) as unused, min(issued_at) as issued
            from custody.admin_rescue_code where username = :u group by kind""")
            .param("u", username).query((rs, n) -> {
                if (rs.getString("kind").equals("backup")) unusedBackup[0] = rs.getInt("unused");
                else reset[0] = rs.getInt("unused") > 0;
                issued[0] = instant(rs, "issued");
                return null;
            }).list();
        return new RescueStatus(issued[0] != null, issued[0], unusedBackup[0], reset[0]);
    }

    SessionRow findSession(String tokenHash) {
        return jdbc.sql(SESSION + " where token_hash = :t").param("t", tokenHash).query(AdminStore::session).optional().orElse(null);
    }

    /** 只在上次活動早於 before 時才更新，避免每次呼叫都寫。 */
    void touchSession(String tokenHash, Instant now, Instant before) {
        jdbc.sql("update custody.admin_session set last_seen_at = :now where token_hash = :t and last_seen_at < :before")
            .param("now", utc(now)).param("t", tokenHash).param("before", utc(before)).update();
    }

    void deleteSession(String tokenHash) {
        jdbc.sql("delete from custody.admin_session where token_hash = :t").param("t", tokenHash).update();
    }

    void deleteSessionsOf(String username) {
        jdbc.sql("delete from custody.admin_session where username = :u").param("u", username).update();
    }

    /** 管理員操作紀錄：只能新增；時間戳與流水號由資料庫產生，不帶 logged_at。 */
    void insertAdminLog(String admin, String adminName, AdminAction action, String targetId, String targetName, String detail, String ip, String result) {
        jdbc.sql("""
            insert into custody.admin_log (admin, admin_name, action, target_id, target_name, detail, ip, result)
            values (:admin, :name, :action, :tid, :tname, :detail, :ip, :result)""")
            .param("admin", admin).param("name", adminName).param("action", action.name()).param("tid", targetId).param("tname", targetName)
            .param("detail", detail).param("ip", ip).param("result", result).update();
    }

    private static AccountRow account(ResultSet rs, int n) throws SQLException {
        long step = rs.getLong("totp_last_step");
        Long last = rs.wasNull() ? null : step;
        return new AccountRow(rs.getString("username"), rs.getString("display_name"), rs.getString("password_hash"), instant(rs, "initial_password_expires_at"),
            rs.getBytes("totp_secret_enc"), last, instant(rs, "locked_until"));
    }

    private static SessionRow session(ResultSet rs, int n) throws SQLException {
        return new SessionRow(rs.getString("token_hash"), rs.getString("username"), rs.getString("state"), rs.getBytes("pending_totp_enc"),
            instant(rs, "rescue_kit_at"), instant(rs, "pending_at"), rs.getString("ip"), instant(rs, "created_at"), instant(rs, "last_seen_at"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }

    private static OffsetDateTime utc(Instant t) {
        return t == null ? null : OffsetDateTime.ofInstant(t, ZoneOffset.UTC);
    }
}
