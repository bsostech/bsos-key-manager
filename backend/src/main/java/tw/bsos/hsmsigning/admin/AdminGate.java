package tw.bsos.hsmsigning.admin;

import java.time.Instant;

import org.springframework.stereotype.Component;

import tw.bsos.hsmsigning.admin.AdminAuthService.Principal;
import tw.bsos.hsmsigning.admin.AdminStore.AccountRow;

/**
 * 高風險操作執行前再驗一次密碼（或目前的 6 位數）的閘門，用在這些後台操作：變更地址、更換憑證、重新產生啟用碼、
 * 撤銷 API Key、停用客戶、恢復客戶、更新 IP 白名單、簽核鎖的三個設定操作（新增、移除位址，開啟或關閉）、修改通知信（含還原預設）。
 * 失敗一律計入同一套鎖定、留一筆操作紀錄（用該操作自己的代碼，結果 failed），而且先於業務交易提交；
 * 所以呼叫端必須在開業務交易「之前」呼叫，通過了才開始改資料。
 */
@Component
public class AdminGate {
    private final AdminStore store;
    private final AdminLockout lockout;
    private final TotpCrypto crypto;
    private final AdminRescue rescue;
    private final java.time.Clock clock;

    /** 第二道驗證：目前驗證器的 6 位數，或一組備援碼（兩者擇一）。 */
    public record SecondFactor(String code, String backupCode) {
        boolean hasBoth() {
            return code != null && !code.isBlank() && backupCode != null && !backupCode.isBlank();
        }

        boolean isBackup() {
            return backupCode != null && !backupCode.isBlank();
        }
    }

    AdminGate(AdminStore store, AdminLockout lockout, TotpCrypto crypto, AdminRescue rescue, java.time.Clock clock) {
        this.store = store;
        this.lockout = lockout;
        this.crypto = crypto;
        this.rescue = rescue;
        this.clock = clock;
    }

    /** 密碼對才放行；錯了丟 401（剛好鎖住則丟 423）。沒帶密碼回 400，跟漏填第二道驗證一樣不算猜測。 */
    public void requirePassword(Principal principal, String password, AdminAction action, String targetId, String targetName) {
        AccountRow account = account(principal);
        lockout.rejectIfLocked(account, action, principal.ip());
        if (password == null || password.isBlank()) throw new AdminException(400, "INVALID_REQUEST", "請輸入密碼。");
        if (!lockout.checkPassword(password, account.passwordHash())) {
            throw lockout.failure(account, action, "管理員密碼驗證失敗，未執行", principal.ip(), targetId, targetName,
                new AdminException(401, "PASSWORD_INVALID", "密碼錯誤，未執行。這次嘗試已記入操作紀錄。"));
        }
        lockout.requireStillUnlocked(account, action, principal.ip());
    }

    /** 目前驗證器的 6 位數對才放行；同一組驗證碼只能用一次。 */
    public void requireSecondFactor(Principal principal, String code, AdminAction action) {
        requireSecondFactor(principal, new SecondFactor(code, null), action);
    }

    /**
     * 換驗證器、換救援信封用：除了密碼，還要目前驗證器的 6 位數或一組備援碼，避免有人趁登入中的工作階段把第二道驗證換到自己的手機。
     * 備援碼通過就立刻作廢（即使之後的操作失敗）。失敗計入同一套鎖定。回傳是用哪一種通過的，給操作紀錄用。
     */
    public String requireSecondFactor(Principal principal, SecondFactor factor, AdminAction action) {
        AccountRow account = account(principal);
        lockout.rejectIfLocked(account, action, principal.ip());
        if (factor.hasBoth()) throw new AdminException(400, "INVALID_REQUEST", "驗證碼與備援碼擇一輸入。");
        if (!factor.isBackup() && (factor.code() == null || factor.code().isBlank())) {
            throw new AdminException(400, "INVALID_REQUEST", "除了密碼，還要輸入目前驗證器的 6 位數或一組備援碼。");   // 漏填，不算猜測
        }
        if (factor.isBackup()) {
            AdminStore.RescueRow row = rescue.findBackup(account.username(), factor.backupCode());
            Instant now = clock.instant();
            if (row == null || !store.consumeRescue(account.username(), row, now)) {
                throw lockout.failure(account, action, "管理員備援碼驗證失敗，未執行", principal.ip(), null, null,
                    new AdminException(401, "INVALID_CODE", "備援碼不正確或已用過，未執行。這次嘗試已記入操作紀錄。"));
            }
            lockout.requireStillUnlocked(account, action, principal.ip());
            return "備援碼（剩餘 " + store.rescueStatus(account.username()).remainingBackup() + " 組）";
        }
        String code = factor.code();
        String secret = crypto.decrypt(account.totpSecretEnc(), AdminAuthService.totpAad(account.username()));
        long step = Totp.matchStep(secret, code, clock.millis());
        if (step < 0 || !store.advanceTotpStep(account.username(), step)) {
            throw lockout.failure(account, action, "管理員驗證碼驗證失敗，未執行", principal.ip(), null, null,
                new AdminException(401, "INVALID_CODE", "驗證碼錯誤，未執行。這次嘗試已記入操作紀錄。"));
        }
        lockout.requireStillUnlocked(account, action, principal.ip());
        return "驗證器";
    }

    private AccountRow account(Principal principal) {
        AccountRow a = store.findAccount(principal.username());
        if (a == null) throw new AdminException(401, "UNAUTHENTICATED", "尚未登入或登入已失效，請重新登入。");
        return a;
    }
}
