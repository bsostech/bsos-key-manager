package tw.bsos.hsmsigning.admin;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * 後台查呼叫紀錄與管理員操作紀錄（手寫 SQL，兩個資料庫共用同一份語法）。順序一律以流水號為準，新的在前。
 * 篩選條件只拼固定的片段、值一律用具名參數；關鍵字做「包含」比對（不分大小寫、跳脫 % _ [ \），
 * 只搜尋短欄位，不搜尋請求與回應本文；關鍵字是完整的請求編號時改成完全相同比對（走唯一索引）。
 * 總筆數最多數到上限（{@code custody.logs.max-count}），超過就停，回傳時標記「還有更多」，不必每翻一頁就數完整張表。
 */
@Component
public class LogQueryStore {
    /** signRequestId：這次呼叫寫下的簽名紀錄（簽出或被 HSM 拒絕）；冪等重送沒有自己的簽名紀錄，是 null。 */
    public record CallLogRow(String requestId, String signRequestId, Instant at, String institutionId, String institutionName, String apiKeyId, String method,
                             String path, String endpoint, int status, String errorCode, String errorMessage, int latencyMs, String ip, String reference,
                             String summary, String requestBody, String responseBody) {}

    public record AdminLogRow(long seq, Instant at, String admin, String adminName, String action, String targetId, String targetName, String detail, String ip,
                              String result) {}

    /** more：符合的筆數超過上限，total 就是上限。 */
    public record Page<T>(List<T> rows, long total, boolean more) {}

    /** result 為 "ok"（HTTP 400 以下）、"failed"（400 以上）或 null。 */
    public record CallFilters(String keyword, String institutionId, String endpoint, String result, String errorCode, Instant from, Instant to) {}

    /** 完整的請求編號（req_ 加 14 個小寫英數，見 Ids）。 */
    private static final Pattern REQUEST_ID = Pattern.compile("^req_[0-9a-z]{14}$", Pattern.CASE_INSENSITIVE);

    public record AdminFilters(String keyword, String institutionId, AdminAction action, Instant from, Instant to) {}

    /** 篩選條件只用到呼叫紀錄本身的欄位，計數用這段就好。 */
    private static final String CALL_FROM = " from custody.call_log c left join custody.institution i on i.id = c.institution_id";
    /** 列出來的每一筆再接上簽名紀錄：request_id 唯一，最多接到一筆，不會讓呼叫紀錄變多。 */
    private static final String CALL_ROWS_FROM = CALL_FROM + " left join custody.sign_request s on s.request_id = c.request_id";
    private static final String CALL_COLUMNS = """
        select c.request_id, s.id as sign_request_id, c.logged_at, c.institution_id, i.name as institution_name, c.api_key_id, c.method, c.path, c.endpoint,
               c.http_status, c.error_code, c.error_message, c.latency_ms, c.ip, c.reference, c.summary""";

    private final JdbcClient jdbc;
    private final int maxCount;

    LogQueryStore(JdbcClient jdbc, @Value("${custody.logs.max-count:10000}") int maxCount) {
        this.jdbc = jdbc;
        this.maxCount = maxCount;
    }

    int maxCount() {
        return maxCount;
    }

    static boolean isRequestId(String keyword) {
        return keyword != null && REQUEST_ID.matcher(keyword).matches();
    }

    Page<CallLogRow> callLogs(CallFilters f, int page, int size) {
        Where w = callWhere(f);
        long total = cappedCount(CALL_FROM + w.sql, "c.seq", w.params);
        List<CallLogRow> rows = query(CALL_COLUMNS + CALL_ROWS_FROM + w.sql + " order by c.seq desc offset :offset rows fetch next :size rows only",
            with(w.params, "offset", (page - 1) * size, "size", size), (rs, n) -> callRow(rs, false));
        return new Page<>(rows, Math.min(total, maxCount), total > maxCount);
    }

    List<CallLogRow> callLogsForExport(CallFilters f, int limit) {
        Where w = callWhere(f);
        return query(CALL_COLUMNS + CALL_ROWS_FROM + w.sql + " order by c.seq desc offset 0 rows fetch next :size rows only", with(w.params, "size", limit), (rs, n) -> callRow(rs, false));
    }

    CallLogRow callLog(String requestId) {
        return jdbc.sql(CALL_COLUMNS + ", c.request_body, c.response_body" + CALL_ROWS_FROM + " where c.request_id = :id").param("id", requestId)
            .query((rs, n) -> callRow(rs, true)).optional().orElse(null);
    }

    private static Where callWhere(CallFilters f) {
        StringBuilder sql = new StringBuilder(" where 1 = 1");
        Map<String, Object> p = new LinkedHashMap<>();
        if (f.institutionId() != null) {
            sql.append(" and c.institution_id = :inst");
            p.put("inst", f.institutionId());
        }
        if (f.endpoint() != null) {
            sql.append(" and c.endpoint = :endpoint");
            p.put("endpoint", f.endpoint());
        }
        if (f.errorCode() != null) {
            sql.append(" and c.error_code = :errorCode");
            p.put("errorCode", f.errorCode());
        }
        if ("ok".equals(f.result())) sql.append(" and c.http_status < 400");
        if ("failed".equals(f.result())) sql.append(" and c.http_status >= 400");
        if (f.from() != null) {
            sql.append(" and c.logged_at >= :from");
            p.put("from", utc(f.from()));
        }
        if (f.to() != null) {
            sql.append(" and c.logged_at <= :to");
            p.put("to", utc(f.to()));
        }
        if (isRequestId(f.keyword())) {
            sql.append(" and c.request_id = :requestId");
            p.put("requestId", f.keyword().toLowerCase());
        } else if (f.keyword() != null) {
            sql.append(" and (lower(c.request_id) like :kw escape '\\' or lower(c.reference) like :kw escape '\\' or lower(c.summary) like :kw escape '\\'"
                + " or lower(c.error_code) like :kw escape '\\' or lower(c.ip) like lower(:kw) escape '\\')");
            p.put("kw", like(f.keyword()));
        }
        return new Where(sql.toString(), p);
    }

    Page<AdminLogRow> adminLogs(AdminFilters f, int page, int size) {
        Where w = adminWhere(f);
        long total = cappedCount(" from custody.admin_log a" + w.sql, "a.seq", w.params);
        List<AdminLogRow> rows = query(ADMIN_COLUMNS + w.sql + " order by a.seq desc offset :offset rows fetch next :size rows only",
            with(w.params, "offset", (page - 1) * size, "size", size), LogQueryStore::adminRow);
        return new Page<>(rows, Math.min(total, maxCount), total > maxCount);
    }

    List<AdminLogRow> adminLogsForExport(AdminFilters f, int limit) {
        Where w = adminWhere(f);
        return query(ADMIN_COLUMNS + w.sql + " order by a.seq desc offset 0 rows fetch next :size rows only", with(w.params, "size", limit), LogQueryStore::adminRow);
    }

    private static final String ADMIN_COLUMNS = "select a.seq, a.logged_at, a.admin, a.admin_name, a.action, a.target_id, a.target_name, a.detail, a.ip, a.result from custody.admin_log a";

    private static Where adminWhere(AdminFilters f) {
        StringBuilder sql = new StringBuilder(" where 1 = 1");
        Map<String, Object> p = new LinkedHashMap<>();
        if (f.institutionId() != null) {
            sql.append(" and a.target_id = :inst");
            p.put("inst", f.institutionId());
        }
        if (f.action() != null) {
            sql.append(" and a.action = :action");
            p.put("action", f.action().name());
        }
        if (f.from() != null) {
            sql.append(" and a.logged_at >= :from");
            p.put("from", utc(f.from()));
        }
        if (f.to() != null) {
            sql.append(" and a.logged_at <= :to");
            p.put("to", utc(f.to()));
        }
        if (f.keyword() != null) {
            sql.append(" and (lower(a.target_name) like :kw escape '\\' or lower(a.detail) like :kw escape '\\' or lower(a.admin) like :kw escape '\\')");
            p.put("kw", like(f.keyword()));
        }
        return new Where(sql.toString(), p);
    }

    private record Where(String sql, Map<String, Object> params) {}

    /** 「包含」比對的樣式：先跳脫萬用字元，再轉小寫。 */
    static String like(String keyword) {
        String escaped = keyword.toLowerCase().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_").replace("[", "\\[");
        return "%" + escaped + "%";
    }

    /** 最多數到上限加一筆：回傳值大於上限就表示還有更多。兩個資料庫的子查詢要有 order by 才能用 fetch next。 */
    private long cappedCount(String fromAndWhere, String seq, Map<String, Object> params) {
        return count("select count(*) from (select " + seq + " as s" + fromAndWhere + " order by " + seq + " desc offset 0 rows fetch next :cap rows only) t",
            with(params, "cap", maxCount + 1));
    }

    private long count(String sql, Map<String, Object> params) {
        JdbcClient.StatementSpec spec = jdbc.sql(sql);
        for (Map.Entry<String, Object> e : params.entrySet()) spec = spec.param(e.getKey(), e.getValue());
        return spec.query(Long.class).single();
    }

    private <T> List<T> query(String sql, Map<String, Object> params, org.springframework.jdbc.core.RowMapper<T> mapper) {
        JdbcClient.StatementSpec spec = jdbc.sql(sql);
        for (Map.Entry<String, Object> e : params.entrySet()) spec = spec.param(e.getKey(), e.getValue());
        return new ArrayList<>(spec.query(mapper).list());
    }

    private static Map<String, Object> with(Map<String, Object> base, Object... more) {
        Map<String, Object> out = new LinkedHashMap<>(base);
        for (int i = 0; i < more.length; i += 2) out.put((String) more[i], more[i + 1]);
        return out;
    }

    private static CallLogRow callRow(ResultSet rs, boolean withBodies) throws SQLException {
        return new CallLogRow(rs.getString("request_id"), rs.getString("sign_request_id"), instant(rs, "logged_at"), rs.getString("institution_id"), rs.getString("institution_name"),
            rs.getString("api_key_id"), rs.getString("method"), rs.getString("path"), rs.getString("endpoint"), rs.getInt("http_status"), rs.getString("error_code"),
            rs.getString("error_message"), rs.getInt("latency_ms"), rs.getString("ip"), rs.getString("reference"), rs.getString("summary"),
            withBodies ? rs.getString("request_body") : null, withBodies ? rs.getString("response_body") : null);
    }

    private static AdminLogRow adminRow(ResultSet rs, int n) throws SQLException {
        return new AdminLogRow(rs.getLong("seq"), instant(rs, "logged_at"), rs.getString("admin"), rs.getString("admin_name"), rs.getString("action"),
            rs.getString("target_id"), rs.getString("target_name"), rs.getString("detail"), rs.getString("ip"), rs.getString("result"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }

    private static OffsetDateTime utc(Instant t) {
        return OffsetDateTime.ofInstant(t, ZoneOffset.UTC);
    }
}
