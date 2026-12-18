package tw.bsos.hsmsigning.admin;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import tw.bsos.hsmsigning.api.ApiKeyGrace;

/** 後台「客戶管理」的資料存取（手寫 SQL，兩個資料庫共用同一份語法）。狀態變更都要在交易內、先鎖客戶列再呼叫。 */
@Component
public class InstitutionAdminStore {
    public record InstitutionRow(String id, String code, String name, String taxId, String contactName, String contactEmail, String contactPhone,
                                 String note, String status, Instant suspendedAt, String suspendReason, String suspendedBy, String certFingerprint,
                                 String certSubject, Instant certExpiresAt, Instant certRegisteredAt, int addressSeqNext, Instant ipAllowlistUpdatedAt,
                                 Instant createdAt, Instant updatedAt) {}

    public record AddressRow(String id, int seq, String hsmKeyLabel, String address, String publicKey, Instant createdAt, Instant retiredAt) {}

    public record KeyRow(String id, String hint, String status, String createdBy, Instant createdAt, Instant graceUntil, Instant revokedAt, String revokedBy,
                         Instant lastUsedAt) {}

    /** usableFrom：重發的啟用碼在冷卻期過了（或客戶提早同意）才能用；null＝產生當下就能用。 */
    public record ActivationRow(String id, String hint, String status, String createdBy, Instant createdAt, Instant activatedAt, Instant usableFrom) {}

    public record RecentCalls(long total, long failed, Instant lastAt) {}

    public record PreviousContact(String email, Instant changedAt, Instant notifyUntil) {}

    private static final String INSTITUTION = """
        select id, code, name, tax_id, contact_name, contact_email, contact_phone, note, status, suspended_at, suspend_reason, suspended_by,
               cert_fingerprint, cert_subject, cert_expires_at, cert_registered_at, address_seq_next, ip_allowlist_updated_at, created_at, updated_at
        from custody.institution""";

    private final JdbcClient jdbc;

    InstitutionAdminStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    List<InstitutionRow> list() {
        return jdbc.sql(INSTITUTION + " order by created_at desc, code desc").query(InstitutionAdminStore::institution).list();
    }

    InstitutionRow find(String id) {
        return jdbc.sql(INSTITUTION + " where id = :id").param("id", id).query(InstitutionAdminStore::institution).optional().orElse(null);
    }

    /** 下一個客戶編號 IN-0001、IN-0002…：取目前最大的加一。同時有兩個新增時，後寫入的會撞到唯一限制。 */
    String nextCode() {
        int max = 0;
        for (String code : jdbc.sql("select code from custody.institution").query(String.class).list()) {
            try {
                max = Math.max(max, Integer.parseInt(code.replace("IN-", "")));
            } catch (NumberFormatException ignored) {
                // 不是 IN-數字 格式的編號（人工建立）不參與排序
            }
        }
        return "IN-" + String.format("%04d", max + 1);
    }

    boolean addressRegistered(String address) {
        return jdbc.sql("select count(*) from custody.signing_address where address = :a").param("a", address).query(Integer.class).single() > 0;
    }

    boolean taxIdInUse(String taxId, String exceptInstitutionId) {
        return jdbc.sql("select count(*) from custody.institution where tax_id = :tax and id <> :id")
            .param("tax", taxId).param("id", exceptInstitutionId == null ? "" : exceptInstitutionId).query(Integer.class).single() > 0;
    }

    boolean certFingerprintInUse(String fingerprint, String exceptInstitutionId) {
        return jdbc.sql("select count(*) from custody.institution where cert_fingerprint = :fp and id <> :id")
            .param("fp", fingerprint).param("id", exceptInstitutionId == null ? "" : exceptInstitutionId).query(Integer.class).single() > 0;
    }

    void insertInstitution(InstitutionRow r) {
        jdbc.sql("""
            insert into custody.institution (id, code, name, tax_id, contact_name, contact_email, contact_phone, note, status, cert_fingerprint,
              cert_subject, cert_expires_at, cert_registered_at, address_seq_next, ip_allowlist_updated_at, created_at, updated_at)
            values (:id, :code, :name, :tax, :cn, :ce, :cp, :note, 'active', :fp, :subj, :exp, :reg, :seq, :ipu, :now, :now)""")
            .param("id", r.id()).param("code", r.code()).param("name", r.name()).param("tax", r.taxId()).param("cn", r.contactName())
            .param("ce", r.contactEmail()).param("cp", r.contactPhone()).param("note", r.note()).param("fp", r.certFingerprint())
            .param("subj", r.certSubject()).param("exp", utc(r.certExpiresAt())).param("reg", utc(r.certRegisteredAt())).param("seq", r.addressSeqNext())
            .param("ipu", utc(r.ipAllowlistUpdatedAt())).param("now", utc(r.createdAt())).update();
    }

    void updateProfile(String id, String name, String taxId, String contactName, String contactEmail, String contactPhone, String note, Instant now) {
        jdbc.sql("""
            update custody.institution set name = :name, tax_id = :tax, contact_name = :cn, contact_email = :ce, contact_phone = :cp, note = :note, updated_at = :now
            where id = :id""")
            .param("name", name).param("tax", taxId).param("cn", contactName).param("ce", contactEmail).param("cp", contactPhone).param("note", note)
            .param("now", utc(now)).param("id", id).update();
    }

    /** 改掉的聯絡 Email：notifyUntil 之前，安全相關的通知信也寄給它（MailService）。 */
    void insertPreviousContact(String id, String email, Instant changedAt, Instant notifyUntil, String changedBy) {
        jdbc.sql("""
            insert into custody.institution_previous_contact (institution_id, email, changed_at, notify_until, changed_by)
            values (:id, :email, :at, :until, :by)""")
            .param("id", id).param("email", email).param("at", utc(changedAt)).param("until", utc(notifyUntil)).param("by", changedBy).update();
    }

    /** 還在續收安全通知的舊聯絡 Email（後台客戶詳情顯示），依改掉的時間排序。 */
    List<PreviousContact> previousContacts(String id, Instant now) {
        return jdbc.sql("""
            select email, changed_at, notify_until from custody.institution_previous_contact
            where institution_id = :id and notify_until > :now order by changed_at, email""")
            .param("id", id).param("now", utc(now))
            .query((rs, n) -> new PreviousContact(rs.getString("email"), instant(rs, "changed_at"), instant(rs, "notify_until"))).list();
    }

    void updateCert(String id, String fingerprint, String subject, Instant expiresAt, Instant now) {
        jdbc.sql("""
            update custody.institution set cert_fingerprint = :fp, cert_subject = :subj, cert_expires_at = :exp, cert_registered_at = :now, updated_at = :now
            where id = :id""")
            .param("fp", fingerprint).param("subj", subject).param("exp", utc(expiresAt)).param("now", utc(now)).param("id", id).update();
    }

    List<String> allowlist(String id) {
        return jdbc.sql("select cidr from custody.institution_ip_allowlist where institution_id = :id order by cidr").param("id", id).query(String.class).list();
    }

    void replaceAllowlist(String id, List<String> cidrs, Instant now) {
        jdbc.sql("delete from custody.institution_ip_allowlist where institution_id = :id").param("id", id).update();
        for (String cidr : cidrs) {
            jdbc.sql("insert into custody.institution_ip_allowlist (institution_id, cidr) values (:id, :cidr)").param("id", id).param("cidr", cidr).update();
        }
        jdbc.sql("update custody.institution set ip_allowlist_updated_at = :now, updated_at = :now where id = :id").param("now", utc(now)).param("id", id).update();
    }

    List<AddressRow> addresses(String id) {
        return jdbc.sql("""
            select id, seq, hsm_key_label, address, public_key, created_at, retired_at from custody.signing_address where institution_id = :id
            order by seq desc""")
            .param("id", id).query((rs, n) -> new AddressRow(rs.getString("id"), rs.getInt("seq"), rs.getString("hsm_key_label"), rs.getString("address"),
                rs.getString("public_key"), instant(rs, "created_at"), instant(rs, "retired_at"))).list();
    }

    void insertAddress(String id, String institutionId, int seq, String label, String address, String publicKey, Instant now) {
        jdbc.sql("""
            insert into custody.signing_address (id, institution_id, seq, hsm_key_label, address, public_key, created_at)
            values (:id, :inst, :seq, :label, :addr, :pk, :now)""")
            .param("id", id).param("inst", institutionId).param("seq", seq).param("label", label).param("addr", address).param("pk", publicKey)
            .param("now", utc(now)).update();
    }

    /** 退役目前使用中的地址（一個客戶同時只有一個使用中），回傳是否有東西被退役。 */
    boolean retireActiveAddress(String institutionId, Instant now) {
        return jdbc.sql("update custody.signing_address set retired_at = :now where institution_id = :id and retired_at is null")
            .param("now", utc(now)).param("id", institutionId).update() > 0;
    }

    void setAddressSeqNext(String institutionId, int next, Instant now) {
        jdbc.sql("update custody.institution set address_seq_next = :n, updated_at = :now where id = :id").param("n", next).param("now", utc(now)).param("id", institutionId).update();
    }

    void suspend(String id, String reason, Instant now) {
        jdbc.sql("""
            update custody.institution set status = 'suspended', suspended_at = :now, suspend_reason = :reason, suspended_by = 'admin', updated_at = :now
            where id = :id and status = 'active'""").param("now", utc(now)).param("reason", reason).param("id", id).update();
    }

    void clearSuspension(String id, Instant now) {
        jdbc.sql("""
            update custody.institution set status = 'active', suspended_at = null, suspend_reason = null, suspended_by = null, updated_at = :now
            where id = :id and status = 'suspended'""").param("now", utc(now)).param("id", id).update();
    }

    List<KeyRow> keys(String id) {
        return jdbc.sql("""
            select id, hint, status, created_by, created_at, grace_until, revoked_at, revoked_by, last_used_at from custody.api_key where institution_id = :id
            order by created_at desc, id desc""")
            .param("id", id).query((rs, n) -> new KeyRow(rs.getString("id"), rs.getString("hint"), rs.getString("status"), rs.getString("created_by"),
                instant(rs, "created_at"), instant(rs, "grace_until"), instant(rs, "revoked_at"), rs.getString("revoked_by"), instant(rs, "last_used_at"))).list();
    }

    /** 有可用或寬限中 API Key 的客戶編號，列表用來判斷「啟用中」或「待啟用」（寬限期已過的不算）。 */
    Map<String, Boolean> institutionsWithUsableKey(Instant now) {
        Map<String, Boolean> out = new HashMap<>();
        jdbc.sql("select institution_id, status, grace_until from custody.api_key where status in ('active', 'grace')").query((rs, n) -> {
            Instant until = instant(rs, "grace_until");
            if (rs.getString("status").equals("active") || (until != null && until.isAfter(now))) out.put(rs.getString("institution_id"), true);
            return null;
        }).list();
        return out;
    }

    Map<String, String> activeAddresses() {
        Map<String, String> out = new HashMap<>();
        jdbc.sql("select institution_id, address from custody.signing_address where retired_at is null").query((rs, n) -> {
            out.put(rs.getString("institution_id"), rs.getString("address"));
            return null;
        }).list();
        return out;
    }

    /** 撤銷這個客戶所有還沒撤銷的 API Key（管理員撤銷），回傳被撤銷的提示碼。 */
    List<String> revokeAllKeys(String institutionId, Instant now) {
        List<String> hints = new ArrayList<>();
        // 寬限期已過的 Key 本來就已失效（顯示為系統撤銷），不再算成這次由管理員撤銷
        for (KeyRow k : keys(institutionId)) if (!k.status().equals("revoked") && !ApiKeyGrace.ended(k.status(), k.graceUntil(), now)) hints.add(k.hint());
        // 寬限期結束的不動（規則見 ApiKeyGrace）
        jdbc.sql("""
            update custody.api_key set status = 'revoked', grace_until = null, revoked_at = :now, revoked_by = 'admin'
            where institution_id = :id and status <> 'revoked' and not (status = 'grace' and grace_until < :now)""")
            .param("now", utc(now)).param("id", institutionId).update();
        return hints;
    }

    /** 撤銷一把 Key；已撤銷或寬限期已結束（規則見 ApiKeyGrace，已算撤銷）的不改，回 false。 */
    boolean revokeKey(String institutionId, String keyId, Instant now) {
        return jdbc.sql("""
            update custody.api_key set status = 'revoked', grace_until = null, revoked_at = :now, revoked_by = 'admin'
            where id = :key and institution_id = :id and status <> 'revoked'
              and not (status = 'grace' and grace_until < :now)""").param("now", utc(now)).param("key", keyId).param("id", institutionId).update() == 1;
    }

    List<ActivationRow> activationCodes(String id) {
        return jdbc.sql("""
            select id, hint, status, created_by, created_at, activated_at, usable_from from custody.activation_code
            where institution_id = :id order by created_at desc, id desc""")
            .param("id", id).query((rs, n) -> new ActivationRow(rs.getString("id"), rs.getString("hint"), rs.getString("status"), rs.getString("created_by"),
                instant(rs, "created_at"), instant(rs, "activated_at"), instant(rs, "usable_from"))).list();
    }

    /** since（含）到 until（不含）之間的呼叫次數、失敗次數（HTTP 400 以上，與呼叫紀錄的「失敗」篩選相同）與最近一次的時間。 */
    RecentCalls recentCalls(String id, Instant since, Instant until) {
        return jdbc.sql("""
            select count(*) as total, coalesce(sum(case when http_status >= 400 then 1 else 0 end), 0) as failed, max(logged_at) as last_at
            from custody.call_log where institution_id = :id and logged_at >= :since and logged_at < :until""")
            .param("id", id).param("since", utc(since)).param("until", utc(until))
            .query((rs, n) -> new RecentCalls(rs.getLong("total"), rs.getLong("failed"), instant(rs, "last_at"))).single();
    }

    void supersedePendingActivations(String institutionId) {
        jdbc.sql("update custody.activation_code set status = 'superseded' where institution_id = :id and status = 'pending'").param("id", institutionId).update();
    }

    /** usableFrom 為 null＝當下就能用（新增客戶）；重發的啟用碼是冷卻期結束的時間。 */
    void insertActivation(String id, String institutionId, String codeHash, String hint, String createdBy, Instant now, Instant usableFrom) {
        jdbc.sql("""
            insert into custody.activation_code (id, institution_id, code_hash, hint, status, created_by, created_at, usable_from)
            values (:id, :inst, :hash, :hint, 'pending', :by, :now, :usable)""")
            .param("id", id).param("inst", institutionId).param("hash", codeHash).param("hint", hint).param("by", createdBy).param("now", utc(now))
            .param("usable", utc(usableFrom)).update();
    }

    boolean activationPending(String id) {
        return jdbc.sql("select count(*) from custody.activation_code where id = :id and status = 'pending'").param("id", id).query(Integer.class).single() == 1;
    }

    /** 客戶提早同意：從現在起可用（效期也從現在起算）。已經可用的不往後延。 */
    void makeActivationUsable(String id, Instant now) {
        jdbc.sql("update custody.activation_code set usable_from = :now where id = :id and (usable_from is null or usable_from > :now)")
            .param("now", utc(now)).param("id", id).update();
    }

    void supersedeActivation(String id) {
        jdbc.sql("update custody.activation_code set status = 'superseded' where id = :id and status = 'pending'").param("id", id).update();
    }

    private static InstitutionRow institution(ResultSet rs, int n) throws SQLException {
        return new InstitutionRow(rs.getString("id"), rs.getString("code"), rs.getString("name"), rs.getString("tax_id"), rs.getString("contact_name"),
            rs.getString("contact_email"), rs.getString("contact_phone"), rs.getString("note"), rs.getString("status"), instant(rs, "suspended_at"),
            rs.getString("suspend_reason"), rs.getString("suspended_by"), rs.getString("cert_fingerprint"), rs.getString("cert_subject"),
            instant(rs, "cert_expires_at"), instant(rs, "cert_registered_at"), rs.getInt("address_seq_next"), instant(rs, "ip_allowlist_updated_at"),
            instant(rs, "created_at"), instant(rs, "updated_at"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }

    private static OffsetDateTime utc(Instant t) {
        return t == null ? null : OffsetDateTime.ofInstant(t, ZoneOffset.UTC);
    }
}
