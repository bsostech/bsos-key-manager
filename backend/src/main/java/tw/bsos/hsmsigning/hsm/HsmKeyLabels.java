package tw.bsos.hsmsigning.hsm;

import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * HSM 金鑰代號：&lt;前綴&gt;-&lt;客戶編號&gt;-&lt;序號&gt;，例如 KM-SIGN-IN-0001-1。前綴由設定 custody.hsm.key-label-prefix 決定。
 * 代號在建立簽名地址時存進資料庫，簽名用存下來的那個；改前綴只影響之後新建的金鑰。
 * 新增客戶時 HSM 裡已有同代號、資料庫卻沒登記的金鑰會被沿用，所以資料庫重建而 HSM 沒清時要換前綴（deploy/README.md）。
 */
@Component
public class HsmKeyLabels {
    static final String DEFAULT_PREFIX = "KM-SIGN";
    private static final Pattern PREFIX = Pattern.compile("^[A-Z0-9]+(-[A-Z0-9]+)*$");
    private static final int PREFIX_MAX = 32;

    private final String prefix;

    public HsmKeyLabels(@Value("${custody.hsm.key-label-prefix:" + DEFAULT_PREFIX + "}") String prefix) {
        if (prefix == null || prefix.length() > PREFIX_MAX || !PREFIX.matcher(prefix).matches()) {
            throw new IllegalStateException("custody.hsm.key-label-prefix 只收大寫英文、數字與連字號（不能在頭尾、不能連續），最多 " + PREFIX_MAX + " 字：" + prefix);
        }
        this.prefix = prefix;
    }

    public String of(String institutionCode, int seq) {
        if (institutionCode == null || institutionCode.isBlank() || seq < 1) throw new IllegalArgumentException("客戶編號不可為空，序號從 1 起");
        return prefix + "-" + institutionCode + "-" + seq;
    }
}
