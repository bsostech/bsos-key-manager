package tw.bsos.hsmsigning.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** 驗證器 App 顯示的服務名稱（custody.admin.totp-issuer）。 */
class TotpIssuerTest {

    @Test
    void chineseIssuerIsPercentEncodedInLabelAndParameter() {
        assertThat(Totp.otpauthUri("私鑰保管服務", "admin", "ABC"))
            .startsWith("otpauth://totp/%E7%A7%81%E9%91%B0%E4%BF%9D%E7%AE%A1%E6%9C%8D%E5%8B%99:admin?")
            .contains("&issuer=%E7%A7%81%E9%91%B0%E4%BF%9D%E7%AE%A1%E6%9C%8D%E5%8B%99&");
    }

    @Test
    void blankOrColonIssuerRefusesToStart() {
        for (String bad : new String[] {"", "  ", "Bank:Admin"}) {
            assertThatThrownBy(() -> new AdminAuthService(null, null, null, null, null, null, null, bad))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("HSM_TOTP_ISSUER");
        }
    }
}
