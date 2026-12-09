package tw.bsos.hsmsigning.maintenance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 維護模式的設定檢查：只看環境變數與祕密檔，不連資料庫。 */
class MaintenanceSettingsTest {
    @TempDir Path secrets;

    static Map<String, String> valid() {
        Map<String, String> env = new HashMap<>();
        env.put("CUSTODY_DB_URL", "jdbc:postgresql://172.30.2.40:5432/custody");
        env.put("CUSTODY_OWNER_USER", "custody_owner");
        env.put("CUSTODY_OWNER_PASSWORD", "Owner#Pass123");
        return env;
    }

    MaintenanceSettings.Invalid invalid(Map<String, String> env) {
        return catchThrowableOfType(MaintenanceSettings.Invalid.class, () -> MaintenanceSettings.load(env, secrets));
    }

    @Test
    void theConnectionKeepsAliveAndGivesUpWhenTheDatabaseStopsAnsweringForTenMinutes() throws Exception {
        assertThat(MaintenanceSettings.load(valid(), secrets).connectionProperties())
            .containsEntry("socketTimeout", "600").containsEntry("tcpKeepAlive", "true");
    }

    @Test
    void retentionDefaultsToSixtyMonths() throws Exception {
        assertThat(MaintenanceSettings.load(valid(), secrets).retentionMonths()).isEqualTo(60);
        Map<String, String> env = valid();
        env.put("HSM_CALL_LOG_RETENTION_MONTHS", "");
        assertThat(MaintenanceSettings.load(env, secrets).retentionMonths()).as("compose 帶空字串也是預設").isEqualTo(60);
        env.put("HSM_CALL_LOG_RETENTION_MONTHS", "1");
        assertThat(MaintenanceSettings.load(env, secrets).retentionMonths()).isEqualTo(1);
    }

    @Test
    void retentionMustBeAWholeNumberFromOneToTwelveHundred() throws Exception {
        Map<String, String> max = valid();
        max.put("HSM_CALL_LOG_RETENTION_MONTHS", "1200");
        assertThat(MaintenanceSettings.load(max, secrets).retentionMonths()).isEqualTo(1200);
        for (String bad : new String[] {"0", "-1", "abc", "1.5", " 6", "6 ", "６", "1201", "99999999999"}) {
            Map<String, String> env = valid();
            env.put("HSM_CALL_LOG_RETENTION_MONTHS", bad);
            assertThat(invalid(env).problems()).as(bad).containsExactly("HSM_CALL_LOG_RETENTION_MONTHS 要是 1 到 1200 的整數，現在是「" + bad + "」");
        }
    }

    @Test
    void onlyPostgresqlUrlsAreAcceptedAndTheUrlIsNotPrinted() {
        Map<String, String> env = valid();
        env.put("CUSTODY_DB_URL", "jdbc:sqlserver://db:1433;databaseName=custody;password=secret");
        MaintenanceSettings.Invalid e = invalid(env);
        assertThat(e.problems()).containsExactly("CUSTODY_DB_URL 要是 jdbc:postgresql: 開頭：維護模式只支援 PostgreSQL");
        assertThat(e.getMessage()).doesNotContain("secret");
        env.remove("CUSTODY_DB_URL");
        assertThat(invalid(env).problems()).containsExactly("沒有設 CUSTODY_DB_URL（資料庫的 JDBC 網址，jdbc:postgresql: 開頭）");
    }

    @Test
    void theOwnerAccountIsRequired() {
        Map<String, String> env = valid();
        env.remove("CUSTODY_OWNER_USER");
        assertThat(invalid(env).problems()).containsExactly("沒有設 CUSTODY_OWNER_USER（資料庫的擁有者帳號）");
    }

    @Test
    void thePasswordComesFromTheEnvironmentFirstThenTheSecretFileLikeTheBackend() throws Exception {
        Map<String, String> env = valid();
        env.remove("CUSTODY_OWNER_PASSWORD");
        assertThat(invalid(env).problems()).containsExactly(
            "讀不到擁有者密碼：沒有祕密檔 " + secrets.resolve("CUSTODY_OWNER_PASSWORD") + "，也沒有設 CUSTODY_OWNER_PASSWORD");

        Path file = secrets.resolve("CUSTODY_OWNER_PASSWORD");
        Files.writeString(file, "from-file\n");
        assertThat(MaintenanceSettings.load(env, secrets).password()).as("只有一行時去掉結尾的換行，同 configtree").isEqualTo("from-file");
        Files.writeString(file, "from-file\r\n");
        assertThat(MaintenanceSettings.load(env, secrets).password()).isEqualTo("from-file");
        Files.writeString(file, "two\nlines\n");
        assertThat(MaintenanceSettings.load(env, secrets).password()).as("多行就照原樣").isEqualTo("two\nlines\n");

        env.put("CUSTODY_OWNER_PASSWORD", "from-env");
        assertThat(MaintenanceSettings.load(env, secrets).password()).as("環境變數優先").isEqualTo("from-env");

        env.remove("CUSTODY_OWNER_PASSWORD");
        Files.writeString(file, "\n");
        assertThat(invalid(env).problems()).containsExactly("擁有者密碼的祕密檔 " + file + " 是空的");

        Files.writeString(file, "x");
        Files.setPosixFilePermissions(file, Set.of());
        try {
            // 以 root 跑測試時權限擋不住，這一段略過
            if (!Files.isReadable(file)) {
                assertThat(invalid(env).problems()).containsExactly("讀不到擁有者密碼：沒有權限讀祕密檔 " + file);
            }
        } finally {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        }
    }

    @Test
    void everyWrongSettingIsListedAndThePasswordNeverShowsUp() throws Exception {
        Map<String, String> env = Map.of("HSM_CALL_LOG_RETENTION_MONTHS", "0");
        assertThat(invalid(env).problems()).hasSize(4);
        assertThat(MaintenanceSettings.load(valid(), secrets).toString()).doesNotContain("Owner#Pass123");
    }
}
