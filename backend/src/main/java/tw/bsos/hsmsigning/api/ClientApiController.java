package tw.bsos.hsmsigning.api;

import java.io.IOException;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import jakarta.servlet.http.HttpServletRequest;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tw.bsos.hsmsigning.api.ApiStore.CallLogEntry;
import tw.bsos.hsmsigning.api.ClientAuthenticator.Authenticated;
import tw.bsos.hsmsigning.hsm.HsmService;
import tw.bsos.hsmsigning.security.ActivationCodes;
import tw.bsos.hsmsigning.web.RequestIds;

/**
 * 客戶 API（/v1）的入口。每次呼叫先認證，不論成敗都留一筆呼叫紀錄並回 X-Request-Id。
 * 路由表放在這裡；先認證再比對路徑，所以沒通過認證的人看不到哪些路徑存在。
 * 啟用（POST /v1/activate）與提早同意待生效的變更（/v1/pending-changes）沒有 API Key，改以客戶端憑證識別客戶，
 * 認證在 {@link ActivationService}、{@link ChangeApprovalService}。
 */
@RestController
public class ClientApiController {
    private static final Logger LOG = LoggerFactory.getLogger(ClientApiController.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String UNKNOWN_KEY = "（無效的 API Key）", NO_KEY = "（未提供）";
    private static final int MAX_BODY_BYTES = 64 * 1024;
    private static final int LOGGED_TEXT_MAX = 500;
    /** 格式不對、不留內容的欄位在呼叫紀錄裡的字樣。 */
    private static final String HIDDEN = "…";
    private static final Pattern TAX_ID = Pattern.compile("[0-9]{8}");
    private static final Pattern APPROVE_CHANGE = Pattern.compile("/v1/pending-changes/([^/]+)/approve");

    @FunctionalInterface
    private interface Handler {
        Reply apply(Authenticated auth, Call call, Matcher path, Audit audit);
    }

    private record Call(HttpServletRequest req, String requestId, JsonNode body) {}

    /** 這一次呼叫寫呼叫紀錄所需的資訊；會改變狀態的端點在交易內就寫（{@link Audit}），這裡記下有沒有寫過。 */
    private static final class CallState {
        String endpoint, hint, idempotencyKey, reference;
        Object loggedRequestBody;
        boolean logged;
    }

    /**
     * loggedFields 為 null 的端點不讀請求本文：不需要的輸入就不要去解析它。
     * 有本文的端點只把這裡列出的欄位寫進呼叫紀錄，客戶多送的欄位不留；以後要多留一個欄位，得在這裡明確加上。
     */
    private record Route(String method, Pattern path, String name, List<String> loggedFields, Handler handler) {}

    private final ClientAuthenticator authenticator;
    private final RateLimiter rateLimiter;
    private final ActivationService activation;
    private final ChangeApprovalService changeApprovals;
    private final ApiKeyService apiKeys;
    private final SigningService signing;
    private final AccountService accounts;
    private final GatewayTrust gateway;
    private final ApiStore store;
    private final Clock clock;
    private final String version;
    /** 沒有設定 HSM 時是 null。 */
    private final HsmService hsm;
    private final List<Route> routes;

    ClientApiController(ClientAuthenticator authenticator, RateLimiter rateLimiter, ActivationService activation, ChangeApprovalService changeApprovals, ApiKeyService apiKeys, SigningService signing, AccountService accounts, GatewayTrust gateway,
                        ApiStore store, Clock clock, @Value("${custody.version}") String version, ObjectProvider<HsmService> hsm) {
        this.authenticator = authenticator;
        this.rateLimiter = rateLimiter;
        this.activation = activation;
        this.changeApprovals = changeApprovals;
        this.apiKeys = apiKeys;
        this.signing = signing;
        this.accounts = accounts;
        this.gateway = gateway;
        this.store = store;
        this.clock = clock;
        this.version = version;
        this.hsm = hsm.getIfAvailable();
        this.routes = List.of(
            new Route("GET", Pattern.compile("/v1/ping"), "GET /v1/ping", null, (a, b, m, au) -> ping(a)),
            new Route("GET", Pattern.compile("/v1/api-keys"), "GET /v1/api-keys", null, (a, b, m, au) -> apiKeys.list(a.institutionId(), a.apiKeyId())),
            new Route("POST", Pattern.compile("/v1/api-keys/rotate"), "POST /v1/api-keys/rotate", List.of("graceHours"), (a, c, m, au) -> apiKeys.rotate(a.institutionId(), a.apiKeyId(), c.body(), au)),
            new Route("POST", Pattern.compile("/v1/api-keys/([^/]+)/revoke"), "POST /v1/api-keys/{id}/revoke", null, (a, b, m, au) -> apiKeys.revoke(a.institutionId(), a.apiKeyId(), m.group(1), au)),
            new Route("POST", Pattern.compile("/v1/sign"), "POST /v1/sign", List.of("address", "hash", "reference", "approvals"),
                (a, c, m, au) -> signing.sign(a, c.body(), c.req().getHeader("Idempotency-Key"), c.requestId(), au)),
            new Route("GET", Pattern.compile("/v1/sign-requests"), "GET /v1/sign-requests", null, (a, c, m, au) -> signing.list(a, queryOf(c.req()))),
            new Route("GET", Pattern.compile("/v1/sign-requests/([^/]+)"), "GET /v1/sign-requests/{id}", null, (a, c, m, au) -> signing.get(a, m.group(1))),
            new Route("GET", Pattern.compile("/v1/addresses"), "GET /v1/addresses", null, (a, c, m, au) -> accounts.addresses(a.institutionId())),
            new Route("POST", Pattern.compile("/v1/suspend"), "POST /v1/suspend", List.of("reason"), (a, c, m, au) -> accounts.suspend(a, c.body(), au)));
    }

    @RequestMapping("/v1/**")
    public ResponseEntity<String> handle(HttpServletRequest req) {
        long started = System.nanoTime();
        String requestId = RequestIds.of(req);
        GatewayTrust.Resolved trust = gateway.resolve(req);
        String method = req.getMethod(), path = req.getRequestURI();
        String apiKeyHeader = req.getHeader("X-API-Key");

        CallState call = new CallState();
        call.endpoint = cut(CallLogMask.secrets(method + " " + path), 64);
        call.hint = apiKeyHeader == null || apiKeyHeader.isBlank() ? NO_KEY : UNKNOWN_KEY;
        Audit audit = (institutionId, apiKeyId, summary, body, logged) -> {
            store.insertCallLog(new CallLogEntry(requestId, institutionId, apiKeyId, method, path, call.endpoint, 200, null, null,
                elapsedMs(started), trust.clientIp(), call.reference, summary, requestLog(call.hint, call.idempotencyKey, call.loggedRequestBody), json(logged == null ? body : logged)));
            call.logged = true;
        };

        int status = 200;
        Object body, loggedBody = null;
        String errorCode = null, errorMessage = null, summary;
        String institutionId = null, apiKeyId = null;
        RateLimiter.Result rate = null;
        Integer retryAfter = null;

        boolean suspendCall = method.equals("POST") && path.equals("/v1/suspend");

        try {
            if (method.equals("POST") && path.equals("/v1/activate")) {
                call.hint = null;
                call.endpoint = "POST /v1/activate";
                JsonNode request = readBody(req);
                call.loggedRequestBody = maskedActivation(request);
                ActivationService.Result r = activation.activate(request, trust.cert(), trust.clientIp(), audit);
                institutionId = r.institutionId();
                apiKeyId = r.apiKeyId();
                body = r.body();
                loggedBody = r.logged();
                summary = r.summary();
            } else if (path.equals("/v1/pending-changes") || APPROVE_CHANGE.matcher(path).matches()) {
                // 不需要 API Key（重發啟用碼時已經撤銷了）：以客戶端憑證識別客戶，不計速率
                call.hint = null;
                Matcher m = APPROVE_CHANGE.matcher(path);
                ChangeApprovalService.Result r;
                if (method.equals("GET") && path.equals("/v1/pending-changes")) {
                    call.endpoint = "GET /v1/pending-changes";
                    r = changeApprovals.list(trust.cert(), trust.clientIp());
                } else if (method.equals("POST") && m.matches()) {
                    call.endpoint = "POST /v1/pending-changes/{id}/approve";
                    JsonNode request = readBody(req);
                    call.loggedRequestBody = pickLogged(request, List.of("approvals"));
                    r = changeApprovals.approve(m.group(1), request, trust.cert(), trust.clientIp(), audit);
                } else {
                    throw new ApiException(404, "NOT_FOUND", "找不到 " + method + " " + path);
                }
                institutionId = r.institutionId();
                body = r.body();
                loggedBody = r.logged();
                summary = r.summary();
            } else {
                Authenticated auth = authenticator.authenticate(apiKeyHeader, trust.cert(), trust.clientIp(), !suspendCall);
                institutionId = auth.institutionId();
                apiKeyId = auth.apiKeyId();
                call.hint = auth.keyHint();
                rate = auth.rate();
                Matcher m = null;
                Route route = null;
                for (Route candidate : routes) {
                    Matcher attempt = candidate.path().matcher(path);
                    if (candidate.method().equals(method) && attempt.matches()) {
                        route = candidate;
                        m = attempt;
                        break;
                    }
                }
                if (route == null) throw new ApiException(404, "NOT_FOUND", "找不到 " + method + " " + path);
                call.endpoint = route.name();
                JsonNode request = route.loggedFields() != null ? readBody(req) : null;
                call.loggedRequestBody = pickLogged(request, route.loggedFields());
                if (route.loggedFields() != null && route.loggedFields().contains("reference")) call.reference = referenceOf(request);
                // Idempotency-Key 只有簽名用得到，其他端點不記，免得客戶藉它往每筆紀錄塞任意文字
                if (route.name().equals("POST /v1/sign")) call.idempotencyKey = req.getHeader("Idempotency-Key");
                Reply reply = route.handler().apply(auth, new Call(req, requestId, request), m, audit);
                body = reply.body();
                loggedBody = reply.logged();
                summary = reply.summary();
            }
        } catch (ApiException thrown) {
            // 凍結被拒絕（請求本文壞掉、理由不合法）才計一次，額度滿了回 429：持有有效金鑰的人不能無限制地反覆送壞請求
            ApiException e = suspendCall && thrown.status() == 400 && institutionId != null ? countRejectedSuspend(thrown, institutionId) : thrown;
            call.logged = false;   // 交易已回滾，紀錄也跟著沒了，下面照失敗的呼叫重寫
            status = e.status();
            errorCode = e.code();
            errorMessage = e.getMessage();
            if (e.institutionId() != null) {
                institutionId = e.institutionId();
                apiKeyId = e.apiKeyId();
                call.hint = e.keyHint();
            }
            if (e.rate() != null) rate = e.rate();
            retryAfter = e.retryAfter();
            body = errorBody(errorCode, errorMessage, requestId);
            summary = call.endpoint + " 失敗：" + errorMessage;
        } catch (RuntimeException e) {
            call.logged = false;
            LOG.error("客戶 API 發生未預期的錯誤 requestId={}", requestId, e);
            status = 500;
            errorCode = "INTERNAL_ERROR";
            errorMessage = "系統內部錯誤";
            body = errorBody(errorCode, errorMessage, requestId);
            summary = call.endpoint + " 失敗：" + errorMessage;
        }

        String responseJson = json(body);
        if (!call.logged) {
            try {
                store.insertCallLog(new CallLogEntry(requestId, institutionId, apiKeyId, method, path, call.endpoint, status, errorCode, errorMessage,
                    elapsedMs(started), trust.clientIp(), call.reference, summary, requestLog(call.hint, call.idempotencyKey, call.loggedRequestBody), loggedBody == null ? responseJson : json(loggedBody)));
            } catch (RuntimeException e) {
                LOG.error("呼叫紀錄寫入失敗 requestId={}", requestId, e);
                return reply(500, json(errorBody("INTERNAL_ERROR", "系統內部錯誤", requestId)), requestId, null, null);
            }
        }
        return reply(status, responseJson, requestId, rate, retryAfter);
    }

    private static int elapsedMs(long startedNanos) {
        return (int) ((System.nanoTime() - startedNanos) / 1_000_000);
    }

    private Reply ping(Authenticated auth) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("customerCode", auth.institutionCode());
        out.put("apiKeyId", auth.apiKeyId());
        out.put("serverTime", clock.instant().toString());
        out.put("version", version);
        // 金鑰存放位置：最近一次健康檢查記下的 HSM 資訊（HsmInfo 的三個欄位原樣輸出），不在這裡連 HSM，HSM 卡住時 ping 照樣很快；還不知道就不帶
        if (hsm != null && hsm.info() != null) out.put("keyStore", hsm.info());
        return new Reply(out, "確認連線", null);
    }

    private static JsonNode readBody(HttpServletRequest req) {
        byte[] raw;
        try {
            raw = req.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
        } catch (IOException e) {
            throw new ApiException(400, "INVALID_REQUEST", "無法讀取請求本文");
        }
        if (raw.length > MAX_BODY_BYTES) throw new ApiException(400, "INVALID_REQUEST", "請求本文過大");
        if (raw.length == 0) return null;
        JsonNode node;
        try {
            node = JSON.readTree(raw);
        } catch (JacksonException e) {
            throw new ApiException(400, "INVALID_JSON", "請求本文不是合法 JSON");
        }
        if (!node.isObject()) throw new ApiException(400, "INVALID_REQUEST", "請求本文需為 JSON 物件");
        return node;
    }

    /**
     * 啟用碼只留最後 4 碼（ACT-…XXXX）才進呼叫紀錄；統一編號是公開資料，照記。
     * 不是 8 位數字的統一編號不留內容：誤填的可能是個人的身分證字號。
     */
    private static Object maskedActivation(JsonNode request) {
        if (request == null) return null;
        Map<String, Object> m = new LinkedHashMap<>();
        JsonNode code = request.get("activationCode");
        if (code != null) {
            String trimmed = code.isString() ? code.asString().trim() : "";
            m.put("activationCode", trimmed.length() >= 4 ? ActivationCodes.hint(trimmed) : "…");
        }
        JsonNode taxId = request.get("taxId");
        if (taxId != null) m.put("taxId", taxId.isString() && TAX_ID.matcher(taxId.asString().trim()).matches() ? taxId.asString().trim() : "…");
        return m;
    }

    /** 請求本文裡只留指定的欄位，每個欄位怎麼留見 {@link #loggedValue}。 */
    private static Object pickLogged(JsonNode request, List<String> fields) {
        if (request == null || fields == null) return null;
        Map<String, Object> m = new LinkedHashMap<>();
        for (String f : fields) {
            JsonNode v = request.get(f);
            if (v != null) m.put(f, v.isNull() ? null : loggedValue(f, v));
        }
        return m;
    }

    /**
     * 有固定格式的欄位，格式對才留，不對就換成「…」：填錯的內容可能是人名、電話或身分證字號，錯誤訊息已經說明是哪個欄位不對。
     * 沒有在這裡寫規則的欄位一律換成「…」，以後新增欄位得先決定怎麼留。
     */
    private static Object loggedValue(String field, JsonNode v) {
        return switch (field) {
            case "address" -> matching(v, SigningService.ADDRESS);
            case "hash" -> matching(v, SigningService.DIGEST);
            case "graceHours" -> ApiKeyService.validGraceHours(v) ? v : HIDDEN;
            case "approvals" -> v.isArray() ? loggedApprovals(v) : HIDDEN;
            case "reference" -> v.isString() ? cut(CallLogMask.secrets(v.asString()), LOGGED_TEXT_MAX) : HIDDEN;
            // 凍結原因是客戶隨意填寫的文字，可能有人名或電話：只記有沒有填，不留內容
            case "reason" -> v.isString() && v.asString().isBlank() ? "" : CallLogMask.MASKED;
            default -> HIDDEN;
        };
    }

    private static String matching(JsonNode v, Pattern format) {
        return v.isString() && format.matcher(v.asString()).matches() ? v.asString() : HIDDEN;
    }

    /** 簽核鎖簽名只留前 10 個，超過的以一個「…」表示。 */
    private static List<Object> loggedApprovals(JsonNode array) {
        List<Object> out = new java.util.ArrayList<>();
        for (int i = 0; i < array.size() && i < Approvals.MAX; i++) out.add(matching(array.get(i), Approvals.SIGNATURE));
        if (array.size() > Approvals.MAX) out.add(HIDDEN);
        return out;
    }

    /** 請求本文裡的客戶單號（字串、最多 64 字）；沒有或格式不對就是 null，驗證留給各端點。先遮再截短：反過來會留下半組啟用碼。 */
    private static String referenceOf(JsonNode request) {
        JsonNode n = request == null ? null : request.get("reference");
        return n != null && n.isString() && !n.asString().isBlank() ? cut(CallLogMask.secrets(n.asString()), 64) : null;
    }

    private static Map<String, String> queryOf(HttpServletRequest req) {
        Map<String, String> q = new LinkedHashMap<>();
        req.getParameterMap().forEach((k, v) -> {
            if (v.length > 0) q.put(k, v[0]);
        });
        return q;
    }

    private static String requestLog(String hint, String idempotencyKey, Object body) {
        Map<String, Object> headers = new LinkedHashMap<>();
        if (hint != null) headers.put("X-API-Key", hint);
        if (idempotencyKey != null) headers.put("Idempotency-Key", cut(CallLogMask.secrets(idempotencyKey), 128));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("headers", headers);
        if (body != null) out.put("body", body);
        return json(out);
    }

    private ApiException countRejectedSuspend(ApiException rejected, String institutionId) {
        RateLimiter.Result rate = rateLimiter.hit(institutionId);
        if (!rate.exceeded()) return rejected;
        return new ApiException(429, "RATE_LIMITED", "超過速率限制（每分鐘 " + rate.limit() + " 次），請 " + rate.resetSeconds() + " 秒後再試").rateLimited(rate);
    }

    private static ResponseEntity<String> reply(int status, String json, String requestId, RateLimiter.Result rate, Integer retryAfter) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setCacheControl("no-store");   // 回應可能含 API Key 明文，任何中間設備都不要快取
        h.set("X-Request-Id", requestId);
        if (rate != null) {
            h.set("X-RateLimit-Limit", String.valueOf(rate.limit()));
            h.set("X-RateLimit-Remaining", String.valueOf(rate.remaining()));
        }
        if (retryAfter != null) h.set("Retry-After", String.valueOf(retryAfter));
        return new ResponseEntity<>(json, h, status);
    }

    private static Map<String, Object> errorBody(String code, String message, String requestId) {
        return Map.of("error", Map.of("code", code, "message", message), "requestId", requestId);
    }

    private static String json(Object o) {
        return JSON.writeValueAsString(o);
    }

    private static String cut(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }
}
