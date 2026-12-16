package tw.bsos.hsmsigning.admin;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import jakarta.servlet.http.HttpServletRequest;
import tw.bsos.hsmsigning.admin.AdminAuthService.Principal;
import tw.bsos.hsmsigning.admin.MailTemplateService.Patch;
import tw.bsos.hsmsigning.mail.SmtpSettings;

/**
 * 後台「郵件通知管理」API（/admin/mail-notifications、/admin/mail-deliveries）。查詢只要已登入；修改與寄測試信要帶 X-Custody-Admin 標頭，
 * 修改（含還原預設）另外要在本文帶 password 再驗一次密碼。
 * 清單附 sendingEnabled（寄信功能是否開啟）與 smtp（目前生效的寄信設定摘要、最近一次寄出與失敗；關閉時是 null）。
 */
@RestController
public class AdminMailController extends AdminControllerBase {
    record PatchBody(String password, String subject, String body, Boolean enabled, Boolean toInstitutionContact, List<String> recipients) {}

    record TestBody(String email) {}

    record RestoreBody(String password) {}

    private final AdminAuthService auth;
    private final MailTemplateService templates;
    private final MailDeliveryAdminService deliveries;
    private final SmtpSettings smtp;

    AdminMailController(AdminAuthService auth, MailTemplateService templates, MailDeliveryAdminService deliveries, SmtpSettings smtp) {
        this.auth = auth;
        this.templates = templates;
        this.deliveries = deliveries;
        this.smtp = smtp;
    }

    @GetMapping("/admin/mail-notifications")
    ResponseEntity<Map<String, Object>> list(HttpServletRequest req) {
        auth.authenticate(token(req), ip(req));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("data", templates.list());
        body.put("sendingEnabled", smtp.enabled());
        body.put("smtp", deliveries.smtpStatus());
        return ok(body, null);
    }

    @GetMapping("/admin/mail-deliveries")
    ResponseEntity<Map<String, Object>> deliveries(HttpServletRequest req, @RequestParam Map<String, String> query) {
        auth.authenticate(token(req), ip(req));
        return ok(deliveries.list(query), null);
    }

    @PostMapping("/admin/mail-notifications/test")
    ResponseEntity<Map<String, Object>> sendTest(HttpServletRequest req, @RequestBody(required = false) TestBody body) {
        return ok(deliveries.sendTest(writer(req), body == null ? null : body.email()), null);
    }

    @PatchMapping("/admin/mail-notifications/{id}")
    ResponseEntity<Map<String, Object>> update(HttpServletRequest req, @PathVariable String id, @RequestBody(required = false) PatchBody body) {
        Principal p = writer(req);
        return ok(templates.update(p, id, body == null ? null : body.password(), body == null ? null : new Patch(body.subject(), body.body(), body.enabled(), body.toInstitutionContact(), body.recipients())), null);
    }

    @PostMapping("/admin/mail-notifications/{id}/restore-default")
    ResponseEntity<Map<String, Object>> restoreDefault(HttpServletRequest req, @PathVariable String id, @RequestBody(required = false) RestoreBody body) {
        return ok(templates.restoreDefault(writer(req), id, body == null ? null : body.password()), null);
    }

    private Principal writer(HttpServletRequest req) {
        guard(req);
        return auth.authenticate(token(req), ip(req));
    }
}
