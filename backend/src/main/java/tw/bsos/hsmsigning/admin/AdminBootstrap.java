package tw.bsos.hsmsigning.admin;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import tw.bsos.hsmsigning.admin.AdminStore.AccountRow;
import tw.bsos.hsmsigning.security.Argon2idHasher;

/**
 * 啟動時準備管理員帳號。兩個帳號，權限相同，各自有密碼、驗證器、救援信封與鎖定：
 * <ul>
 * <li>admin（系統管理員）：初始密碼在 CUSTODY_ADMIN_INITIAL_PASSWORD。</li>
 * <li>backup（備援管理員）：選用，部署時疊 compose.backup-admin.yaml 才開（CUSTODY_BACKUP_ADMIN_ENABLED=true），
 *     初始密碼在 CUSTODY_BACKUP_ADMIN_INITIAL_PASSWORD。給唯一的管理員被鎖住或不在時，還有人能做緊急操作。</li>
 * </ul>
 * 初始密碼的規則兩個帳號相同：沒有帳號就建立；帳號還沒綁定驗證器、初始密碼也過期了，就用同一個值重新發一組新的有效期；
 * 已經綁定驗證器的帳號完全不看這個設定。初始密碼只存雜湊，用一次就作廢（綁定驗證器並設定新密碼時）。綁定完成後，請把它從部署設定清掉。
 * <p>
 * 備援管理員關掉時（拿掉 compose.backup-admin.yaml），帳號已經存在就作廢它的登入要件（{@link AdminStore#revokeCredentials}）：
 * 沒有管理員管理頁，停用只能靠部署設定，關掉之後一定要登不進去。重新開啟時跟新帳號一樣，重新發初始密碼、重新綁定。
 * <p>
 * 在網頁伺服器開始接請求之前跑完（phase 比網頁伺服器早）：作廢之前，備援管理員舊的登入狀態不能有機會用到。
 */
@Component
public class AdminBootstrap implements SmartLifecycle {
    private static final Logger LOG = LoggerFactory.getLogger(AdminBootstrap.class);
    /** 一個管理員帳號：帳號、顯示名稱、初始密碼放在哪個設定（只用在日誌與錯誤訊息）。 */
    record AdminSeat(String username, String displayName, String setting) {}

    static final AdminSeat ADMIN = new AdminSeat("admin", "系統管理員", "CUSTODY_ADMIN_INITIAL_PASSWORD");
    static final AdminSeat BACKUP = new AdminSeat("backup", "備援管理員", "CUSTODY_BACKUP_ADMIN_INITIAL_PASSWORD");
    private static final SecureRandom RANDOM = new SecureRandom();

    private final AdminStore store;
    private final Argon2idHasher hasher;
    private final Clock clock;
    private final TransactionTemplate tx;
    private final String initialPassword;
    private final boolean backupEnabled;
    private final String backupInitialPassword;
    private final int hours;
    private volatile boolean running;

    AdminBootstrap(AdminStore store, Argon2idHasher hasher, Clock clock, TransactionTemplate tx,
                   @Value("${custody.admin.initial-password:}") String initialPassword,
                   @Value("${custody.admin.backup.enabled:false}") boolean backupEnabled,
                   @Value("${custody.admin.backup.initial-password:}") String backupInitialPassword,
                   @Value("${custody.admin.initial-password-hours:24}") int hours) {
        this.store = store;
        this.hasher = hasher;
        this.clock = clock;
        this.tx = tx;
        this.initialPassword = initialPassword;
        this.backupEnabled = backupEnabled;
        this.backupInitialPassword = backupInitialPassword;
        this.hours = hours;
    }

    @Override
    public void start() {
        ensureAdmin(initialPassword);
        if (backupEnabled) ensureBackupAdmin(backupInitialPassword);
        else revokeBackupAdmin();
        running = true;
    }

    @Override
    public void stop() {
        running = false;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /** 比網頁伺服器開始接請求早，跟系統檢查同一階段。 */
    @Override
    public int getPhase() {
        return WebServerApplicationContext.START_STOP_LIFECYCLE_PHASE - 1024;
    }

    /** admin：回傳這次是否建立或重新發放了初始密碼。 */
    public boolean ensureAdmin(String password) {
        return ensure(ADMIN, password, "後台無法登入");
    }

    /** backup（備援管理員已開啟）：規則同 admin，回傳這次是否建立或重新發放了初始密碼。 */
    public boolean ensureBackupAdmin(String password) {
        return ensure(BACKUP, password, "備援管理員還不能登入");
    }

    /** backup（備援管理員已關閉）：帳號存在就作廢它的登入要件；不存在或已經作廢過就不動。 */
    public void revokeBackupAdmin() {
        AccountRow existing = store.findAccount(BACKUP.username());
        if (existing != null) revoke(existing);
    }

    private boolean ensure(AdminSeat seat, String password, String withoutPassword) {
        AccountRow existing = store.findAccount(seat.username());
        if (password == null || password.isBlank()) {
            if (existing == null) LOG.warn("還沒有{}帳號 {}，也沒有設定 {}：{}", seat.displayName(), seat.username(), seat.setting(), withoutPassword);
            return false;
        }
        return seed(seat, password, existing);
    }

    private boolean seed(AdminSeat seat, String password, AccountRow existing) {
        String username = seat.username(), displayName = seat.displayName(), setting = seat.setting();
        List<String> problems = AdminAuthService.passwordProblems(password, null);
        if (!problems.isEmpty()) throw new IllegalStateException(setting + " 不符合密碼規則：" + String.join("、", problems));

        Instant now = clock.instant();
        Instant expires = now.plus(Duration.ofHours(hours));
        if (existing == null) {
            store.insertAccount(username, displayName, hasher.hash(password), expires);
            store.insertAdminLog("system", "系統", AdminAction.ADMIN_SEED, username, displayName, "建立管理員帳號與一次性初始密碼，" + hours + " 小時內有效", "127.0.0.1", "ok");
            LOG.warn("已建立{} {} 與一次性初始密碼（{} 小時內有效）；綁定驗證器後請把 {} 從部署設定清掉", displayName, username, hours, setting);
            return true;
        }
        boolean unbound = existing.totpSecretEnc() == null;
        boolean expired = existing.initialPasswordExpiresAt() == null || !existing.initialPasswordExpiresAt().isAfter(now);
        // 作廢過的帳號（沒有驗證器、也沒有初始密碼）重新開啟：同一組初始密碼不再發。部署設定裡留著的舊值，
        // 前一個綁定的人也知道，重新發等於讓他有機會搶先綁定。還沒綁定、只是過期的帳號照舊用同一組重發
        boolean revoked = unbound && existing.initialPasswordExpiresAt() == null;
        if (revoked) {
            String last = store.lastInitialPasswordHash(username);
            if (last != null && hasher.verify(password, last)) {
                LOG.warn("{} {} 作廢後重新開啟，但 {} 還是作廢前發過的那一組，沒有重新發放；換一組新的初始密碼再重建後端", displayName, username, setting);
                return false;
            }
        }
        if (unbound && expired && store.reseedInitialPassword(username, hasher.hash(password), expires, now)) {
            store.insertAdminLog("system", "系統", AdminAction.ADMIN_SEED, username, displayName, "管理員尚未綁定驗證器，初始密碼已重新發放，" + hours + " 小時內有效", "127.0.0.1", "ok");
            LOG.warn("{} {} 尚未綁定驗證器且初始密碼已過期，已重新發放（{} 小時內有效）", displayName, username, hours);
            return true;
        }
        return false;
    }

    private void revoke(AccountRow account) {
        // 已經作廢過（沒有驗證器、沒有初始密碼）：每次重啟都會走到這裡，不必再算一次慢雜湊
        if (account.totpSecretEnc() == null && account.initialPasswordExpiresAt() == null) return;
        // 換成沒人知道的密碼：雜湊格式照常，登入時照常比對（一定比對不過），不另外寫「停用」的判斷
        String unusable = hasher.hash(HexFormat.of().formatHex(randomBytes()));
        Instant now = clock.instant();
        Boolean changed = tx.execute(s -> {
            boolean c = store.revokeCredentials(account.username(), unusable, now);
            if (c) store.insertAdminLog("system", "系統", AdminAction.ADMIN_DISABLE, account.username(), account.displayName(),
                "部署設定已關閉備援管理員：密碼、驗證器與救援信封作廢，登入狀態全部登出", "127.0.0.1", "ok");
            return c;
        });
        if (Boolean.TRUE.equals(changed)) LOG.warn("部署設定已關閉備援管理員，{} 的密碼、驗證器與救援信封已作廢；重新開啟時要重新發初始密碼並綁定", account.username());
    }

    private static byte[] randomBytes() {
        byte[] b = new byte[32];
        RANDOM.nextBytes(b);
        return b;
    }
}
