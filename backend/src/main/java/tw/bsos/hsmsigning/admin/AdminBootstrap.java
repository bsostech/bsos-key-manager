package tw.bsos.hsmsigning.admin;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import tw.bsos.hsmsigning.admin.AdminStore.AccountRow;
import tw.bsos.hsmsigning.security.Argon2idHasher;

/**
 * 管理員 admin 的初始密碼（環境變數 CUSTODY_ADMIN_INITIAL_PASSWORD）：
 * 沒有這個帳號就建立；帳號還沒綁定驗證器、初始密碼也過期了，就用同一個環境變數重新發一組新的有效期；
 * 已經綁定驗證器的帳號完全不看這個設定。初始密碼只存雜湊，用一次就作廢（綁定驗證器並設定新密碼時）。
 * 綁定完成後，請把環境變數從部署設定裡拿掉。
 */
@Component
public class AdminBootstrap implements ApplicationRunner {
    private static final Logger LOG = LoggerFactory.getLogger(AdminBootstrap.class);
    static final String USERNAME = "admin";
    static final String DISPLAY_NAME = "系統管理員";

    private final AdminStore store;
    private final Argon2idHasher hasher;
    private final Clock clock;
    private final String initialPassword;
    private final int hours;

    AdminBootstrap(AdminStore store, Argon2idHasher hasher, Clock clock, @Value("${custody.admin.initial-password:}") String initialPassword,
                   @Value("${custody.admin.initial-password-hours:24}") int hours) {
        this.store = store;
        this.hasher = hasher;
        this.clock = clock;
        this.initialPassword = initialPassword;
        this.hours = hours;
    }

    @Override
    public void run(ApplicationArguments args) {
        ensureAdmin(initialPassword);
    }

    /** 回傳這次是否建立或重新發放了初始密碼。 */
    public boolean ensureAdmin(String password) {
        AccountRow existing = store.findAccount(USERNAME);
        if (password == null || password.isBlank()) {
            if (existing == null) LOG.warn("還沒有管理員帳號，也沒有設定 CUSTODY_ADMIN_INITIAL_PASSWORD：後台無法登入");
            return false;
        }
        List<String> problems = AdminAuthService.passwordProblems(password, null);
        if (!problems.isEmpty()) throw new IllegalStateException("CUSTODY_ADMIN_INITIAL_PASSWORD 不符合密碼規則：" + String.join("、", problems));

        Instant now = clock.instant();
        Instant expires = now.plus(Duration.ofHours(hours));
        if (existing == null) {
            store.insertAccount(USERNAME, DISPLAY_NAME, hasher.hash(password), expires);
            store.insertAdminLog("system", "系統", AdminAction.ADMIN_SEED, USERNAME, DISPLAY_NAME, "建立管理員帳號與一次性初始密碼，" + hours + " 小時內有效", "127.0.0.1", "ok");
            LOG.warn("已建立管理員 {} 與一次性初始密碼（{} 小時內有效）；綁定驗證器後請把 CUSTODY_ADMIN_INITIAL_PASSWORD 從部署設定拿掉", USERNAME, hours);
            return true;
        }
        boolean unbound = existing.totpSecretEnc() == null;
        boolean expired = existing.initialPasswordExpiresAt() == null || !existing.initialPasswordExpiresAt().isAfter(now);
        if (unbound && expired && store.reseedInitialPassword(USERNAME, hasher.hash(password), expires, now)) {
            store.insertAdminLog("system", "系統", AdminAction.ADMIN_SEED, USERNAME, DISPLAY_NAME, "管理員尚未綁定驗證器，初始密碼已重新發放，" + hours + " 小時內有效", "127.0.0.1", "ok");
            LOG.warn("管理員 {} 尚未綁定驗證器且初始密碼已過期，已重新發放（{} 小時內有效）", USERNAME, hours);
            return true;
        }
        return false;
    }
}
