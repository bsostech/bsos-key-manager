package tw.bsos.hsmsigning.admin;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import jakarta.servlet.http.HttpServletRequest;
import tw.bsos.hsmsigning.admin.AdminAuthService.Established;
import tw.bsos.hsmsigning.admin.AdminGate.SecondFactor;
import tw.bsos.hsmsigning.admin.AdminAuthService.LoginStep;
import tw.bsos.hsmsigning.admin.AdminAuthService.Principal;

/**
 * 後台登入相關的 API（/admin/...）。登入狀態在 HttpOnly、SameSite=Strict 的 cookie；
 * 會改變狀態的請求（POST、PUT、PATCH）一律要帶 X-Custody-Admin 標頭，且有 Origin 時必須與本站相同（擋跨站請求）。
 */
@RestController
public class AdminApiController extends AdminControllerBase {

    record LoginBody(String username, String password) {}

    record VerifyBody(String code, String backupCode, String newPassword) {}

    record ResetBody(String username, String resetCode) {}

    record SensitiveBody(String password, String code, String backupCode) {}

    record CodeBody(String code) {}

    record PasswordBody(String current, String next) {}

    private final AdminAuthService auth;
    private final AdminGate gate;

    AdminApiController(AdminAuthService auth, AdminGate gate) {
        this.auth = auth;
        this.gate = gate;
    }

    @PostMapping("/admin/login")
    ResponseEntity<Map<String, Object>> login(HttpServletRequest req, @RequestBody(required = false) LoginBody body) {
        guard(req);
        if (body == null) throw new AdminException(400, "INVALID_REQUEST", "缺少帳號與密碼");
        LoginStep step = auth.login(body.username(), body.password(), ip(req));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("next", step.next());
        if (step.secret() != null) {
            out.put("secret", step.secret());
            out.put("otpauth", step.otpauth());
        }
        return ok(out, cookie(step.token()));
    }

    @PostMapping("/admin/login/verify")
    ResponseEntity<Map<String, Object>> verify(HttpServletRequest req, @RequestBody(required = false) VerifyBody body) {
        guard(req);
        if (body == null) throw new AdminException(400, "INVALID_REQUEST", "缺少驗證碼");
        Established e = auth.verify(token(req), new SecondFactor(body.code(), body.backupCode()), body.newPassword(), ip(req));
        Map<String, Object> out = principalBody(e.principal());
        if (e.rescueKit() != null) out.put("rescueKit", kitBody(e.rescueKit()));
        if (e.remainingBackup() != null) {
            out.put("usedBackupCode", true);
            out.put("remainingBackup", e.remainingBackup());
        }
        return ok(out, cookie(e.token()));
    }

    /** 忘記密碼第一步：輸入密碼重設碼。下一步走 /admin/login/verify，帶第二道驗證與新密碼。 */
    @PostMapping("/admin/password-reset")
    ResponseEntity<Map<String, Object>> passwordReset(HttpServletRequest req, @RequestBody(required = false) ResetBody body) {
        guard(req);
        if (body == null) throw new AdminException(400, "INVALID_REQUEST", "缺少帳號與密碼重設碼");
        String token = auth.startPasswordReset(body.username(), body.resetCode(), ip(req));
        return ok(Map.of("next", "verify"), cookie(token));
    }

    @GetMapping("/admin/rescue")
    ResponseEntity<Map<String, Object>> rescue(HttpServletRequest req) {
        Principal p = auth.authenticate(token(req), ip(req));
        return ok(rescueBody(auth.rescueStatus(p.username())), null);
    }

    @PostMapping("/admin/rescue/regenerate")
    ResponseEntity<Map<String, Object>> regenerate(HttpServletRequest req, @RequestBody(required = false) SensitiveBody body) {
        guard(req);
        Principal p = auth.authenticate(token(req), ip(req));
        if (body == null) throw new AdminException(400, "INVALID_REQUEST", "缺少密碼與第二道驗證");
        AdminRescue.Kit kit = auth.regenerateRescueKit(p, body.password(), new SecondFactor(body.code(), body.backupCode()), gate);
        return ok(Map.of("rescueKit", kitBody(kit)), null);
    }

    @PostMapping("/admin/mfa/start")
    ResponseEntity<Map<String, Object>> mfaStart(HttpServletRequest req, @RequestBody(required = false) SensitiveBody body) {
        guard(req);
        Principal p = auth.authenticate(token(req), ip(req));
        if (body == null) throw new AdminException(400, "INVALID_REQUEST", "缺少密碼與第二道驗證");
        AdminAuthService.MfaStart start = auth.startMfaReset(p, body.password(), new SecondFactor(body.code(), body.backupCode()), gate);
        return ok(Map.of("secret", start.secret(), "otpauth", start.otpauth()), null);
    }

    @PostMapping("/admin/mfa/finish")
    ResponseEntity<Map<String, Object>> mfaFinish(HttpServletRequest req, @RequestBody(required = false) CodeBody body) {
        guard(req);
        Principal p = auth.authenticate(token(req), ip(req));
        if (body == null) throw new AdminException(400, "INVALID_REQUEST", "缺少驗證碼");
        Established e = auth.finishMfaReset(p, body.code());
        return ok(Map.of("rescueKit", kitBody(e.rescueKit())), cookie(e.token()));
    }

    @GetMapping("/admin/session")
    ResponseEntity<Map<String, Object>> session(HttpServletRequest req) {
        Principal p = auth.authenticate(token(req), ip(req));
        Map<String, Object> out = principalBody(p);
        out.put("idleTimeoutMinutes", AdminAuthService.IDLE.toMinutes());
        out.put("rescue", rescueBody(auth.rescueStatus(p.username())));
        return ok(out, null);
    }

    @PostMapping("/admin/logout")
    ResponseEntity<Map<String, Object>> logout(HttpServletRequest req) {
        guard(req);
        auth.logout(auth.authenticate(token(req), ip(req)));
        return ok(Map.of("ok", true), clearCookie());
    }

    @PostMapping("/admin/password")
    ResponseEntity<Map<String, Object>> password(HttpServletRequest req, @RequestBody(required = false) PasswordBody body) {
        guard(req);
        Principal p = auth.authenticate(token(req), ip(req));
        if (body == null) throw new AdminException(400, "INVALID_REQUEST", "缺少目前密碼與新密碼");
        Established e = auth.changePassword(p, body.current(), body.next(), gate);
        return ok(Map.of("ok", true), cookie(e.token()));
    }

    private static Map<String, Object> kitBody(AdminRescue.Kit kit) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("backupCodes", kit.backupCodes());
        out.put("resetCode", kit.resetCode());
        out.put("issuedAt", kit.issuedAt().toString());
        return out;
    }

    /** 信封的現況，給後台提醒用：用掉任何一組就建議重新產生。 */
    private static Map<String, Object> rescueBody(AdminStore.RescueStatus st) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("issued", st.issued());
        out.put("issuedAt", st.issuedAt() == null ? null : st.issuedAt().toString());
        out.put("remainingBackup", st.remainingBackup());
        out.put("resetAvailable", st.resetAvailable());
        out.put("regenerateAdvised", st.issued() && (st.remainingBackup() < AdminRescue.BACKUP_COUNT || !st.resetAvailable()));
        return out;
    }

    private static Map<String, Object> principalBody(Principal p) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("username", p.username());
        out.put("displayName", p.displayName());
        return out;
    }

}
