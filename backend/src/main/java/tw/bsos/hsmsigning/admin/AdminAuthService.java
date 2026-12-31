package tw.bsos.hsmsigning.admin;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import tw.bsos.hsmsigning.admin.AdminGate.SecondFactor;
import tw.bsos.hsmsigning.admin.AdminStore.AccountRow;
import tw.bsos.hsmsigning.admin.AdminStore.RescueRow;
import tw.bsos.hsmsigning.admin.AdminStore.RescueStatus;
import tw.bsos.hsmsigning.admin.AdminStore.SessionRow;
import tw.bsos.hsmsigning.api.IpRange;
import tw.bsos.hsmsigning.security.Argon2idHasher;

/**
 * 後台管理員的登入、驗證碼、登出與改密碼。規則：
 * 密碼加驗證器（TOTP）；首次登入用一次性的初始密碼，綁定驗證器並設定新密碼後初始密碼作廢；
 * 失敗合併計入同一套鎖定（{@link AdminLockout}）；閒置 15 分鐘自動登出。
 * 權杖只在 cookie，資料庫只存 SHA-256；驗證碼通過就換一個新權杖（防工作階段固定）。
 */
@Service
public class AdminAuthService {
    static final Duration IDLE = Duration.ofMinutes(15);
    static final Duration PENDING = Duration.ofMinutes(5);
    private static final Duration TOUCH_EVERY = Duration.ofSeconds(30);
    public static final int MIN_PASSWORD_LENGTH = 12;

    /** 登入第一步的結果：下一步要驗證碼（verify）還是首次綁定（enroll，附密鑰與 otpauth）。 */
    public record LoginStep(String next, String secret, String otpauth, String token) {}

    /** 已通過的管理員與他這次的權杖。 */
    public record Principal(String username, String displayName, String tokenHash, String ip) {}

    /** 驗證碼通過後建立的登入狀態（新權杖）。首次綁定時附救援信封明文；用備援碼登入時附剩餘組數。 */
    public record Established(Principal principal, String token, AdminRescue.Kit rescueKit, Integer remainingBackup) {}

    private static final SecureRandom RANDOM = new SecureRandom();

    private final AdminStore store;
    private final AdminLockout lockout;
    private final TotpCrypto crypto;
    private final Argon2idHasher hasher;
    private final Clock clock;
    private final TransactionTemplate tx;
    private final AdminRescue rescue;
    private final String dummyHash;
    /** 驗證器 App 顯示的服務名稱，只在綁定時寫進 otpauth；改了只影響之後綁定的帳號，驗證碼照常。 */
    private final String issuer;

    AdminAuthService(AdminStore store, AdminLockout lockout, TotpCrypto crypto, AdminRescue rescue, Argon2idHasher hasher, Clock clock, TransactionTemplate tx,
                     @Value("${custody.admin.totp-issuer:BSOS Key Manager}") String issuer) {
        // 冒號是 otpauth 標籤裡分隔服務名稱與帳號的符號，有的驗證器會因此把名稱切錯
        String name = issuer == null ? "" : issuer.strip();
        if (name.isEmpty() || name.contains(":"))
            throw new IllegalStateException("custody.admin.totp-issuer（環境變數 CUSTODY_ADMIN_TOTPISSUER，部署時是 .env 的 HSM_TOTP_ISSUER）不能是空的，也不能有冒號：「" + name + "」");
        this.store = store;
        this.lockout = lockout;
        this.crypto = crypto;
        this.rescue = rescue;
        this.hasher = hasher;
        this.clock = clock;
        this.tx = tx;
        this.dummyHash = hasher.hash("dummy-password-for-unknown-accounts");
        this.issuer = name;
    }

    public LoginStep login(String username, String password, String ip) {
        AccountRow account = findByInput(username);
        if (account == null) {
            lockout.checkPassword(password, dummyHash);   // 帳號不存在也花一樣的時間
            store.insertAdminLog("（未知帳號）", "—", AdminAction.LOGIN_FAILED, null, null, "帳號或密碼錯誤", ip, "failed");
            throw invalidCredentials();
        }
        lockout.rejectIfLocked(account, AdminAction.LOGIN_FAILED, ip);
        if (!lockout.checkPassword(password, account.passwordHash())) {
            throw lockout.failure(account, AdminAction.LOGIN_FAILED, "登入失敗：密碼錯誤", ip, null, null, invalidCredentials());
        }
        lockout.requireStillUnlocked(account, AdminAction.LOGIN_FAILED, ip);
        Instant now = clock.instant();
        String token = newToken();
        if (account.totpSecretEnc() == null) {
            if (account.initialPasswordExpiresAt() == null || !account.initialPasswordExpiresAt().isAfter(now)) {
                store.insertAdminLog(account.username(), account.displayName(), AdminAction.LOGIN_FAILED, null, null, "登入失敗：初始密碼已過期", ip, "failed");
                throw new AdminException(401, "INITIAL_PASSWORD_EXPIRED", "初始密碼已過期，請聯絡維運人員重新發放。");
            }
            String secret = Totp.generateSecret();
            store.insertSession(hash(token), account.username(), "enroll", crypto.encrypt(secret, pendingAad(account.username())), ip, now);
            return new LoginStep("enroll", secret, Totp.otpauthUri(issuer, account.username(), secret), token);
        }
        store.insertSession(hash(token), account.username(), "password_ok", null, ip, now);
        return new LoginStep("verify", null, null, token);
    }

    /**
     * 第二步：驗證器 6 位數或一組備援碼（首次綁定只能用新密鑰的驗證碼；忘記密碼的流程另外要新密碼）。
     * 通過就換一個新權杖。首次綁定會同時產生救援信封，明文只回傳這一次。
     */
    public Established verify(String token, SecondFactor factor, String newPassword, String ip) {
        SessionRow pending = pendingSession(token);
        AccountRow account = requireAccount(pending.username());
        lockout.rejectIfLocked(account, AdminAction.LOGIN_FAILED, ip);
        if (factor == null || factor.hasBoth() || (!factor.isBackup() && (factor.code() == null || factor.code().isBlank()))) {
            throw new AdminException(400, "INVALID_REQUEST", "請輸入驗證碼或備援碼（擇一）。");
        }
        Instant now = clock.instant();
        boolean enroll = pending.state().equals("enroll"), reset = pending.state().equals("reset");
        if (enroll && factor.isBackup()) throw new AdminException(400, "INVALID_REQUEST", "首次綁定只能用新密鑰的驗證碼。");
        AdminAction action = enroll ? AdminAction.MFA_ENROLL : AdminAction.LOGIN_FAILED;

        if (enroll || reset) {
            // 這裡只檢查格式：「與目前密碼相同」要等第二道驗證通過才比對，否則只拿到密碼重設碼的人可以用這個回應反覆試探目前的密碼
            List<String> problems = passwordProblems(newPassword, null);
            if (!problems.isEmpty()) throw invalidPassword(problems);
        }
        if (enroll && (account.initialPasswordExpiresAt() == null || !account.initialPasswordExpiresAt().isAfter(now))) {
            store.deleteSession(pending.tokenHash());
            throw new AdminException(401, "INITIAL_PASSWORD_EXPIRED", "初始密碼已過期，請聯絡維運人員重新發放。");
        }
        if (reset && !resetCodeStillCurrent(account.username(), pending)) {
            store.deleteSession(pending.tokenHash());
            throw resetInvalid();
        }

        RescueRow backupRow = null;
        String secret = null;
        long step = -1;
        if (factor.isBackup()) {
            backupRow = rescue.findBackup(account.username(), factor.backupCode());
            if (backupRow == null) {
                throw lockout.failure(account, action, reset ? "忘記密碼：備援碼錯誤" : "登入失敗：備援碼錯誤", ip, null, null,
                    new AdminException(401, "INVALID_CODE", "備援碼錯誤或已用過。"));
            }
        } else {
            secret = enroll ? crypto.decrypt(pending.pendingTotpEnc(), pendingAad(account.username())) : crypto.decrypt(account.totpSecretEnc(), totpAad(account.username()));
            step = Totp.matchStep(secret, factor.code(), now.toEpochMilli());
            boolean accepted = step >= 0 && (enroll || store.advanceTotpStep(account.username(), step));   // 同一組驗證碼只能用一次
            if (!accepted) {
                throw lockout.failure(account, action, enroll ? "綁定驗證器失敗：驗證碼錯誤" : reset ? "忘記密碼：驗證碼錯誤" : "登入失敗：驗證碼錯誤", ip, null, null,
                    new AdminException(401, "INVALID_CODE", "驗證碼錯誤，請重新輸入。"));
            }
        }
        lockout.requireStillUnlocked(account, action, ip);
        // 首次綁定不可沿用初始密碼；忘記密碼則不比對，任何回應都不能讓人藉此探測目前的密碼
        if (enroll && lockout.checkPassword(newPassword, account.passwordHash())) throw invalidPassword(List.of("不可與初始密碼相同"));

        String newHash = enroll || reset ? hasher.hash(newPassword) : null;
        AdminRescue.Prepared kit = enroll ? rescue.prepare(now) : null;
        String fresh = newToken();
        String freshHash = hash(fresh);
        RescueRow usedBackup = backupRow;
        String finalSecret = secret;
        long finalStep = step;
        int[] remaining = {-1};
        try {
            tx.executeWithoutResult(s -> {
            String username = account.username();
            if (enroll) {
                // 條件寫在 UPDATE 裡，同時完成綁定只有一個會成功；綁定完成後其他還在等的暫時登入狀態全部作廢
                if (!store.enroll(username, newHash, crypto.encrypt(finalSecret, totpAad(username)), TotpCrypto.KEY_VERSION, finalStep, now)) {
                    throw new AdminException(401, "INITIAL_PASSWORD_EXPIRED", "初始密碼已失效，請聯絡維運人員重新發放。");
                }
                store.deleteSessionsOf(username);
                rescue.save(username, kit);
            } else if (reset) {
                // 密碼重設碼與用到的備援碼到這裡才算用掉；同時有兩個流程走到這裡，只有一個成功
                if (!store.consumeRescue(username, new RescueRow("reset", 1, "", pending.rescueKitAt()), now)) throw resetInvalid();
                if (usedBackup != null && !store.consumeRescue(username, usedBackup, now)) throw new AdminException(401, "INVALID_CODE", "備援碼錯誤或已用過。");
                store.setPassword(username, newHash, now);
                if (!store.clearFailures(username, now)) throw AdminLockout.locked(store.lockedUntil(username));
                store.deleteSessionsOf(username);
            } else {
                if (usedBackup != null && !store.consumeRescue(username, usedBackup, now)) throw new AdminException(401, "INVALID_CODE", "備援碼錯誤或已用過。");
                if (!store.clearFailures(username, now)) throw AdminLockout.locked(store.lockedUntil(username));
                store.deleteSession(pending.tokenHash());
            }
            store.insertSession(freshHash, username, "active", null, ip, now);
            if (usedBackup != null) remaining[0] = store.rescueStatus(username).remainingBackup();
            String name = account.displayName();
            if (enroll) {
                store.insertAdminLog(username, name, AdminAction.MFA_ENROLL, null, null, "首次登入：綁定驗證器並設定新密碼，初始密碼作廢", ip, "ok");
                store.insertAdminLog(username, name, AdminAction.RESCUE_ISSUE, null, null,
                    "隨首次綁定驗證器產生：備援碼 " + AdminRescue.BACKUP_COUNT + " 組、密碼重設碼 1 組", ip, "ok");
            } else if (reset) {
                store.insertAdminLog(username, name, AdminAction.PASSWORD_RESET, null, null, "以密碼重設碼＋" + (usedBackup == null ? "驗證器" : "備援碼（剩餘 " + remaining[0] + " 組）")
                    + "設定新密碼並登入；重設碼已作廢，其他登入狀態已作廢", ip, "ok");
            } else if (usedBackup != null) {
                store.insertAdminLog(username, name, AdminAction.BACKUP_CODE_LOGIN, null, null, "登入管理後台（密碼＋備援碼），剩餘 " + remaining[0] + " 組備援碼", ip, "ok");
            } else {
                store.insertAdminLog(username, name, AdminAction.LOGIN, null, null, "登入成功", ip, "ok");
            }
            });
        } catch (AdminException lost) {
            // 同時有另一個流程先用掉同一組碼：交易已回滾，這次嘗試仍要留一筆紀錄（不是猜測，不計入鎖定）
            if (lost.code().equals("INVALID_CODE") || lost.code().equals("INVALID_RESET_CODE")) {
                store.insertAdminLog(account.username(), account.displayName(), action, null, null, "嘗試失敗：" + lost.getMessage(), ip, "failed");
            }
            throw lost;
        }
        return new Established(new Principal(account.username(), account.displayName(), freshHash, ip), fresh, kit == null ? null : kit.kit(),
            usedBackup == null ? null : remaining[0]);
    }

    /** 忘記密碼第一步：輸入密碼重設碼。對了就發一個暫時的登入狀態，下一步要第二道驗證與新密碼（走 {@link #verify}）。 */
    public String startPasswordReset(String username, String resetCode, String ip) {
        AccountRow account = findByInput(username);
        if (account == null) {
            lockout.checkPassword(resetCode, dummyHash);   // 帳號不存在也花一樣的時間
            store.insertAdminLog("（未知帳號）", "—", AdminAction.LOGIN_FAILED, null, null, "忘記密碼：密碼重設碼錯誤", ip, "failed");
            throw new AdminException(401, "INVALID_RESET_CODE", "密碼重設碼錯誤或已使用。");
        }
        lockout.rejectIfLocked(account, AdminAction.LOGIN_FAILED, ip);
        RescueRow row = rescue.findReset(account.username(), resetCode);
        if (row == null) {
            throw lockout.failure(account, AdminAction.LOGIN_FAILED, "忘記密碼：密碼重設碼錯誤", ip, null, null,
                new AdminException(401, "INVALID_RESET_CODE", "密碼重設碼錯誤或已使用。"));
        }
        lockout.requireStillUnlocked(account, AdminAction.LOGIN_FAILED, ip);
        String token = newToken();
        store.insertResetSession(hash(token), account.username(), ip, row.issuedAt(), clock.instant());
        return token;
    }

    /** 重新產生救援信封：密碼加目前的第二道驗證，舊的整套作廢。 */
    public AdminRescue.Kit regenerateRescueKit(Principal principal, String password, SecondFactor factor, AdminGate gate) {
        gate.requirePassword(principal, password, AdminAction.RESCUE_REGENERATE, null, null);
        String via = gate.requireSecondFactor(principal, factor, AdminAction.RESCUE_REGENERATE);
        Instant now = clock.instant();
        AdminRescue.Prepared kit = rescue.prepare(now);
        // 產生信封的慢雜湊期間帳號被鎖住：鎖定已把所有登入狀態作廢，不換信封
        lockout.requireStillUnlocked(requireAccount(principal.username()), AdminAction.RESCUE_REGENERATE, principal.ip());
        tx.executeWithoutResult(s -> {
            rescue.save(principal.username(), kit);
            store.insertAdminLog(principal.username(), principal.displayName(), AdminAction.RESCUE_REGENERATE, null, null,
                "備援碼 " + AdminRescue.BACKUP_COUNT + " 組與密碼重設碼已換新，舊信封全部作廢（密碼＋" + via + "再驗證）", principal.ip(), "ok");
        });
        return kit.kit();
    }

    public record MfaStart(String secret, String otpauth) {}

    /** 重新綁定驗證器（換手機）第一步：密碼加目前的第二道驗證通過，才給新密鑰；新密鑰暫存在這個登入狀態上，還沒生效。 */
    public MfaStart startMfaReset(Principal principal, String password, SecondFactor factor, AdminGate gate) {
        gate.requirePassword(principal, password, AdminAction.MFA_RESET, null, null);
        gate.requireSecondFactor(principal, factor, AdminAction.MFA_RESET);
        String secret = Totp.generateSecret();
        store.setPendingTotp(principal.tokenHash(), crypto.encrypt(secret, pendingAad(principal.username())), clock.instant());
        return new MfaStart(secret, Totp.otpauthUri(issuer, principal.username(), secret));
    }

    /**
     * 第二步：用新密鑰驗一次驗證碼才生效（開始後 5 分鐘內）；救援信封一併換新（備援碼對應驗證器），
     * 其他登入狀態作廢，目前這個換新權杖。
     */
    public Established finishMfaReset(Principal principal, String code) {
        SessionRow session = store.findSession(principal.tokenHash());
        AccountRow account = requireAccount(principal.username());
        if (session == null || session.pendingTotpEnc() == null || session.pendingAt() == null) {
            throw new AdminException(400, "INVALID_REQUEST", "尚未開始重新綁定驗證器，請從頭開始。");
        }
        Instant now = clock.instant();
        if (session.pendingAt().isBefore(now.minus(PENDING))) {
            store.clearPendingTotp(principal.tokenHash());
            throw new AdminException(400, "INVALID_REQUEST", "重新綁定驗證器已逾時，請從頭開始。");
        }
        lockout.rejectIfLocked(account, AdminAction.MFA_RESET, principal.ip());
        String secret = crypto.decrypt(session.pendingTotpEnc(), pendingAad(account.username()));
        long step = Totp.matchStep(secret, code, now.toEpochMilli());
        if (step < 0) {
            throw lockout.failure(account, AdminAction.MFA_RESET, "重新綁定驗證器失敗：新密鑰的驗證碼錯誤", principal.ip(), null, null,
                new AdminException(401, "INVALID_CODE", "驗證碼錯誤，請確認驗證器已掃描新的 QR Code。"));
        }
        lockout.requireStillUnlocked(account, AdminAction.MFA_RESET, principal.ip());
        AdminRescue.Prepared kit = rescue.prepare(now);
        String fresh = newToken();
        String freshHash = hash(fresh);
        tx.executeWithoutResult(s -> {
            if (!store.replaceTotp(account.username(), crypto.encrypt(secret, totpAad(account.username())), TotpCrypto.KEY_VERSION, step, now)) {
                // 產生救援信封的慢雜湊期間帳號被鎖住：鎖定已把所有登入狀態作廢，不能再發新的
                Instant lockedUntil = store.lockedUntil(account.username());
                if (lockedUntil != null && lockedUntil.isAfter(now)) throw AdminLockout.locked(lockedUntil);
                throw new AdminException(409, "INVALID_STATE", "帳號尚未綁定驗證器。");
            }
            store.deleteSessionsOf(account.username());
            store.insertSession(freshHash, account.username(), "active", null, principal.ip(), now);
            rescue.save(account.username(), kit);
            store.insertAdminLog(account.username(), account.displayName(), AdminAction.MFA_RESET, null, null, "重新綁定驗證器（密碼＋第二道驗證再驗證），其他登入狀態已作廢", principal.ip(), "ok");
            store.insertAdminLog(account.username(), account.displayName(), AdminAction.RESCUE_REGENERATE, null, null,
                "隨重新綁定驗證器換新：備援碼 " + AdminRescue.BACKUP_COUNT + " 組、密碼重設碼 1 組，舊信封全部作廢", principal.ip(), "ok");
        });
        return new Established(new Principal(account.username(), account.displayName(), freshHash, principal.ip()), fresh, kit.kit(), null);
    }

    public RescueStatus rescueStatus(String username) {
        return store.rescueStatus(username);
    }

    private boolean resetCodeStillCurrent(String username, SessionRow pending) {
        return pending.rescueKitAt() != null && store.unusedRescue(username, "reset").stream().anyMatch(r -> r.issuedAt().equals(pending.rescueKitAt()));
    }

    private static AdminException resetInvalid() {
        return new AdminException(401, "INVALID_RESET_CODE", "密碼重設碼已失效，請從「忘記密碼」重新開始。");
    }

    /** 已登入的工作階段：來源 IP 與登入時不同、或閒置超過 15 分鐘，就登出並留一筆紀錄；否則順便更新最後活動時間。 */
    public Principal authenticate(String token, String ip) {
        return authenticate(token, ip, true);
    }

    /** 背景定時讀取用（例如頁首的系統檢查）：照樣檢查登入與閒置，但不算一次活動，否則開著頁面就永遠不會閒置登出。 */
    public Principal authenticateWithoutActivity(String token, String ip) {
        return authenticate(token, ip, false);
    }

    private Principal authenticate(String token, String ip, boolean activity) {
        SessionRow s = token == null || token.isBlank() ? null : store.findSession(hash(token));
        if (s == null || !s.state().equals("active")) throw new AdminException(401, "UNAUTHENTICATED", "尚未登入或登入已失效，請重新登入。");
        Instant now = clock.instant();
        AccountRow account = requireAccount(s.username());
        // cookie 被偷到別的地方用時擋下：管理員本來就在固定的 IP 名單內，正常使用不會換 IP。
        // 同一個位址的不同寫法（IPv4 與 IPv4-mapped IPv6）算同一個；登入中途的暫時狀態只活 5 分鐘，不比對
        if (!IpRange.sameAddress(s.ip(), ip)) {
            store.deleteSession(s.tokenHash());
            store.insertAdminLog(account.username(), account.displayName(), AdminAction.LOGOUT, null, null, "來源 IP 與登入時（" + s.ip() + "）不同，自動登出", ip, "ok");
            throw new AdminException(401, "SESSION_IP_CHANGED", "連線的 IP 與登入時不同，已自動登出，請重新登入。");
        }
        if (s.lastSeenAt().isBefore(now.minus(IDLE))) {
            store.deleteSession(s.tokenHash());
            store.insertAdminLog(account.username(), account.displayName(), AdminAction.LOGOUT, null, null, "閒置超過 " + IDLE.toMinutes() + " 分鐘，自動登出", ip, "ok");
            throw new AdminException(401, "SESSION_EXPIRED", "閒置時間過長，已自動登出，請重新登入。");
        }
        if (activity) store.touchSession(s.tokenHash(), now, now.minus(TOUCH_EVERY));
        return new Principal(account.username(), account.displayName(), s.tokenHash(), ip);
    }

    public void logout(Principal principal) {
        store.deleteSession(principal.tokenHash());
        store.insertAdminLog(principal.username(), principal.displayName(), AdminAction.LOGOUT, null, null, "使用者登出", principal.ip(), "ok");
    }

    /** 改密碼：先驗目前的密碼（錯誤計入鎖定），新密碼不合規則回 400（不計入）。成功後其他登入狀態全部作廢，目前的換新權杖。 */
    public Established changePassword(Principal principal, String current, String next, AdminGate gate) {
        gate.requirePassword(principal, current, AdminAction.PASSWORD_CHANGE, null, null);
        List<String> problems = passwordProblems(next, current);
        if (!problems.isEmpty()) throw invalidPassword(problems);
        Instant now = clock.instant();
        String newHash = hasher.hash(next);
        String fresh = newToken();
        String freshHash = hash(fresh);
        tx.executeWithoutResult(s -> {
            // 算新密碼雜湊的期間帳號被鎖住：鎖定已把所有登入狀態作廢，不改密碼、不發新的
            if (!store.setPassword(principal.username(), newHash, now)) throw AdminLockout.locked(store.lockedUntil(principal.username()));
            store.deleteSessionsOf(principal.username());
            store.insertSession(freshHash, principal.username(), "active", null, principal.ip(), now);
            store.insertAdminLog(principal.username(), principal.displayName(), AdminAction.PASSWORD_CHANGE, null, null, "管理員變更自己的密碼，其他登入狀態已作廢", principal.ip(), "ok");
        });
        return new Established(new Principal(principal.username(), principal.displayName(), freshHash, principal.ip()), fresh, null, null);
    }

    /** 密碼規則：至少 12 碼、同時有英文字母與數字、不可與目前密碼相同（current 為 null 時不比對）。 */
    public static List<String> passwordProblems(String next, String current) {
        List<String> out = new ArrayList<>();
        if (next == null || next.length() < MIN_PASSWORD_LENGTH) out.add("至少 " + MIN_PASSWORD_LENGTH + " 碼");
        if (next == null || !next.matches(".*[A-Za-z].*") || !next.matches(".*\\d.*")) out.add("同時包含英文字母與數字");
        if (next != null && next.equals(current)) out.add("不可與目前密碼相同");
        return out;
    }

    private SessionRow pendingSession(String token) {
        SessionRow s = token == null || token.isBlank() ? null : store.findSession(hash(token));
        if (s == null || s.state().equals("active")) throw new AdminException(401, "UNAUTHENTICATED", "登入已逾時，請從密碼那一步重新開始。");
        if (s.createdAt().isBefore(clock.instant().minus(PENDING))) {
            store.deleteSession(s.tokenHash());
            throw new AdminException(401, "UNAUTHENTICATED", "登入已逾時，請從密碼那一步重新開始。");
        }
        return s;
    }

    /** 還沒登入的人填的帳號；沒填、含 NUL 字元（PostgreSQL 的文字參數不收，查了會變成 500）都當成不存在的帳號。 */
    private AccountRow findByInput(String username) {
        return username == null || username.indexOf('\0') >= 0 ? null : store.findAccount(username.strip());
    }

    private AccountRow requireAccount(String username) {
        AccountRow a = store.findAccount(username);
        if (a == null) throw new AdminException(401, "UNAUTHENTICATED", "尚未登入或登入已失效，請重新登入。");
        return a;
    }

    private static AdminException invalidCredentials() {
        return new AdminException(401, "INVALID_CREDENTIALS", "帳號或密碼錯誤。");
    }

    private static AdminException invalidPassword(List<String> problems) {
        return new AdminException(400, "INVALID_PASSWORD", "新密碼不符合規則：" + String.join("、", problems));
    }

    static String pendingAad(String username) {
        return "pending:" + username;
    }

    static String totpAad(String username) {
        return "totp:" + username;
    }

    static String newToken() {
        byte[] b = new byte[32];
        RANDOM.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    static String hash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
