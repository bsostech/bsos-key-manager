package tw.bsos.hsmsigning.web;

import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.util.DisconnectedClientHelper;

import jakarta.servlet.http.HttpServletRequest;

/**
 * 控制器自己沒接住的錯誤，一律回和後台、客戶 API 相同的錯誤格式（{@code {"error":{"code","message"},"requestId"}}）。
 * Spring 自己判斷的 4xx（路徑不存在、方法不對、參數型別不對）照原本的狀態碼；其餘都是 500，訊息固定，細節只進日誌。
 */
@RestControllerAdvice
class ErrorAdvice {
    private static final Logger LOG = LoggerFactory.getLogger(ErrorAdvice.class);

    @ExceptionHandler(Exception.class)
    ResponseEntity<Map<String, Object>> handle(Exception e, HttpServletRequest req) {
        // 客戶端中途斷線（例如下載 CSV 到一半關掉）不是錯誤，連線也寫不回去了
        if (DisconnectedClientHelper.isClientDisconnectedException(e)) return null;
        String requestId = RequestIds.of(req);
        int status = e instanceof ErrorResponse r ? r.getStatusCode().value() : 500;
        if (status >= 500) {
            LOG.error("未預期的錯誤 requestId={}", requestId, e);
            return body(500, "INTERNAL_ERROR", "系統內部錯誤", requestId);
        }
        return switch (status) {
            case 404 -> body(404, "NOT_FOUND", "找不到這個路徑", requestId);
            case 405 -> body(405, "METHOD_NOT_ALLOWED", "這個路徑不支援這個方法", requestId);
            default -> body(status, "INVALID_REQUEST", "請求格式不正確", requestId);
        };
    }

    private static ResponseEntity<Map<String, Object>> body(int status, String code, String message, String requestId) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore())
            .body(Map.of("error", Map.of("code", code, "message", message), "requestId", requestId));
    }
}
