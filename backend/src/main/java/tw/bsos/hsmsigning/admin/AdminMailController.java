package tw.bsos.hsmsigning.admin;

import java.util.List;
import java.util.Map;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import jakarta.servlet.http.HttpServletRequest;
import tw.bsos.hsmsigning.admin.AdminAuthService.Principal;
import tw.bsos.hsmsigning.admin.MailTemplateService.Patch;

/** 後台「郵件通知管理」API（/admin/mail-notifications）。查詢只要已登入；修改要帶 X-Custody-Admin 標頭。 */
@RestController
public class AdminMailController extends AdminControllerBase {
    record PatchBody(String subject, String body, Boolean enabled, Boolean toInstitutionContact, List<String> recipients) {}

    private final AdminAuthService auth;
    private final MailTemplateService templates;

    AdminMailController(AdminAuthService auth, MailTemplateService templates) {
        this.auth = auth;
        this.templates = templates;
    }

    @GetMapping("/admin/mail-notifications")
    ResponseEntity<Map<String, Object>> list(HttpServletRequest req) {
        auth.authenticate(token(req), ip(req));
        return ok(Map.of("data", templates.list()), null);
    }

    @PatchMapping("/admin/mail-notifications/{id}")
    ResponseEntity<Map<String, Object>> update(HttpServletRequest req, @PathVariable String id, @RequestBody(required = false) PatchBody body) {
        Principal p = writer(req);
        return ok(templates.update(p, id, body == null ? null : new Patch(body.subject(), body.body(), body.enabled(), body.toInstitutionContact(), body.recipients())), null);
    }

    @PostMapping("/admin/mail-notifications/{id}/restore-default")
    ResponseEntity<Map<String, Object>> restoreDefault(HttpServletRequest req, @PathVariable String id) {
        return ok(templates.restoreDefault(writer(req), id), null);
    }

    private Principal writer(HttpServletRequest req) {
        guard(req);
        return auth.authenticate(token(req), ip(req));
    }
}
