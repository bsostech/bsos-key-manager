package tw.bsos.hsmsigning.admin;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import tw.bsos.hsmsigning.admin.AdminAuthService.Principal;
import tw.bsos.hsmsigning.admin.InstitutionAdminStore.InstitutionRow;
import tw.bsos.hsmsigning.admin.LogQueryStore.AdminFilters;
import tw.bsos.hsmsigning.admin.LogQueryStore.AdminLogRow;
import tw.bsos.hsmsigning.admin.LogQueryStore.CallFilters;
import tw.bsos.hsmsigning.admin.LogQueryStore.CallLogRow;
import tw.bsos.hsmsigning.admin.LogQueryStore.Page;
import tw.bsos.hsmsigning.db.TaipeiDays;

/**
 * 後台的「客戶 API 呼叫紀錄」與「管理員操作紀錄」：查詢、篩選、匯出 CSV。
 * 匯出的順序：有上限的查詢 → 寫一筆操作紀錄（真實筆數）→ 才把內容交出去。紀錄寫不進去就什麼都不給（和客戶 API 一致），
 * 超過上限被拒絕的匯出不留紀錄；匯出操作紀錄時，這筆匯出紀錄不會出現在自己的內容裡。
 * 內容在記憶體組好、先放掉資料庫連線再寫出去（欄位窄、有上限），不串流。
 * 呼叫紀錄的關鍵字（不是完整請求編號時）只能在 31 天內或指定一家客戶時用：「包含」比對用不到索引，範圍太大會整張表掃過去。
 */
@Service
public class LogQueryService {
    private static final ZoneId TAIPEI = ZoneId.of("Asia/Taipei");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(TAIPEI);
    /** 試算表會當成公式執行的開頭：= + - @、Tab、CR；前面有空白也算。 */
    private static final Pattern FORMULA = Pattern.compile("^\\s*[=+\\-@\\t\\r\\n]");
    private static final Pattern DAY = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}$");
    static final int DEFAULT_PAGE_SIZE = 20, MAX_PAGE_SIZE = 100;
    static final Duration KEYWORD_RANGE = Duration.ofDays(31);
    private static final Pattern ERROR_CODE = Pattern.compile("^[A-Z_]{1,64}$");

    /** 匯出的內容與建議的檔名（只有半形英數與連字號）。 */
    public record Export(byte[] content, String filename) {}

    private final LogQueryStore store;
    private final InstitutionAdminStore institutions;
    private final AdminStore adminStore;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final int maxExportRows;

    LogQueryService(LogQueryStore store, InstitutionAdminStore institutions, AdminStore adminStore, TransactionTemplate tx, Clock clock,
                    @Value("${custody.export.max-rows:100000}") int maxExportRows) {
        this.store = store;
        this.institutions = institutions;
        this.adminStore = adminStore;
        this.tx = tx;
        this.clock = clock;
        this.maxExportRows = maxExportRows;
    }

    public Map<String, Object> callLogs(Map<String, String> q) {
        int size = clamp(q.get("pageSize"), DEFAULT_PAGE_SIZE, MAX_PAGE_SIZE), page = clamp(q.get("page"), 1, maxPage(size));
        Page<CallLogRow> result = store.callLogs(callFilters(q), page, size);
        return pageBody(result.rows().stream().map(r -> callBody(r, false)).toList(), page, size, result);
    }

    public Map<String, Object> callLog(String requestId) {
        CallLogRow r = store.callLog(requestId);
        if (r == null) throw new AdminException(404, "CALL_LOG_NOT_FOUND", "找不到這筆呼叫紀錄。");
        return callBody(r, true);
    }

    public Map<String, Object> adminLogs(Map<String, String> q) {
        int size = clamp(q.get("pageSize"), DEFAULT_PAGE_SIZE, MAX_PAGE_SIZE), page = clamp(q.get("page"), 1, maxPage(size));
        Page<AdminLogRow> result = store.adminLogs(adminFilters(q), page, size);
        return pageBody(result.rows().stream().map(LogQueryService::adminBody).toList(), page, size, result);
    }

    public Export exportCallLogs(Principal p, Map<String, String> q) {
        CallFilters f = callFilters(q);
        List<CallLogRow> rows = store.callLogsForExport(f, maxExportRows + 1);
        if (rows.size() > maxExportRows) throw tooLarge();
        String scope = scope(q, f.institutionId(), f.endpoint() == null ? "全部 API" : f.endpoint());
        record(p, AdminAction.CALL_LOG_EXPORT, scope + "，共 " + rows.size() + " 筆，CSV");

        List<String> lines = new ArrayList<>();
        lines.add(row(List.of("時間", "客戶", "API", "說明", "結果", "HTTP 狀態", "錯誤碼", "耗時(ms)", "來源 IP", "請求編號", "簽名紀錄編號", "客戶單號")));
        for (CallLogRow r : rows) {
            lines.add(row(Arrays.asList(TIME.format(r.at()), customer(r), r.endpoint(), r.summary(), r.status() < 400 ? "成功" : "失敗", r.status(),
                r.errorCode(), r.latencyMs(), r.ip(), r.requestId(), r.signRequestId(), r.reference())));
        }
        return new Export(csv(lines), filename("call-logs", q));
    }

    public Export exportAdminLogs(Principal p, Map<String, String> q) {
        AdminFilters f = adminFilters(q);
        List<AdminLogRow> rows = store.adminLogsForExport(f, maxExportRows + 1);
        if (rows.size() > maxExportRows) throw tooLarge();
        String scope = scope(q, f.institutionId(), f.action() == null ? "全部操作" : f.action().label());
        record(p, AdminAction.ADMIN_LOG_EXPORT, scope + "，共 " + rows.size() + " 筆，CSV");

        List<String> lines = new ArrayList<>();
        lines.add(row(List.of("序號", "時間", "管理員", "操作", "對象", "說明", "來源 IP", "結果")));
        for (AdminLogRow r : rows) {
            lines.add(row(Arrays.asList(r.seq(), TIME.format(r.at()), r.admin(), actionLabel(r.action()), r.targetName(), r.detail(), r.ip(),
                r.result().equals("ok") ? "成功" : "失敗")));
        }
        return new Export(csv(lines), filename("admin-logs", q));
    }

    /** 試算表安全的 CSV 儲存格：每格加雙引號、引號重複一次；會被當成公式的開頭前面加單引號。 */
    static String cell(Object value) {
        String t = value == null ? "" : String.valueOf(value);
        if (FORMULA.matcher(t).find()) t = "'" + t;
        return "\"" + t.replace("\"", "\"\"") + "\"";
    }

    private static String row(List<?> cells) {
        return String.join(",", cells.stream().map(LogQueryService::cell).toList());
    }

    /** UTF-8 加 BOM（Excel 才認得中文），換行用 CRLF。 */
    private static byte[] csv(List<String> lines) {
        return ("﻿" + String.join("\r\n", lines) + "\r\n").getBytes(StandardCharsets.UTF_8);
    }

    private void record(Principal p, AdminAction action, String detail) {
        tx.executeWithoutResult(s -> adminStore.insertAdminLog(p.username(), p.displayName(), action, null, null, detail, p.ip(), "ok"));
    }

    private AdminException tooLarge() {
        return new AdminException(400, "EXPORT_TOO_LARGE", "符合條件的紀錄超過 " + maxExportRows + " 筆，請縮小日期範圍或加上客戶、操作等條件再匯出。");
    }

    /** 操作紀錄的說明：期間、客戶、API 或操作。 */
    private String scope(Map<String, String> q, String institutionId, String what) {
        String from = blank(q.get("from")), to = blank(q.get("to"));
        String period = from != null || to != null ? (from == null ? "…" : from) + "～" + (to == null ? "…" : to) : "全部期間";
        String who = "全部客戶";
        if (institutionId != null) {
            InstitutionRow i = institutions.find(institutionId);
            who = i == null ? institutionId : i.name();
        }
        return period + "，" + who + "，" + what;
    }

    private static String filename(String prefix, Map<String, String> q) {
        String from = blank(q.get("from")), to = blank(q.get("to"));
        return prefix + "-" + (from != null && DAY.matcher(from).matches() ? from : "all") + "-" + (to != null && DAY.matcher(to).matches() ? to : "all") + ".csv";
    }

    private CallFilters callFilters(Map<String, String> q) {
        String result = blank(q.get("result"));
        if (result != null && !result.equals("ok") && !result.equals("failed")) throw new AdminException(400, "INVALID_REQUEST", "result 需為 ok 或 failed。");
        String errorCode = blank(q.get("errorCode"));
        if (errorCode != null && !ERROR_CODE.matcher(errorCode).matches()) throw new AdminException(400, "INVALID_REQUEST", "errorCode 需為大寫英文與底線。");
        CallFilters f = new CallFilters(blank(q.get("keyword")), blank(q.get("institutionId")), blank(q.get("endpoint")), result, errorCode,
            day(q.get("from"), false), day(q.get("to"), true));
        if (f.keyword() != null && !LogQueryStore.isRequestId(f.keyword()) && f.institutionId() == null) {
            Instant to = f.to() == null ? clock.instant() : f.to();
            if (f.from() == null || Duration.between(f.from(), to).compareTo(KEYWORD_RANGE) > 0) {
                throw new AdminException(400, "KEYWORD_RANGE_TOO_WIDE", "用關鍵字搜尋時，請把日期範圍縮小到 " + KEYWORD_RANGE.toDays() + " 天內，或指定一家客戶。");
            }
        }
        return f;
    }

    private AdminFilters adminFilters(Map<String, String> q) {
        String code = blank(q.get("action"));
        AdminAction action = code == null ? null : AdminAction.ofCode(code);
        if (code != null && action == null) throw new AdminException(400, "INVALID_REQUEST", "不認得的操作代碼：" + code);
        return new AdminFilters(blank(q.get("keyword")), blank(q.get("institutionId")), action, day(q.get("from"), false), day(q.get("to"), true));
    }

    private static Instant day(String v, boolean end) {
        try {
            return TaipeiDays.parse(blank(v), end);
        } catch (IllegalArgumentException e) {
            throw new AdminException(400, "INVALID_REQUEST", (end ? "to" : "from") + " 需為 YYYY-MM-DD 或 ISO 8601。");
        }
    }

    /** 翻頁上限：筆數只數到上限，再後面的頁數縮小範圍再查。 */
    private int maxPage(int size) {
        return Math.max(1, (store.maxCount() + size - 1) / size);
    }

    private static Map<String, Object> pageBody(List<Map<String, Object>> data, int page, int size, Page<?> result) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("data", data);
        out.put("page", Map.of("page", page, "pageSize", size, "total", result.total(), "more", result.more()));
        return out;
    }

    private static Map<String, Object> callBody(CallLogRow r, boolean withBodies) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("requestId", r.requestId());
        m.put("signRequestId", r.signRequestId());
        m.put("at", r.at().toString());
        m.put("institutionId", r.institutionId());
        m.put("institutionName", r.institutionName());
        m.put("apiKeyId", r.apiKeyId());
        m.put("method", r.method());
        m.put("path", r.path());
        m.put("endpoint", r.endpoint());
        m.put("status", r.status());
        m.put("ok", r.status() < 400);
        m.put("errorCode", r.errorCode());
        m.put("errorMessage", r.errorMessage());
        m.put("latencyMs", r.latencyMs());
        m.put("ip", r.ip());
        m.put("reference", r.reference());
        m.put("summary", r.summary());
        if (withBodies) {
            m.put("requestBody", r.requestBody());
            m.put("responseBody", r.responseBody());
        }
        return m;
    }

    private static Map<String, Object> adminBody(AdminLogRow r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("seq", r.seq());
        m.put("at", r.at().toString());
        m.put("admin", r.admin());
        m.put("adminName", r.adminName());
        m.put("action", Map.of("code", r.action(), "label", actionLabel(r.action())));
        m.put("targetId", r.targetId());
        m.put("targetName", r.targetName());
        m.put("detail", r.detail());
        m.put("ip", r.ip());
        m.put("result", r.result());
        return m;
    }

    /** 對得上列舉就用中文名稱，對不上（退回前一版時，新版寫入的代碼）退回原本的代碼。 */
    private static String actionLabel(String code) {
        AdminAction a = AdminAction.ofCode(code);
        return a == null ? code : a.label();
    }

    private static String customer(CallLogRow r) {
        if (r.institutionId() == null) return "（未識別）";
        return r.institutionName() != null ? r.institutionName() : r.institutionId();
    }

    private static String blank(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }

    private static int clamp(String v, int fallback, int max) {
        try {
            return Math.min(Math.max(Integer.parseInt(v.trim()), 1), max);
        } catch (RuntimeException e) {
            return fallback;
        }
    }
}
