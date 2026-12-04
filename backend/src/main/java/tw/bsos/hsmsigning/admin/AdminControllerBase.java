package tw.bsos.hsmsigning.admin;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import tw.bsos.hsmsigning.api.GatewayTrust;
import tw.bsos.hsmsigning.web.RequestIds;

/** 所有後台 API 共用：登入狀態的 cookie、擋跨站請求、錯誤格式。各後台控制器繼承它。 */
abstract class AdminControllerBase {
    static final String COOKIE = "custody_admin";
    static final String CSRF_HEADER = "X-Custody-Admin";
    static final String BACKGROUND_HEADER = "X-Custody-Background";

    @Value("${custody.admin.cookie-secure:true}")
    private boolean cookieSecure;

    @Autowired
    private GatewayTrust gateway;

    /** 管理員的來源 IP：經閘道時取閘道轉交的位址（規則同客戶 API），否則是連線本身的來源。 */
    String ip(HttpServletRequest req) {
        return gateway.resolve(req).clientIp();
    }

    @ExceptionHandler(AdminException.class)
    ResponseEntity<Map<String, Object>> handle(AdminException e, HttpServletRequest req) {
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("code", e.code());
        err.put("message", e.getMessage());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", err);
        body.put("requestId", RequestIds.of(req));
        if (e.lockedUntil() != null) body.put("lockedUntil", e.lockedUntil().toString());
        ResponseEntity.BodyBuilder b = ResponseEntity.status(e.status()).cacheControl(CacheControl.noStore());
        if (e.retryAfter() != null) b.header(HttpHeaders.RETRY_AFTER, String.valueOf(e.retryAfter()));
        // 登入狀態失效時不清瀏覽器上的 cookie：這個回應可能是上一次登入留在路上的請求晚到，瀏覽器這時拿的已經是新登入的 cookie（同名），
        // 清了就把新的登入登出。失效的 cookie 留著沒有作用，下次登入會換掉；只有登出才清
        return b.body(body);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<Map<String, Object>> unreadable(HttpServletRequest req) {
        return handle(new AdminException(400, "INVALID_JSON", "請求本文不是合法 JSON"), req);
    }

    /** 擋跨站請求：要有固定的自訂標頭；有 Origin 時主機必須與本站相同。 */
    static void guard(HttpServletRequest req) {
        if (!"1".equals(req.getHeader(CSRF_HEADER))) throw new AdminException(403, "CSRF_REJECTED", "請求缺少必要的標頭。");
        String origin = req.getHeader(HttpHeaders.ORIGIN);
        if (origin != null) {
            String authority;
            try {
                authority = URI.create(origin).getAuthority();
            } catch (IllegalArgumentException e) {
                authority = null;
            }
            if (authority == null || !authority.equalsIgnoreCase(req.getHeader(HttpHeaders.HOST))) throw new AdminException(403, "CSRF_REJECTED", "請求來源與本站不符。");
        }
    }

    /**
     * 前端定時的背景讀取：GET 帶 {@code X-Custody-Background: 1}。認這個標頭的讀取照樣檢查登入、來源 IP 與閒置，只是不算一次活動，
     * 開著的頁面才會閒置登出；其他方法帶了也照樣算活動。標頭只會讓登入狀態更早失效，不需要另外授權。
     */
    static boolean background(HttpServletRequest req) {
        return HttpMethod.GET.matches(req.getMethod()) && "1".equals(req.getHeader(BACKGROUND_HEADER));
    }

    static String token(HttpServletRequest req) {
        if (req.getCookies() == null) return null;
        for (Cookie c : req.getCookies()) if (c.getName().equals(COOKIE)) return c.getValue();
        return null;
    }

    ResponseCookie cookie(String token) {
        return ResponseCookie.from(COOKIE, token).httpOnly(true).secure(cookieSecure).sameSite("Strict").path("/admin").build();
    }

    /** 只給登出用，理由見 {@link #handle}。 */
    ResponseCookie clearCookie() {
        return ResponseCookie.from(COOKIE, "").httpOnly(true).secure(cookieSecure).sameSite("Strict").path("/admin").maxAge(0).build();
    }


    static ResponseEntity<Map<String, Object>> ok(Map<String, Object> body, ResponseCookie cookie) {
        ResponseEntity.BodyBuilder b = ResponseEntity.status(HttpStatus.OK).cacheControl(CacheControl.noStore());
        if (cookie != null) b.header(HttpHeaders.SET_COOKIE, cookie.toString());
        return b.body(body);
    }
}
