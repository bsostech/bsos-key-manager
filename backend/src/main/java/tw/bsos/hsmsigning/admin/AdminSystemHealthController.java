package tw.bsos.hsmsigning.admin;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import jakarta.servlet.http.HttpServletRequest;
import tw.bsos.hsmsigning.mail.MailDeliveryHealth;
import tw.bsos.hsmsigning.mail.SystemHealth;

/**
 * 後台頁首的系統檢查提示列：已登入就能讀，只讀主機的結果檔、不寫操作紀錄；前端每 10 分鐘讀一次，不算管理員的活動。
 * 另附通知信寄送狀態（mailDelivery，寄信功能關閉時是 null），跟主機的結果分開、不影響 status，見 {@link MailDeliveryHealth}。
 */
@RestController
public class AdminSystemHealthController extends AdminControllerBase {
    private final AdminAuthService auth;
    private final SystemHealth health;
    private final MailDeliveryHealth mailDelivery;

    AdminSystemHealthController(AdminAuthService auth, SystemHealth health, MailDeliveryHealth mailDelivery) {
        this.auth = auth;
        this.health = health;
        this.mailDelivery = mailDelivery;
    }

    @GetMapping("/admin/system-health")
    ResponseEntity<Map<String, Object>> get(HttpServletRequest req) {
        auth.authenticateWithoutActivity(token(req), ip(req));
        SystemHealth.Result r = health.read();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", r.status());
        body.put("checkedAt", r.checkedAt() == null ? null : r.checkedAt().toString());
        body.put("items", r.items().stream().map(SystemHealth.Item::fields).toList());
        if (!r.readable()) body.put("message", "無法讀取系統檢查結果");
        body.put("mailDelivery", mailDelivery.read());
        return ok(body, null);
    }
}
