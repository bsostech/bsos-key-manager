package tw.bsos.hsmsigning;

import java.net.URI;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import tw.bsos.hsmsigning.support.PostgresDb;
import tw.bsos.hsmsigning.support.TestDb;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.forwardedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
@Import(ServiceBasicsTest.Broken.class)
class ServiceBasicsTest {
    static final TestDb DB = new PostgresDb();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        tw.bsos.hsmsigning.support.TestProperties.adminKey(registry);
        DB.register(registry);
    }

    /** 測試用：丟出帶內部細節的例外，確認細節不會出現在回應裡。 */
    @RestController
    static class Broken {
        @GetMapping("/admin/test-broken")
        String broken() {
            throw new IllegalStateException("jdbc:postgresql://db-internal:5432 password=secret");
        }
    }

    @Autowired
    MockMvc mvc;

    @Test
    void healthEndpointReportsUp() throws Exception {
        mvc.perform(get("/actuator/health")).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("UP"));
    }

    @Test
    void anUnexpectedErrorIsAFixed500WithoutInternals() throws Exception {
        securityHeaders(mvc.perform(get("/admin/test-broken")))
            .andExpect(status().isInternalServerError())
            .andExpect(jsonPath("$.error.code").value("INTERNAL_ERROR"))
            .andExpect(jsonPath("$.error.message").value("系統內部錯誤"))
            .andExpect(jsonPath("$.requestId").value(containsString("req_")))
            .andExpect(content().string(not(containsString("jdbc"))))
            .andExpect(content().string(not(containsString("Exception"))));
    }

    @Test
    void theRequestIdInTheErrorMatchesTheHeaderAndTheLog(CapturedOutput log) throws Exception {
        var broken = mvc.perform(get("/admin/test-broken")).andReturn().getResponse();
        String id = broken.getHeader("X-Request-Id");
        assertThat(id).startsWith("req_");
        assertThat(broken.getContentAsString()).contains("\"requestId\":\"" + id + "\"");
        // 每一行日誌都帶這個編號：例外那一行的前綴與訊息裡的都是同一個
        assertThat(log.getOut()).contains("[" + id + "]").contains("requestId=" + id);

        var unauthorized = mvc.perform(get("/admin/session")).andReturn().getResponse();
        assertThat(unauthorized.getContentAsString()).contains("\"requestId\":\"" + unauthorized.getHeader("X-Request-Id") + "\"");
    }

    @Test
    void anUnknownPathGetsTheSameFormat() throws Exception {
        securityHeaders(mvc.perform(get("/admin/no-such-thing")))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));
    }

    @Test
    void adminAndClientApiResponsesCarryTheSecurityHeaders() throws Exception {
        securityHeaders(mvc.perform(get("/admin/session"))).andExpect(status().isUnauthorized());
        securityHeaders(mvc.perform(get("/v1/ping"))).andExpect(status().is4xxClientError());
        securityHeaders(mvc.perform(get("/actuator/health")));
    }

    @Test
    void apiResponsesAllowNothingToLoad() throws Exception {
        mvc.perform(get("/admin/session")).andExpect(header().string("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'"));
        mvc.perform(get("/v1/ping")).andExpect(header().string("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'"));
    }

    @Test
    void consolePagesAreServedFromTheJarWithTheirOwnHeaders() throws Exception {
        securityHeaders(mvc.perform(get("/index.html")))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("<title>console</title>")))
            .andExpect(header().string("Content-Security-Policy", "frame-ancestors 'none'"))
            .andExpect(header().string("Cache-Control", "no-cache"));
        securityHeaders(mvc.perform(get("/assets/app-abc123.js")))
            .andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", containsString("immutable")));
        securityHeaders(mvc.perform(get("/docs/institution-api.html")))
            .andExpect(status().isOk())
            .andExpect(header().string("Content-Security-Policy", "frame-ancestors 'none'"))
            .andExpect(header().string("Cache-Control", "no-cache"));
        // MockMvc 不會真的 forward，/ 實際拿到的標頭由 deploy/local/verify.sh 透過閘道檢查
        mvc.perform(get("/")).andExpect(status().isOk()).andExpect(forwardedUrl("/index.html"));
    }

    @Test
    void pagesWithoutAHashInTheirNameAreNeverAnsweredWithNotModified() throws Exception {
        // 退版換回較舊的映像檔時，瀏覽器帶的時間比檔案新，也要拿到完整的舊版頁面
        mvc.perform(get("/index.html").header("If-Modified-Since", "Fri, 01 Jan 2099 00:00:00 GMT")).andExpect(status().isOk());
        mvc.perform(get("/docs/institution-api.html").header("If-Modified-Since", "Fri, 01 Jan 2099 00:00:00 GMT")).andExpect(status().isOk());
    }

    @Test
    void onlyTheListedConsolePathsAreServed() throws Exception {
        mvc.perform(get("/console/index.html")).andExpect(status().isNotFound());
        mvc.perform(get("/assets/../../application.properties")).andExpect(status().isNotFound());
        mvc.perform(get("/assets/%2e%2e/index.html")).andExpect(status().isNotFound());
    }

    @Test
    void pathsWithASemicolonAreNotFoundBeforeTheyReachAnything() throws Exception {
        // 不擋的話 Spring 會拿掉 ; 之後的部分，/v1/ping;x 進到 /v1/ping；前面的 proxy 卻把它當成另一個路徑。
        // 用 URI.create 照原樣送：get(String) 會把 %3B 再編碼成 %253B
        for (String path : new String[] {"/v1/ping;x", "/v1/ping%3Bx", "/admin;x/session", "/actuator/health;x"}) {
            securityHeaders(mvc.perform(get(URI.create(path))))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"))
                .andExpect(jsonPath("$.requestId").isNotEmpty())
                .andExpect(header().string("Cache-Control", "no-store"));
        }
    }

    @Test
    void aSemicolonInTheQueryStringIsNotAPathParameter() throws Exception {
        mvc.perform(get("/v1/ping").queryParam("q", "a;b")).andExpect(status().is(not(404)));
    }

    @Test
    void consolePagesOnlyAnswerReads() throws Exception {
        mvc.perform(post("/index.html")).andExpect(status().isMethodNotAllowed());
    }

    static ResultActions securityHeaders(ResultActions r) throws Exception {
        return r.andExpect(header().string("X-Content-Type-Options", "nosniff"))
            .andExpect(header().string("X-Frame-Options", "DENY"))
            .andExpect(header().string("Strict-Transport-Security", containsString("max-age=")))
            .andExpect(header().string("Referrer-Policy", "no-referrer"))
            .andExpect(header().string("Content-Security-Policy", containsString("frame-ancestors 'none'")));
    }
}
