package tw.bsos.hsmsigning.health;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class SystemHealthConfigTest {

    @Test
    void adminCertIsCheckedOnlyWhenItIsAnotherFile() {
        // compose 的預設：後台跟客戶 API 共用 server-ip
        assertThat(SystemHealthConfig.separateFile("/opt/hsm/config/tls/server-ip.crt", "/opt/hsm/config/tls/server-ip.crt")).isFalse();
        assertThat(SystemHealthConfig.separateFile(" /opt/hsm/config/tls/./server-ip.crt", "/opt/hsm/config/tls/server-ip.crt ")).isFalse();
        assertThat(SystemHealthConfig.separateFile("/opt/hsm/config/tls/admin.crt", "/opt/hsm/config/tls/server-ip.crt")).isTrue();
        assertThat(SystemHealthConfig.separateFile("/opt/hsm/config/tls/admin.crt", "")).isTrue();
        assertThat(SystemHealthConfig.separateFile("", "/opt/hsm/config/tls/server-ip.crt")).isFalse();
        assertThat(SystemHealthConfig.separateFile(" ", "")).isFalse();
    }
}
