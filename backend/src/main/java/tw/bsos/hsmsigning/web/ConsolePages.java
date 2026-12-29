package tw.bsos.hsmsigning.web;

import java.time.Duration;

import org.springframework.context.annotation.Configuration;
import org.springframework.http.CacheControl;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.resource.ResourceHttpRequestHandler;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 後台頁面與客戶 API 文件的靜態檔，由後端直接送。檔案在建置映像檔時打包進 jar 的 classpath:/console/
 * （backend/Dockerfile 先建前端再放進來），只從 jar 裡讀，不讀檔案系統。本機用 mvnw 建的 jar 沒有這些檔案，這幾個路徑回 404。
 * Spring Boot 預設的靜態檔對應（classpath:/static/ 等）在 application.properties 關掉，只開下面列的路徑；
 * 閘道（deploy/gateway/snippets/admin.conf）只轉同樣這幾個路徑，要加路徑時兩邊一起改。
 */
@Configuration
class ConsolePages implements WebMvcConfigurer {
    private static final String LOCATION = "classpath:/console/";
    private static final String PAGE_CSP = "frame-ancestors 'none'";

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        // 檔名含雜湊，可以長期快取
        registry.addResourceHandler("/assets/**")
            .addResourceLocations(LOCATION + "assets/")
            .setCacheControl(CacheControl.maxAge(Duration.ofDays(365)).cachePublic().immutable());
        // 檔名不含雜湊的每次都回完整內容，不回 304：Spring 在檔案時間早於或等於 If-Modified-Since 時就回 304，
        // 退版換回較舊的映像檔後，瀏覽器會一直用新版的頁面打舊版的後端。
        // /docs/** 與 /index.html 分開寫：位置是接上 ** 那一段，/docs/** 要對到 console/docs/
        registry.addResourceHandler("/docs/**")
            .addResourceLocations(LOCATION + "docs/")
            .setCacheControl(CacheControl.noCache())
            .setUseLastModified(false);
        registry.addResourceHandler("/index.html")
            .addResourceLocations(LOCATION)
            .setCacheControl(CacheControl.noCache())
            .setUseLastModified(false);
    }

    @Override
    public void addViewControllers(ViewControllerRegistry registry) {
        registry.addViewController("/").setViewName("forward:/index.html");
    }

    /**
     * SecurityHeaders 給每個回應 API 用的 CSP（什麼都不准載入）；只有交給靜態檔處理的請求換成只防嵌入。
     * 頁面自己的 CSP 在前端的 index.html（建置時加上）；客戶 API 文件有內嵌的樣式與程式。
     * 依實際處理請求的對象判斷，不依網址字串：路徑由 Spring 解析、擋掉 ../ 之後才走到這裡。
     */
    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new HandlerInterceptor() {
            @Override
            public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) {
                if (handler instanceof ResourceHttpRequestHandler) res.setHeader("Content-Security-Policy", PAGE_CSP);
                return true;
            }
        });
    }
}
