package tw.bsos.hsmsigning.admin;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import tw.bsos.hsmsigning.admin.AdminStore.AccountRow;

import tw.bsos.hsmsigning.security.Argon2idHasher;

/**
 * 登入失敗、再驗密碼失敗、再驗 6 位數失敗共用的一套鎖定：從第一次失敗起 15 分鐘內累計 5 次就鎖 15 分鐘（固定窗口，過了窗口重新計算）並讓所有登入狀態失效，時間到自動解鎖。
 * 計數與紀錄寫在自己獨立的交易裡、先提交：呼叫端的業務交易之後回滾，也不會把失敗的計次與紀錄一起帶走
 * （否則在業務交易裡驗密碼，驗錯的紀錄會跟著回滾，等於可以無限次猜密碼而且沒有痕跡）。
 */
@Component
public class AdminLockout {
    static final int MAX_FAILURES = 5;
    static final Duration WINDOW = Duration.ofMinutes(15), LOCK = Duration.ofMinutes(15);
    private static final String LOCKED_SUFFIX = "；已連續失敗 " + MAX_FAILURES + " 次，鎖定 15 分鐘並登出";

    private final AdminStore store;
    private final Argon2idHasher hasher;
    private final Clock clock;
    private final TransactionTemplate requiresNew;
    private final Semaphore hashing;

    AdminLockout(AdminStore store, Argon2idHasher hasher, Clock clock, PlatformTransactionManager tm,
                 @Value("${custody.admin.max-concurrent-hashing:4}") int maxHashing) {
        this.store = store;
        this.hasher = hasher;
        this.clock = clock;
        this.requiresNew = new TransactionTemplate(tm);
        this.requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.hashing = new Semaphore(maxHashing);
    }

    /** 已鎖定就直接拒絕（在做慢雜湊之前），回 423 與解鎖時間。 */
    void rejectIfLocked(AccountRow account, AdminAction action, String ip) {
        Instant now = clock.instant();
        if (account.lockedUntil() != null && account.lockedUntil().isAfter(now)) {
            store.insertAdminLog(account.username(), account.displayName(), action, null, null, "帳號鎖定中，未驗證", ip, "failed");
            throw locked(account.lockedUntil());
        }
    }

    /**
     * 慢雜湊做完之後再讀一次鎖定狀態：同時送出的猜測可能在鎖定生效前都通過了第一次檢查，
     * 其中一個剛好猜對也不能放行。
     */
    void requireStillUnlocked(AccountRow account, AdminAction action, String ip) {
        Instant until = store.lockedUntil(account.username());
        if (until != null && until.isAfter(clock.instant())) {
            store.insertAdminLog(account.username(), account.displayName(), action, null, null, "帳號鎖定中，未放行", ip, "failed");
            throw locked(until);
        }
    }

    /** 慢雜湊同時進行的數量有上限，超過回 429。 */
    boolean checkPassword(String password, String passwordHash) {
        try {
            if (!hashing.tryAcquire(2, TimeUnit.SECONDS)) throw new AdminException(429, "RATE_LIMITED", "同時驗證的人數過多，請稍後再試").retryAfter(2);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AdminException(503, "UNAVAILABLE", "服務暫時無法處理，請稍後再試");
        }
        try {
            return hasher.verify(password == null ? "" : password, passwordHash);
        } finally {
            hashing.release();
        }
    }

    /**
     * 記一次失敗（含操作紀錄）。這一次剛好把帳號鎖住就回 423，否則回呼叫端準備好的 ifNotLocked。
     * 呼叫端用 throw 丟出回傳值。
     */
    AdminException failure(AccountRow account, AdminAction action, String detail, String ip, String targetId, String targetName, AdminException ifNotLocked) {
        Instant now = clock.instant();
        Instant lockedUntil = requiresNew.execute(s -> {
            store.recordFailure(account.username(), now, now.minus(WINDOW), now.plus(LOCK), MAX_FAILURES);
            Instant until = store.lockedUntil(account.username());
            boolean locked = until != null && until.isAfter(now);
            if (locked) store.deleteSessionsOf(account.username());   // 鎖定 = 強制登出
            store.insertAdminLog(account.username(), account.displayName(), action, targetId, targetName, locked ? detail + LOCKED_SUFFIX : detail, ip, "failed");
            return locked ? until : null;
        });
        return lockedUntil == null ? ifNotLocked : locked(lockedUntil);
    }

    static AdminException locked(Instant until) {
        return new AdminException(423, "ACCOUNT_LOCKED", "驗證失敗次數過多，帳號已鎖定並登出，請稍後重新登入。").lockedUntil(until);
    }
}
