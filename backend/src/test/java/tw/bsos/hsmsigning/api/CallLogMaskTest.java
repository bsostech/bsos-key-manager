package tw.bsos.hsmsigning.api;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class CallLogMaskTest {
    static final String KEY = "ak_live_4yw6" + "0123456789abcdefghjkmnpqrstvwxyz" + "3kvj", CODE = "ACT-7K3M-9QWE-2XRT-5BNV";

    @Test
    void fullOrTruncatedSecretsAreMasked() {
        assertThat(CallLogMask.secrets("找不到 GET /v1/api-keys/" + KEY)).isEqualTo("找不到 GET /v1/api-keys/ak_live_4yw6…");
        assertThat(CallLogMask.secrets(KEY.substring(0, 30))).as("被截短的").isEqualTo("ak_live_4yw6…");
        assertThat(CallLogMask.secrets("{\"a\":\"" + CODE + "\",\"b\":\"x\\n" + CODE.toLowerCase() + "\"}")).isEqualTo("{\"a\":\"ACT-…\",\"b\":\"x\\nACT-…\"}");
        assertThat(CallLogMask.secrets(null)).isNull();
    }

    @Test
    void secretsInAnUndecodedUrlAreMasked() {
        for (String before : new String[] {"%20", "%0A", "%2F", "%3d", "%2520"}) {
            assertThat(CallLogMask.secrets("/v1/x" + before + CODE)).isEqualTo("/v1/x" + before + "ACT-…");
            assertThat(CallLogMask.secrets("/v1/x" + before + KEY + "%20")).isEqualTo("/v1/x" + before + "ak_live_4yw6…%20");
        }
        for (String dash : new String[] {"%2D", "%2d", "%252D"}) {
            assertThat(CallLogMask.secrets("/v1/" + CODE.replace("-", dash))).isEqualTo("/v1/ACT-…");
        }
        for (String underscore : new String[] {"%5F", "%5f", "%255F"}) {
            assertThat(CallLogMask.secrets("/v1/" + KEY.replace("_", underscore))).isEqualTo("/v1/ak_live_4yw6…".replace("_", underscore));
        }
        assertThat(CallLogMask.secrets("\\u000b" + CODE)).as("JSON 的 u 跳脫").isEqualTo("\\u000bACT-…");
    }

    @Test
    void nulCharactersAreMadeVisibleWithoutHidingASecretFromTheMask() {
        assertThat(CallLogMask.secrets("ORD\0-7")).isEqualTo("ORD␀-7");
        assertThat(CallLogMask.secrets("\0" + CODE + "\0")).isEqualTo("␀ACT-…␀");
        assertThat(CallLogMask.secrets("x\0" + KEY + "\0")).isEqualTo("x␀ak_live_4yw6…␀");
    }

    @Test
    void hintsAndOrdinaryReferencesAreLeftAlone() {
        for (String s : new String[] {"ak_live_4yw6…3kvj", "ACT-…5BNV", "ACT-2026-0001-0002-0003", "CONTRACT-7K3M-9QWE-2XRT-5BNV", "ORD-20260930-001", "0x" + "ab".repeat(65)}) {
            assertThat(CallLogMask.secrets(s)).isEqualTo(s);
        }
    }

    @Test
    void onlyTheNoteOfASignLockAddressIsRemovedFromAChangeSummary() {
        assertThat(CallLogMask.changeSummary("sign-lock-key-remove", "移除簽核鎖位址 0xab（王小明（財務））")).isEqualTo("移除簽核鎖位址 0xab（已遮罩）");
        assertThat(CallLogMask.changeSummary("sign-lock-key-remove", "移除簽核鎖位址 0xab")).isEqualTo("移除簽核鎖位址 0xab");
        assertThat(CallLogMask.changeSummary("sign-lock-disable", "關閉簽核鎖（簽名地址 0x12…34）")).isEqualTo("關閉簽核鎖（簽名地址 0x12…34）");
    }
}
