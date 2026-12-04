package tw.bsos.hsmsigning.web;

import java.io.IOException;

import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 後台與客戶 API 的每個回應都帶的安全標頭。後端只回 JSON 與 CSV，CSP 一律什麼都不准載入、不准被嵌入；
 * 後台頁面本身由閘道提供，它的 CSP 在前端的 index.html（建置時加上）。
 */
@Component
class SecurityHeaders extends OncePerRequestFilter {
    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        res.setHeader("X-Content-Type-Options", "nosniff");
        res.setHeader("X-Frame-Options", "DENY");
        res.setHeader("Strict-Transport-Security", "max-age=31536000");   // 不加 includeSubDomains：會影響同網域底下其他服務，由營運單位決定
        res.setHeader("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'");
        chain.doFilter(req, res);
    }
}
