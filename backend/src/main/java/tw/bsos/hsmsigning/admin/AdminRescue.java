package tw.bsos.hsmsigning.admin;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.springframework.stereotype.Component;

import tw.bsos.hsmsigning.admin.AdminStore.RescueRow;
import tw.bsos.hsmsigning.security.Argon2idHasher;

/**
 * 救援信封：備援碼信封裝 8 組備援碼（代替驗證器），密碼重設碼信封裝 1 組密碼重設碼（代替密碼），
 * 交給兩位非管理員分開保管。明文只在產生當下回傳一次，資料庫只存 argon2id 雜湊；每一組只能用一次。
 * 慢雜湊很貴，所以產生（{@link #prepare}）在交易之外做，交易內只寫入（{@link #save}）。
 */
@Component
public class AdminRescue {
    public static final int BACKUP_COUNT = 8;
    /** 看起來像的字母與數字（0/O、1/I/L）不用，抄寫時不容易弄錯。 */
    private static final String ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789";
    private static final SecureRandom RANDOM = new SecureRandom();

    /** 給管理員看的明文，只回傳這一次。 */
    public record Kit(List<String> backupCodes, String resetCode, Instant issuedAt) {}

    /** 明文（要回傳）加雜湊（要寫入）。 */
    public record Prepared(Kit kit, List<String> backupHashes, String resetHash) {}

    private final AdminStore store;
    private final AdminLockout lockout;
    private final Argon2idHasher hasher;

    AdminRescue(AdminStore store, AdminLockout lockout, Argon2idHasher hasher) {
        this.store = store;
        this.lockout = lockout;
        this.hasher = hasher;
    }

    /** 產生新的一套（還沒寫入）。備援碼 XXXX-XXXX，重設碼 RST-XXXXX-XXXXX-XXXXX-XXXXX。 */
    public Prepared prepare(Instant now) {
        List<String> backup = new ArrayList<>();
        for (int i = 0; i < BACKUP_COUNT; i++) backup.add(random(4) + "-" + random(4));
        String reset = "RST-" + random(5) + "-" + random(5) + "-" + random(5) + "-" + random(5);
        List<String> hashes = backup.stream().map(c -> hasher.hash(normalize(c))).toList();
        return new Prepared(new Kit(List.copyOf(backup), reset, now), hashes, hasher.hash(normalize(reset)));
    }

    /** 寫入並讓舊的整套作廢；要在交易內呼叫。 */
    void save(String username, Prepared p) {
        store.replaceRescueKit(username, p.backupHashes(), p.resetHash(), p.kit().issuedAt());
    }

    /** 找出尚未使用且相符的備援碼；沒有就回 null。比對次數最多 8 次，每次都受慢雜湊同時進行的上限約束。 */
    RescueRow findBackup(String username, String input) {
        return find(username, "backup", input);
    }

    RescueRow findReset(String username, String input) {
        return find(username, "reset", input);
    }

    private RescueRow find(String username, String kind, String input) {
        String normalized = normalize(input);
        if (normalized.isEmpty()) return null;
        for (RescueRow row : store.unusedRescue(username, kind)) {
            if (lockout.checkPassword(normalized, row.codeHash())) return row;
        }
        return null;
    }

    /** 比對前正規化：去掉連字號與空白、轉大寫，容忍抄寫時的差異。 */
    static String normalize(String s) {
        return s == null ? "" : s.replaceAll("[^0-9A-Za-z]", "").toUpperCase();
    }

    private static String random(int length) {
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) sb.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
        return sb.toString();
    }
}
