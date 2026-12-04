package tw.bsos.hsmsigning.signlock;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * 簽核鎖的資料存取（手寫 SQL，兩個資料庫共用同一份語法）。客戶 API（簽名、查詢）與後台（設定、變更地址時複製）共用。
 * 一個簽名地址一套：address_sign_lock 一列（沒有這一列＝不要求、門檻 1）加上 sign_lock_key 裡未移除的位址。
 * 會改設定的方法都要在交易內、先鎖客戶列再呼叫（同一個簽名地址只屬於一家客戶，客戶列鎖就把同一套設定的變更排成一個一個做）。
 */
@Component
public class SignLockStore {
    /** 一個簽名地址最多登記幾個簽核鎖位址。 */
    public static final int MAX_KEYS = 20;
    /** 一筆簽名請求最多附幾個簽核鎖簽名。 */
    public static final int MAX_APPROVALS = 10;
    /** 門檻的上限：超過一筆請求能附的簽名數就永遠簽不過。 */
    public static final int MAX_THRESHOLD = MAX_APPROVALS;

    /** 地址的設定；沒有設定過時 {@link #NONE}（不要求、門檻 1、沒有更新時間）。 */
    public record Policy(boolean required, int threshold, Instant updatedAt, String updatedBy) {
        public static final Policy NONE = new Policy(false, 1, null, null);
    }

    public record Key(String id, String address, String lockAddress, String note, String proofMessage, String proofSignature, Instant boundAt) {}

    /** 一個地址的完整設定：policy 加上未移除的位址（依登記時間排序）。 */
    public record Lock(Policy policy, List<Key> keys) {
        /** 未移除的簽核鎖位址（小寫），依登記時間排序。 */
        public List<String> lockAddresses() {
            return keys.stream().map(Key::lockAddress).toList();
        }
    }

    private static final String KEY_COLUMNS = "id, address, lock_address, note, proof_message, proof_signature, bound_at";
    private static final RowMapper<Key> KEY_ROW = (rs, n) -> new Key(rs.getString("id"), rs.getString("address"), rs.getString("lock_address"),
        rs.getString("note"), rs.getString("proof_message"), rs.getString("proof_signature"), instant(rs, "bound_at"));

    private final JdbcClient jdbc;

    SignLockStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Lock lock(String address) {
        return new Lock(policy(address), activeKeys(address));
    }

    public Policy policy(String address) {
        return jdbc.sql("select required, threshold, updated_at, updated_by from custody.address_sign_lock where address = :a").param("a", address)
            .query((rs, n) -> new Policy(rs.getBoolean("required"), rs.getInt("threshold"), instant(rs, "updated_at"), rs.getString("updated_by")))
            .optional().orElse(Policy.NONE);
    }

    /** 未移除的簽核鎖位址，依登記時間排序（同一時間再依編號，順序固定）。 */
    public List<Key> activeKeys(String address) {
        return jdbc.sql("select " + KEY_COLUMNS + " from custody.sign_lock_key where address = :a and removed_at is null order by bound_at, id")
            .param("a", address).query(KEY_ROW).list();
    }

    /** 這段綁定文字在這個簽名地址底下用過沒有（含已移除的；用過即作廢）。 */
    public boolean proofUsed(String address, String proofMessage) {
        return jdbc.sql("select count(*) from custody.sign_lock_key where address = :a and proof_message = :m")
            .param("a", address).param("m", proofMessage).query(Integer.class).single() > 0;
    }

    /** 寫入或更新地址的設定（先 UPDATE，沒有這一列才 INSERT；呼叫端已鎖客戶列，不會兩個同時插入）。 */
    public void savePolicy(String address, boolean required, int threshold, Instant now, String by) {
        int updated = jdbc.sql("update custody.address_sign_lock set required = :r, threshold = :t, updated_at = :now, updated_by = :by where address = :a")
            .param("r", required).param("t", threshold).param("now", utc(now)).param("by", by).param("a", address).update();
        if (updated == 0) {
            jdbc.sql("insert into custody.address_sign_lock (address, required, threshold, updated_at, updated_by) values (:a, :r, :t, :now, :by)")
                .param("a", address).param("r", required).param("t", threshold).param("now", utc(now)).param("by", by).update();
        }
    }

    public void insertKey(Key k) {
        jdbc.sql("""
            insert into custody.sign_lock_key (id, address, lock_address, note, proof_message, proof_signature, bound_at)
            values (:id, :a, :lock, :note, :msg, :sig, :at)""")
            .param("id", k.id()).param("a", k.address()).param("lock", k.lockAddress()).param("note", k.note()).param("msg", k.proofMessage())
            .param("sig", k.proofSignature()).param("at", utc(k.boundAt())).update();
    }

    /** 標記移除（不刪列）；回傳有沒有改到（已移除或不屬於這個地址的不動）。 */
    public boolean removeKey(String address, String keyId, Instant now) {
        return jdbc.sql("update custody.sign_lock_key set removed_at = :now where id = :id and address = :a and removed_at is null")
            .param("now", utc(now)).param("id", keyId).param("a", address).update() == 1;
    }

    /** 這筆簽名由哪幾把簽核鎖放行；與簽名紀錄同一個交易寫入，之後不能改。 */
    public void insertApprovals(String signRequestId, Collection<String> lockAddresses) {
        for (String lock : lockAddresses) {
            jdbc.sql("insert into custody.sign_request_approval (sign_request_id, lock_address) values (:id, :lock)")
                .param("id", signRequestId).param("lock", lock).update();
        }
    }

    /** 每筆簽名紀錄的放行位址（小寫、依位址排序）；沒有的不在回傳裡。 */
    public Map<String, List<String>> approvalsOf(Collection<String> signRequestIds) {
        Map<String, TreeSet<String>> sorted = new HashMap<>();
        if (!signRequestIds.isEmpty()) {
            jdbc.sql("select sign_request_id, lock_address from custody.sign_request_approval where sign_request_id in (:ids)")
                .param("ids", new ArrayList<>(signRequestIds))
                .query((rs, n) -> sorted.computeIfAbsent(rs.getString("sign_request_id"), k -> new TreeSet<>()).add(rs.getString("lock_address")))
                .list();
        }
        Map<String, List<String>> out = new HashMap<>();
        sorted.forEach((id, set) -> out.put(id, List.copyOf(set)));
        return out;
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }

    private static OffsetDateTime utc(Instant t) {
        return t == null ? null : OffsetDateTime.ofInstant(t, ZoneOffset.UTC);
    }
}
