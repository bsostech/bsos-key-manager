package tw.bsos.hsmsigning.admin;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.Test;

import tw.bsos.hsmsigning.hsm.TestSigner;

/** 新增簽核鎖位址的持有證明：五行逐字、欄位、簽名者，沒有期限。不需要資料庫。 */
class SignLockBindingTest {
    static final TestSigner LOCK = new TestSigner("0x59c6995e998f97a5a0044966f0945389dc9e86dae88c7a8412f4603b6b78690d");
    static final String CODE = "IN-0001", ADDRESS = "0x8c00acdc857a56a6a317ad15001dd4e33c658cab";
    static final String NONCE = "9f3a1c07b2e45d68";

    static String text(String code, String address, String lock, String nonce) {
        return String.join("\n", "Key Manager sign-lock binding", "Customer: " + code, "Address: " + address, "Lock: " + lock, "Nonce: " + nonce);
    }

    /** 綁定文字的範例 */
    static String text() {
        return text(CODE, ADDRESS, LOCK.address(), NONCE);
    }

    static void verify(String challenge, String signature) {
        SignLockAdminService.verifyBinding(challenge, signature, CODE, ADDRESS, LOCK.address());
    }

    static void rejected(String challenge, String signature) {
        assertThatThrownBy(() -> verify(challenge, signature)).as(challenge)
            .isInstanceOfSatisfying(AdminException.class, e -> {
                if (!e.code().equals("LOCK_PROOF_INVALID") || e.status() != 400) throw new AssertionError(e.code() + " " + e.getMessage());
            });
    }

    @Test
    void theSpecExampleIsAccepted() {
        String ok = text();
        assertThatCode(() -> verify(ok, LOCK.signText(ok))).doesNotThrowAnyException();
    }

    @Test
    void aDeadlineLineIsNotPartOfTheFormat() {
        String withDeadline = text() + "\nDeadline: 2026-11-20T03:10:00Z";
        rejected(withDeadline, LOCK.signText(withDeadline));
    }

    @Test
    void everyLineMustMatchExactly() {
        String ok = text();
        List<String> bad = List.of(
            ok + "\n",
            ok.replace("\n", "\r\n"),
            ok.replace("Key Manager", "key manager"),
            text("IN-0002", ADDRESS, LOCK.address(), NONCE),
            text(CODE, "0x" + "11".repeat(20), LOCK.address(), NONCE),
            text(CODE, ADDRESS.toUpperCase().replace("0X", "0x"), LOCK.address(), NONCE),
            text(CODE, ADDRESS, "0x" + "22".repeat(20), NONCE),
            text(CODE, ADDRESS, LOCK.address(), "9F3A1C07B2E45D68"),
            text(CODE, ADDRESS, LOCK.address(), "9f3a1c07b2e45d6"),
            text(CODE, ADDRESS, LOCK.address(), ""),
            "",
            "Key Manager sign-lock binding");
        for (String t : bad) rejected(t, LOCK.signText(t));
    }

    @Test
    void theSignatureMustRecoverToTheLockAddress() {
        String ok = text();
        rejected(ok, TestSigner.random().signText(ok));
        rejected(ok, LOCK.signText(ok + " "));
        rejected(ok, LOCK.signBytes(ok.getBytes(java.nio.charset.StandardCharsets.UTF_8)).substring(0, 130));
        rejected(ok, "0x" + "00".repeat(65));
        rejected(ok, null);
        rejected(null, LOCK.signText(ok));
    }
}
