package tw.bsos.hsmsigning.admin;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import jakarta.servlet.http.HttpServletRequest;
import tw.bsos.hsmsigning.health.SystemHealth;
import tw.bsos.hsmsigning.mail.MailDeliveryHealth;

/**
 * 後台頁首的系統檢查提示列：已登入就能讀，回最近一次每日系統檢查的結果（記憶體裡的，不觸發檢查）、不寫操作紀錄；前端每 10 分鐘讀一次，不算管理員的活動。
 * 另附通知信寄送狀態（mailDelivery，寄信功能關閉時是 null），跟每日系統檢查分開、不影響 status，見 {@link MailDeliveryHealth}。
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
        body.put("items", r.items().stream().map(AdminSystemHealthController::item).toList());
        body.put("mailDelivery", mailDelivery.read());
        return ok(body, null);
    }

    /** 一項：key、name、level，再接這一項另外的欄位（到期日、用量、時間偏差或說明）。 */
    private static Map<String, Object> item(SystemHealth.Item i) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key", i.key());
        m.put("name", i.name());
        m.put("level", i.level().code());
        m.putAll(i.fields());
        return m;
    }
}
