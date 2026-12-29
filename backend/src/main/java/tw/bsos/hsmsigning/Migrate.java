package tw.bsos.hsmsigning;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.function.Function;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;

/**
 * 一次性的 migration 指令（{@code java -jar app.jar migrate}）：用擁有者帳號跑完 Flyway 就結束，不啟動 Spring。
 * <p>
 * 擁有者帳號能改表結構、停用觸發器，所以只交給這個跑完就結束的程式；長駐的服務只拿應用程式帳號，
 * 對操作紀錄只能讀和新增（docs/design.md「實作說明」）。服務本身不帶 Flyway 的自動設定，不會自己跑 migration。
 * <p>
 * 設定跟服務一樣先看環境變數，沒有再讀 /run/secrets/ 底下同名的檔案：CUSTODY_DB_URL、CUSTODY_OWNER_USER、CUSTODY_OWNER_PASSWORD。
 */
public final class Migrate {
    static final String DB_URL = "CUSTODY_DB_URL", OWNER_USER = "CUSTODY_OWNER_USER", OWNER_PASSWORD = "CUSTODY_OWNER_PASSWORD";

    private Migrate() {}

    /** 指令本身：設定從環境變數與祕密檔讀，成功回 0，失敗印出原因回 1（不印密碼）。 */
    static int command(Path secretsDir) {
        try {
            Function<String, String> setting = name -> setting(name, System.getenv(name), secretsDir);
            MigrateResult result = run(setting.apply(DB_URL), setting.apply(OWNER_USER), setting.apply(OWNER_PASSWORD));
            System.out.println(result.migrationsExecuted == 0
                ? "migration 完成：已經是最新版（" + result.initialSchemaVersion + "），沒有要套用的"
                : "migration 完成：這次套用 " + result.migrationsExecuted + " 個，資料庫版本 " + result.targetSchemaVersion);
            return 0;
        } catch (RuntimeException e) {
            StringBuilder why = new StringBuilder("migration 失敗：" + e.getMessage());
            for (Throwable c = e.getCause(); c != null; c = c.getCause()) why.append("\n  原因：").append(c.getMessage());
            System.err.println(why);
            return 1;
        }
    }

    /** 跑到最新版；失敗丟例外，已經是最新就什麼都不做。 */
    public static MigrateResult run(String url, String user, String password) {
        Flyway flyway = Flyway.configure()
            .dataSource(url, user, password)
            .defaultSchema("custody")
            .locations("classpath:db/migration/common", "classpath:db/migration/" + vendor(url))
            .validateMigrationNaming(true)
            .outOfOrder(false)
            .load();
        MigrateResult result = flyway.migrate();
        // 找不到任何腳本時 Flyway 照樣回成功：jar 少了 db/migration 的話，服務會接著在空的資料庫上啟動，所以在這裡擋下。
        // 不算 Flyway 自己記的「建立 schema」這類標記，只算真的套用過的腳本
        if (Arrays.stream(flyway.info().applied()).allMatch(m -> m.getType().isSynthetic())) {
            throw new IllegalStateException("找不到 migration 腳本（db/migration/" + vendor(url) + "），jar 的打包不完整");
        }
        return result;
    }

    /** 腳本依資料庫分資料夾（db/migration/postgresql、sqlserver），從 JDBC 網址判斷。 */
    static String vendor(String url) {
        if (url.startsWith("jdbc:postgresql:")) return "postgresql";
        if (url.startsWith("jdbc:sqlserver:")) return "sqlserver";
        throw new IllegalArgumentException(DB_URL + " 要是 PostgreSQL（jdbc:postgresql:）或 SQL Server（jdbc:sqlserver:）的 JDBC 網址");
    }

    /** 環境變數有值就用；沒有就讀祕密檔，去掉結尾的換行（跟原本 migrate.sh 的 $(cat …) 一樣）；都沒有就停下來說是哪一個。 */
    static String setting(String name, String env, Path secretsDir) {
        if (env != null && !env.isEmpty()) return env;
        Path file = secretsDir.resolve(name);
        if (Files.isRegularFile(file)) {
            try {
                String value = Files.readString(file).replaceFirst("\\R+$", "");
                if (!value.isEmpty()) return value;
            } catch (IOException e) {
                throw new UncheckedIOException("讀不到 " + file, e);
            }
        }
        throw new IllegalStateException("沒有設定 " + name + "：放祕密檔 " + file + "，或給環境變數");
    }
}
