package tw.bsos.hsmsigning.admin;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import jakarta.servlet.http.HttpServletRequest;
import tools.jackson.databind.JsonNode;
import tw.bsos.hsmsigning.admin.AdminAuthService.Principal;
import tw.bsos.hsmsigning.admin.InstitutionAdminService.Cert;
import tw.bsos.hsmsigning.admin.InstitutionAdminService.NewInstitution;
import tw.bsos.hsmsigning.admin.InstitutionAdminService.Profile;

/**
 * 後台「客戶管理」API（/admin/institutions/...）。都要已登入；高風險的動作在請求本文帶 password 再驗一次。
 */
@RestController
public class AdminInstitutionController extends AdminControllerBase {
    record CertBody(String fingerprint, String expiresAt, String subject) {
        Cert toCert() {
            return new Cert(fingerprint, expiresAt, subject);
        }
    }

    /** password 只在聯絡 Email 有變時需要。 */
    record ProfileBody(String password, String name, String taxId, String contactName, String contactEmail, String contactPhone, String note) {
        Profile toProfile() {
            return new Profile(name, taxId, contactName, contactEmail, contactPhone, note);
        }
    }

    record CreateBody(String name, String taxId, String contactName, String contactEmail, String contactPhone, String note, List<String> ipAllowlist, CertBody clientCert) {}

    record CertChangeBody(String password, String fingerprint, String expiresAt, String subject) {}

    record AddressBody(String password, String reason, Boolean assetsMigrated) {}

    record PasswordBody(String password) {}

    record AllowlistBody(String password, List<String> ips) {}

    record SuspendBody(String password, String reason) {}

    record ResumeBody(String password, Boolean reissue) {}

    record SignLockKeyBody(String password, String lockAddress, String note, String challenge, String signature) {}

    /** required 收原始 JSON 值，型別不對時回 INVALID_REQUEST（不是 INVALID_JSON）。 */
    record SignLockBody(String password, JsonNode required) {}

    private final AdminAuthService auth;
    private final InstitutionAdminService service;
    private final SignLockAdminService signLocks;

    AdminInstitutionController(AdminAuthService auth, InstitutionAdminService service, SignLockAdminService signLocks) {
        this.auth = auth;
        this.service = service;
        this.signLocks = signLocks;
    }

    @GetMapping("/admin/institutions")
    ResponseEntity<Map<String, Object>> list(HttpServletRequest req) {
        listReader(req);
        return ok(Map.of("data", service.list()), null);
    }

    /** 一次取多家的詳情：ids 以逗號分隔，最多 {@link InstitutionAdminService#MAX_BATCH} 家；只讀，不寫操作紀錄。 */
    @GetMapping("/admin/institutions/details")
    ResponseEntity<Map<String, Object>> details(HttpServletRequest req, @RequestParam(required = false) String ids) {
        listReader(req);
        List<String> list = ids == null ? List.of()
            : Arrays.stream(ids.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
        return ok(Map.of("data", service.details(list)), null);
    }

    @GetMapping("/admin/institutions/{id}")
    ResponseEntity<Map<String, Object>> detail(HttpServletRequest req, @PathVariable String id) {
        login(req);
        return ok(service.detail(id), null);
    }

    @PostMapping("/admin/institutions")
    ResponseEntity<Map<String, Object>> create(HttpServletRequest req, @RequestBody(required = false) CreateBody body) {
        Principal p = writer(req);
        if (body == null) throw missing();
        Profile profile = new Profile(body.name(), body.taxId(), body.contactName(), body.contactEmail(), body.contactPhone(), body.note());
        return ok(service.create(p, new NewInstitution(profile, body.ipAllowlist(), body.clientCert() == null ? null : body.clientCert().toCert())), null);
    }

    @PatchMapping("/admin/institutions/{id}")
    ResponseEntity<Map<String, Object>> update(HttpServletRequest req, @PathVariable String id, @RequestBody(required = false) ProfileBody body) {
        Principal p = writer(req);
        if (body == null) throw missing();
        return ok(service.update(p, id, body.password(), body.toProfile()), null);
    }

    @PostMapping("/admin/institutions/{id}/client-cert")
    ResponseEntity<Map<String, Object>> replaceCert(HttpServletRequest req, @PathVariable String id, @RequestBody(required = false) CertChangeBody body) {
        Principal p = writer(req);
        if (body == null) throw missing();
        return ok(service.replaceCert(p, id, body.password(), new Cert(body.fingerprint(), body.expiresAt(), body.subject())), null);
    }

    /** 已結束的變更（生效、取消、失敗），結束時間新的在前；只讀，不寫操作紀錄。 */
    @GetMapping("/admin/institutions/{id}/ended-changes")
    ResponseEntity<Map<String, Object>> endedChanges(HttpServletRequest req, @PathVariable String id) {
        login(req);
        return ok(Map.of("data", service.endedChanges(id)), null);
    }

    /** 取消冷卻期內、還沒生效的變更（換憑證、重發啟用碼、關閉簽核鎖、移除簽核鎖位址）。 */
    @PostMapping("/admin/institutions/{id}/pending-changes/{changeId}/cancel")
    ResponseEntity<Map<String, Object>> cancelPendingChange(HttpServletRequest req, @PathVariable String id, @PathVariable String changeId, @RequestBody(required = false) PasswordBody body) {
        Principal p = writer(req);
        if (body == null) throw missing();
        return ok(service.cancelPendingChange(p, id, changeId, body.password()), null);
    }

    @PostMapping("/admin/institutions/{id}/address")
    ResponseEntity<Map<String, Object>> changeAddress(HttpServletRequest req, @PathVariable String id, @RequestBody(required = false) AddressBody body) {
        Principal p = writer(req);
        if (body == null) throw missing();
        return ok(service.changeAddress(p, id, body.password(), body.reason(), body.assetsMigrated()), null);
    }

    @PostMapping("/admin/institutions/{id}/activation-code")
    ResponseEntity<Map<String, Object>> regenerateActivation(HttpServletRequest req, @PathVariable String id, @RequestBody(required = false) PasswordBody body) {
        Principal p = writer(req);
        if (body == null) throw missing();
        return ok(service.regenerateActivation(p, id, body.password()), null);
    }

    @PutMapping("/admin/institutions/{id}/ip-allowlist")
    ResponseEntity<Map<String, Object>> updateAllowlist(HttpServletRequest req, @PathVariable String id, @RequestBody(required = false) AllowlistBody body) {
        Principal p = writer(req);
        if (body == null) throw missing();
        return ok(service.updateAllowlist(p, id, body.password(), body.ips()), null);
    }

    @PostMapping("/admin/institutions/{id}/api-keys/{keyId}/revoke")
    ResponseEntity<Map<String, Object>> revokeKey(HttpServletRequest req, @PathVariable String id, @PathVariable String keyId, @RequestBody(required = false) PasswordBody body) {
        Principal p = writer(req);
        if (body == null) throw missing();
        return ok(service.revokeKey(p, id, keyId, body.password()), null);
    }

    @PostMapping("/admin/institutions/{id}/suspend")
    ResponseEntity<Map<String, Object>> suspend(HttpServletRequest req, @PathVariable String id, @RequestBody(required = false) SuspendBody body) {
        Principal p = writer(req);
        if (body == null) throw missing();
        return ok(service.suspend(p, id, body.password(), body.reason()), null);
    }

    @PostMapping("/admin/institutions/{id}/resume")
    ResponseEntity<Map<String, Object>> resume(HttpServletRequest req, @PathVariable String id, @RequestBody(required = false) ResumeBody body) {
        Principal p = writer(req);
        if (body == null) throw missing();
        return ok(service.resume(p, id, body.password(), body.reissue()), null);
    }

    @PostMapping("/admin/institutions/{id}/sign-lock/keys")
    ResponseEntity<Map<String, Object>> addSignLockKey(HttpServletRequest req, @PathVariable String id, @RequestBody(required = false) SignLockKeyBody body) {
        Principal p = writer(req);
        if (body == null) throw missing();
        return ok(signLocks.addKey(p, id, body.password(), body.lockAddress(), body.note(), body.challenge(), body.signature()), null);
    }

    @PostMapping("/admin/institutions/{id}/sign-lock/keys/{keyId}/remove")
    ResponseEntity<Map<String, Object>> removeSignLockKey(HttpServletRequest req, @PathVariable String id, @PathVariable String keyId, @RequestBody(required = false) PasswordBody body) {
        Principal p = writer(req);
        if (body == null) throw missing();
        return ok(signLocks.removeKey(p, id, keyId, body.password()), null);
    }

    @PutMapping("/admin/institutions/{id}/sign-lock")
    ResponseEntity<Map<String, Object>> updateSignLock(HttpServletRequest req, @PathVariable String id, @RequestBody(required = false) SignLockBody body) {
        Principal p = writer(req);
        if (body == null) throw missing();
        return ok(signLocks.update(p, id, body.password(), body.required()), null);
    }

    private Principal login(HttpServletRequest req) {
        return auth.authenticate(token(req), ip(req));
    }

    /** 客戶列表的兩支讀取：後台停在客戶管理時每 60 秒背景重抓，{@link #background} 的讀取不算一次活動。 */
    private Principal listReader(HttpServletRequest req) {
        return background(req) ? auth.authenticateWithoutActivity(token(req), ip(req)) : login(req);
    }

    /** 會改變資料的請求：擋跨站，再確認已登入。 */
    private Principal writer(HttpServletRequest req) {
        guard(req);
        return login(req);
    }

    private static AdminException missing() {
        return new AdminException(400, "INVALID_REQUEST", "缺少請求本文。");
    }
}
