package tw.bsos.hsmsigning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** migrate 指令讀設定、選腳本資料夾的規則；實際建表由兩家資料庫的 SchemaTest 測（測試的結構就是它建的）。 */
class MigrateTest {
    @TempDir Path secrets;

    @Test
    void theScriptFolderFollowsTheJdbcUrl() {
        assertThat(Migrate.vendor("jdbc:postgresql://db:5432/custody")).isEqualTo("postgresql");
        assertThat(Migrate.vendor("jdbc:sqlserver://db:1433;databaseName=custody")).isEqualTo("sqlserver");
        assertThatThrownBy(() -> Migrate.vendor("jdbc:h2:mem:x"))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("CUSTODY_DB_URL");
    }

    @Test
    void theEnvironmentWinsOverTheSecretFile() throws Exception {
        Files.writeString(secrets.resolve("CUSTODY_OWNER_PASSWORD"), "from-file");
        assertThat(Migrate.setting("CUSTODY_OWNER_PASSWORD", "from-env", secrets)).isEqualTo("from-env");
    }

    @Test
    void theSecretFileIsReadWithoutItsTrailingNewline() throws Exception {
        Files.writeString(secrets.resolve("CUSTODY_OWNER_PASSWORD"), "Owner#Pass 123\r\n\n");
        assertThat(Migrate.setting("CUSTODY_OWNER_PASSWORD", null, secrets)).isEqualTo("Owner#Pass 123");
        assertThat(Migrate.setting("CUSTODY_OWNER_PASSWORD", "", secrets)).as("空的環境變數當作沒設").isEqualTo("Owner#Pass 123");
    }

    @Test
    void aMissingOrEmptySettingNamesItself() throws Exception {
        assertThatThrownBy(() -> Migrate.setting("CUSTODY_OWNER_USER", null, secrets))
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("CUSTODY_OWNER_USER");
        Files.writeString(secrets.resolve("CUSTODY_OWNER_PASSWORD"), "\n");
        assertThatThrownBy(() -> Migrate.setting("CUSTODY_OWNER_PASSWORD", null, secrets))
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("CUSTODY_OWNER_PASSWORD");
    }
}
