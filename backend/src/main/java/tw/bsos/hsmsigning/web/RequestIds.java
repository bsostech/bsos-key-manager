package tw.bsos.hsmsigning.web;

import java.io.IOException;

import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import tw.bsos.hsmsigning.api.Ids;

/**
 * 每個請求一開始就給一個請求編號：放進日誌的 MDC（每一行日誌都帶）、回應標頭 X-Request-Id（閘道的存取日誌也記得到），
 * 錯誤回應與呼叫紀錄用同一個，客戶或管理員回報的編號查得到後端那幾行日誌。不沿用外面送來的編號。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestIds extends OncePerRequestFilter {
    public static final String MDC_KEY = "requestId";
    private static final String ATTRIBUTE = RequestIds.class.getName();

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        String id = Ids.newId("req");
        req.setAttribute(ATTRIBUTE, id);
        res.setHeader("X-Request-Id", id);
        MDC.put(MDC_KEY, id);
        try {
            chain.doFilter(req, res);
        } finally {
            MDC.remove(MDC_KEY);
        }
    }

    /** 這個請求的編號；沒經過這個過濾器（例如單元測試直接呼叫控制器）就另給一個。 */
    public static String of(HttpServletRequest req) {
        return req.getAttribute(ATTRIBUTE) instanceof String id ? id : Ids.newId("req");
    }
}
