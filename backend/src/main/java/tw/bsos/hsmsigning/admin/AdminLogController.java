package tw.bsos.hsmsigning.admin;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import jakarta.servlet.http.HttpServletRequest;
import tw.bsos.hsmsigning.admin.AdminAuthService.Principal;
import tw.bsos.hsmsigning.admin.LogQueryService.Export;
import tw.bsos.hsmsigning.api.ClientErrorCodes;

/**
 * 後台查紀錄與匯出 CSV（/admin/call-logs、/admin/admin-logs，以及通知信寄送紀錄的匯出 /admin/mail-deliveries/export）。查詢只要已登入；
 * 匯出會寫一筆操作紀錄，所以是 POST，要帶 X-Custody-Admin 標頭。
 */
@RestController
public class AdminLogController extends AdminControllerBase {
    record ExportBody(String keyword, String institutionId, String endpoint, String result, String errorCode, String action, String from, String to) {
        Map<String, String> toMap() {
            Map<String, String> m = new LinkedHashMap<>();
            m.put("keyword", keyword);
            m.put("institutionId", institutionId);
            m.put("endpoint", endpoint);
            m.put("result", result);
            m.put("errorCode", errorCode);
            m.put("action", action);
            m.put("from", from);
            m.put("to", to);
            return m;
        }
    }

    record DeliveryExportBody(String type, String status, String from, String to) {
        Map<String, String> toMap() {
            Map<String, String> m = new LinkedHashMap<>();
            m.put("type", type);
            m.put("status", status);
            m.put("from", from);
            m.put("to", to);
            return m;
        }
    }

    private final AdminAuthService auth;
    private final LogQueryService logs;
    private final MailDeliveryAdminService deliveries;

    AdminLogController(AdminAuthService auth, LogQueryService logs, MailDeliveryAdminService deliveries) {
        this.auth = auth;
        this.logs = logs;
        this.deliveries = deliveries;
    }

    @GetMapping("/admin/call-logs")
    ResponseEntity<Map<String, Object>> callLogs(HttpServletRequest req, @RequestParam Map<String, String> query) {
        login(req);
        return ok(logs.callLogs(query), null);
    }

    /** 呼叫紀錄的錯誤碼下拉選單（完全相同比對，有索引）。 */
    @GetMapping("/admin/call-logs/error-codes")
    ResponseEntity<Map<String, Object>> errorCodes(HttpServletRequest req) {
        login(req);
        return ok(Map.of("data", ClientErrorCodes.ALL), null);
    }

    @GetMapping("/admin/call-logs/{requestId}")
    ResponseEntity<Map<String, Object>> callLog(HttpServletRequest req, @PathVariable String requestId) {
        login(req);
        return ok(logs.callLog(requestId), null);
    }

    @GetMapping("/admin/admin-logs")
    ResponseEntity<Map<String, Object>> adminLogs(HttpServletRequest req, @RequestParam Map<String, String> query) {
        login(req);
        return ok(logs.adminLogs(query), null);
    }

    @PostMapping("/admin/call-logs/export")
    ResponseEntity<byte[]> exportCallLogs(HttpServletRequest req, @RequestBody(required = false) ExportBody body) {
        Principal p = writer(req);
        return csv(logs.exportCallLogs(p, body == null ? Map.of() : body.toMap()));
    }

    @PostMapping("/admin/admin-logs/export")
    ResponseEntity<byte[]> exportAdminLogs(HttpServletRequest req, @RequestBody(required = false) ExportBody body) {
        Principal p = writer(req);
        return csv(logs.exportAdminLogs(p, body == null ? Map.of() : body.toMap()));
    }

    @PostMapping("/admin/mail-deliveries/export")
    ResponseEntity<byte[]> exportMailDeliveries(HttpServletRequest req, @RequestBody(required = false) DeliveryExportBody body) {
        Principal p = writer(req);
        return csv(deliveries.export(p, body == null ? Map.of() : body.toMap()));
    }

    private static ResponseEntity<byte[]> csv(Export e) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .contentType(new MediaType("text", "csv", java.nio.charset.StandardCharsets.UTF_8))
            .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(e.filename()).build().toString())
            .body(e.content());
    }

    private Principal login(HttpServletRequest req) {
        return auth.authenticate(token(req), ip(req));
    }

    private Principal writer(HttpServletRequest req) {
        guard(req);
        return login(req);
    }
}
