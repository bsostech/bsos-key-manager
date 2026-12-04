package tw.bsos.hsmsigning.hsm;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 簽名與後台（新增客戶、變更地址）共用同一個 HSM 介接物件。沒有設定 HSM（沒有 {@link HsmClient} 的 bean）時這個 bean 是空的，
 * 呼叫端各自回 503 HSM_UNAVAILABLE，服務照常啟動；主程式不含軟體 HSM，測試用假 HSM。
 */
@Configuration
class HsmConfig {
    private static final Logger LOG = LoggerFactory.getLogger(HsmConfig.class);

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "custody.hsm.pkcs11.library")
    Pkcs11HsmClient pkcs11HsmClient(@Value("${custody.hsm.pkcs11.library}") String library,
                                    @Value("${custody.hsm.pkcs11.slot:0}") long slot,
                                    @Value("${custody.hsm.pkcs11.pin:}") String pin) {
        LOG.info("HSM：PKCS#11 函式庫 {}，slot {}（第一次用到時才連線）", library, slot);
        return new Pkcs11HsmClient(library, slot, pin.toCharArray());
    }

    @Bean(destroyMethod = "close")
    HsmService hsmService(ObjectProvider<HsmClient> client) {
        HsmClient c = client.getIfAvailable();
        if (c == null) {
            LOG.warn("沒有設定 HSM：簽名、新增客戶、變更地址會回 503 HSM_UNAVAILABLE（設 custody.hsm.pkcs11.library 才接 HSM）");
            return null;
        }
        return new HsmService(c);
    }
}
