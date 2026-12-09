package tw.bsos.hsmsigning.maintenance;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * 維護模式的設定，全部從環境變數讀（不經 Spring）。啟動時先檢查，這一步不連資料庫；有錯就列出每一個錯的設定。
 * 擁有者密碼跟後端讀祕密的方式相同：環境變數優先，沒設就讀 /run/secrets/ 底下同名的祕密檔，檔尾只有一個換行時去掉它。
 */
record MaintenanceSettings(String url, String user, String password, int retentionMonths) {
    static final Path SECRETS = Path.of("/run/secrets");
    static final String RETENTION = "HSM_CALL_LOG_RETENTION_MONTHS";
    static final String URL = "CUSTODY_DB_URL";
    static final String USER = "CUSTODY_OWNER_USER";
    static final String PASSWORD = "CUSTODY_OWNER_PASSWORD";
    static final int DEFAULT_RETENTION_MONTHS = 60;
    /** 保存月數的上限（100 年）：再大就是設錯了。 */
    static final int MAX_RETENTION_MONTHS = 1200;
    /** 連線的應用程式名稱：資料庫的語句日誌每一行都帶 app=call-log-maintenance。 */
    static final String APPLICATION_NAME = "call-log-maintenance";
    /**
     * 連續這麼久沒收到資料庫的回應就放棄這一輪（5 分鐘後重來）。匯出是一路串流回來的，只有 count(*) 這類算完才回的語句會等，
     * 10 分鐘遠超過一個月份的 count(*)。
     */
    static final int SOCKET_TIMEOUT_SECONDS = 600;

    /** 設定有錯：每一項是一句給維運人員看的原因。 */
    static final class Invalid extends Exception {
        private final List<String> problems;

        Invalid(List<String> problems) {
            super(String.join("；", problems));
            this.problems = List.copyOf(problems);
        }

        List<String> problems() {
            return problems;
        }
    }

    static MaintenanceSettings load(Map<String, String> env, Path secrets) throws Invalid {
        List<String> problems = new ArrayList<>();

        String retention = env.getOrDefault(RETENTION, "");
        int months = retention.isEmpty() ? DEFAULT_RETENTION_MONTHS : parseMonths(retention);
        if (months < 1 || months > MAX_RETENTION_MONTHS) {
            problems.add(RETENTION + " 要是 1 到 " + MAX_RETENTION_MONTHS + " 的整數，現在是「" + retention + "」");
        }

        // 不印出網址本身：JDBC 網址裡可能帶密碼
        String url = env.getOrDefault(URL, "");
        if (url.isBlank()) problems.add("沒有設 " + URL + "（資料庫的 JDBC 網址，jdbc:postgresql: 開頭）");
        else if (!url.startsWith("jdbc:postgresql:")) problems.add(URL + " 要是 jdbc:postgresql: 開頭：維護模式只支援 PostgreSQL");

        String user = env.getOrDefault(USER, "");
        if (user.isBlank()) problems.add("沒有設 " + USER + "（資料庫的擁有者帳號）");

        String password = env.getOrDefault(PASSWORD, "");
        if (password.isEmpty()) {
            Path file = secrets.resolve(PASSWORD);
            try {
                password = trimTrailingNewLine(Files.readString(file, StandardCharsets.UTF_8));
                if (password.isEmpty()) problems.add("擁有者密碼的祕密檔 " + file + " 是空的");
            } catch (NoSuchFileException e) {
                problems.add("讀不到擁有者密碼：沒有祕密檔 " + file + "，也沒有設 " + PASSWORD);
            } catch (AccessDeniedException e) {
                problems.add("讀不到擁有者密碼：沒有權限讀祕密檔 " + file);
            } catch (IOException e) {
                problems.add("讀不到擁有者密碼的祕密檔 " + file + "：" + e);
            }
        }

        if (!problems.isEmpty()) throw new Invalid(problems);
        return new MaintenanceSettings(url, user, password, months);
    }

    /** 只收半形數字；不是整數或超出範圍都回 0（不合格）。 */
    private static int parseMonths(String s) {
        if (!s.matches("[0-9]+")) return 0;
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** 跟 Spring 的 configtree 一樣：整個檔只有一行、結尾是換行時去掉那個換行，其他照原樣。 */
    static String trimTrailingNewLine(String s) {
        if (!s.endsWith("\n") || s.indexOf('\n') != s.length() - 1) return s;
        return s.substring(0, s.length() - (s.endsWith("\r\n") ? 2 : 1));
    }

    /** 用擁有者帳號開一條連線，設定見 {@link #connectionProperties()}。 */
    Connection connect() throws SQLException {
        return DriverManager.getConnection(url, connectionProperties());
    }

    /**
     * 簡單查詢協定（preferQueryMode=simple）讓語句日誌記成 statement: 加完整的 SQL；
     * 告訴驅動程式伺服器至少是 14 版（支援的最低版本），連線名稱就隨連線一起送，不會連上後再下一句 SET application_name
     * （那一句的日誌還沒有 app 名稱）。開 TCP keepalive，再加讀取逾時（{@link #SOCKET_TIMEOUT_SECONDS}）：
     * 資料庫的主機無聲消失時，keepalive 要等作業系統的預設（Linux 約 2 小時）才發現。
     */
    Properties connectionProperties() {
        Properties p = new Properties();
        p.setProperty("user", user);
        p.setProperty("password", password);
        p.setProperty("preferQueryMode", "simple");
        p.setProperty("ApplicationName", APPLICATION_NAME);
        p.setProperty("assumeMinServerVersion", "14");
        p.setProperty("tcpKeepAlive", "true");
        p.setProperty("socketTimeout", String.valueOf(SOCKET_TIMEOUT_SECONDS));
        return p;
    }

    /** 不把密碼印出來。 */
    @Override
    public String toString() {
        return "MaintenanceSettings[user=" + user + ", retentionMonths=" + retentionMonths + "]";
    }
}
