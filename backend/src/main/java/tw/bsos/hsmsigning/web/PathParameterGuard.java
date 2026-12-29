package tw.bsos.hsmsigning.web;

import java.io.IOException;
import java.util.Locale;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import tools.jackson.databind.json.JsonMapper;

/**
 * 原始路徑（不含查詢字串）有 ; 或編碼的 %3B 一律回 404。
 * Tomcat 與 Spring 比對路徑前會拿掉每一段 ; 之後的部分（路徑參數），前面的 proxy 卻把 ; 當一般字元：
 * /admin/session;%2f..%2f..%2fv1%2fx 在 proxy 正規化後是 /v1/x 而轉進來，這裡處理的卻是 /admin/session。
 * 閘道已經擋掉（deploy/gateway/snippets/api.conf、admin.conf），這裡再擋一次，前面換成別的 proxy 也成立。
 * 本服務的路徑都不含 ;，也不用網址帶 session（;jsessionid）。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 2)   // 在 RequestIds（給請求編號）與 SecurityHeaders（安全標頭）之後，拒絕的回應也帶這兩樣
class PathParameterGuard extends OncePerRequestFilter {
    private final JsonMapper json;

    PathParameterGuard(JsonMapper json) {
        this.json = json;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        String path = req.getRequestURI().toLowerCase(Locale.ROOT);
        if (!path.contains(";") && !path.contains("%3b")) {
            chain.doFilter(req, res);
            return;
        }
        res.setStatus(HttpServletResponse.SC_NOT_FOUND);
        res.setHeader("Cache-Control", "no-store");
        res.setContentType(MediaType.APPLICATION_JSON_VALUE);
        res.setCharacterEncoding("UTF-8");
        json.writeValue(res.getOutputStream(), ErrorAdvice.notFound(RequestIds.of(req)));
    }
}
