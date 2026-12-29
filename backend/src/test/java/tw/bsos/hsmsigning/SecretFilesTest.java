package tw.bsos.hsmsigning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 祕密資料夾的啟動前檢查：Podman 把沒放的祕密檔掛成空資料夾時不啟動。 */
class SecretFilesTest {
    @TempDir Path secrets;

    @Test
    void filesPassAndAMissingFolderIsNotChecked() throws Exception {
        Files.writeString(secrets.resolve("CUSTODY_APP_PASSWORD"), "App#Pass123");
        Files.writeString(secrets.resolve("CUSTODY_MAIL_SMTP_PASSWORD"), "");   // SMTP 不認證時放空檔
        assertThatCode(() -> SecretFiles.check(secrets)).doesNotThrowAnyException();
        assertThatCode(() -> SecretFiles.check(secrets.resolve("absent"))).doesNotThrowAnyException();
    }

    @Test
    void aSecretThatIsAFolderStopsStartupAndNamesEachOne() throws Exception {
        Files.writeString(secrets.resolve("CUSTODY_APP_PASSWORD"), "App#Pass123");
        Files.createDirectory(secrets.resolve("CUSTODY_HSM_PIN"));
        Files.createDirectory(secrets.resolve("CUSTODY_BACKUP_ADMIN_INITIAL_PASSWORD"));
        assertThatThrownBy(() -> SecretFiles.check(secrets))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("CUSTODY_BACKUP_ADMIN_INITIAL_PASSWORD、CUSTODY_HSM_PIN")
            .hasMessageContaining("放好祕密檔");
    }

    @Test
    void foldersThatAreNotOurSecretsAreIgnored() throws Exception {
        Files.createDirectory(secrets.resolve("rhsm"));                 // RHEL 系的 Podman 掛進來的訂閱資料夾
        Files.createDirectory(secrets.resolve("etc-pki-entitlement"));
        Files.createDirectory(secrets.resolve("..data"));               // Kubernetes 的祕密資料夾
        Files.writeString(secrets.resolve("CUSTODY_APP_PASSWORD"), "App#Pass123");
        assertThat(SecretFiles.folders(secrets)).isEmpty();
        assertThatCode(() -> SecretFiles.check(secrets)).doesNotThrowAnyException();
    }
}
