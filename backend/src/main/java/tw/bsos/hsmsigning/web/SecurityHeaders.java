package tw.bsos.hsmsigning.web;

import java.io.IOException;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 每個回應都帶的安全標頭。API 只回 JSON 與 CSV，CSP 一律什麼都不准載入、不准被嵌入；
 * 後台頁面與客戶 API 文件的靜態檔由 ConsolePages 換成只防嵌入。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)   // 緊接在 RequestIds 之後：後面的過濾器直接拒絕的回應也帶
class SecurityHeaders extends OncePerRequestFilter {
    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        res.setHeader("X-Content-Type-Options", "nosniff");
        res.setHeader("X-Frame-Options", "DENY");
        res.setHeader("Strict-Transport-Security", "max-age=31536000");   // 不加 includeSubDomains：會影響同網域底下其他服務，由營運單位決定
        res.setHeader("Referrer-Policy", "no-referrer");
        res.setHeader("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'");
        chain.doFilter(req, res);
    }
}
