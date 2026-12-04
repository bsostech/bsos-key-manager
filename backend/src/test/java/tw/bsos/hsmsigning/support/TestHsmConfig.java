package tw.bsos.hsmsigning.support;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

import tw.bsos.hsmsigning.hsm.FakeHsm;

/** 簽名測試用：把記憶體裡的 FakeHsm 當成 HSM 接上（正式程式碼沒有軟體 HSM）。 */
@TestConfiguration
public class TestHsmConfig {
    @Bean
    public FakeHsm fakeHsm() {
        return new FakeHsm();
    }
}
