package tw.bsos.hsmsigning.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigInteger;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tw.bsos.hsmsigning.hsm.Secp256k1;
import tw.bsos.hsmsigning.hsm.TestSigner;

/** 簽核鎖的簽法：固定的測試向量、常見錯誤、approvals 的格式與冪等指紋。不需要資料庫。 */
class SignLockApprovalsTest {
    static final JsonMapper JSON = JsonMapper.builder().build();
    /** Hardhat 公開的測試帳號 #1，只能用於測試（測試向量）。 */
    static final String LOCK_KEY = "0x59c6995e998f97a5a0044966f0945389dc9e86dae88c7a8412f4603b6b78690d";
    static final String LOCK_ADDRESS = "0x70997970c51812dc3a010c7d01b50e0d17dc79c8";
    static final String ADDRESS = "0x8c00acdc857a56a6a317ad15001dd4e33c658cab";
    static final String DIGEST = "0x0372d60ab27f89b043c1710e227d764d813900dc0fc08e4274e3da9cfbfaf142";
    static final String SIGN_HASH = "0xe63d5be52ed8d2a120e5c8c20e941234d88f40141da3e62643eed9c03b1e4e29";
    static final String SIGNATURE = "0xbeb0f6d1d26b4defd0dd42f4c46c1554e256f1c121243b5514103f62590437c44960a3da274fdd900ce70a4a3d9dd2fbeb2c5537737da8227d39cc939450c1ce1c";
    static final BigInteger N = new BigInteger("fffffffffffffffffffffffffffffffebaaedce6af48a03bbfd25e8cd0364141", 16);

    static JsonNode node(String json) {
        return JSON.readTree(json);
    }

    @Test
    void theSpecTestVectorReproduces() {
        byte[] message = Approvals.message(ADDRESS, DIGEST);
        assertThat(Secp256k1.toHex(message)).isEqualTo(ADDRESS + DIGEST.substring(2));
        assertThat(message).hasSize(52);
        assertThat(Secp256k1.toHex(Secp256k1.personalMessageHash(message))).isEqualTo(SIGN_HASH);
        TestSigner lock = new TestSigner(LOCK_KEY);
        assertThat(lock.address()).isEqualTo(LOCK_ADDRESS);
        assertThat(lock.signBytes(message)).as("與錢包（viem）簽出的逐位元組相同").isEqualTo(SIGNATURE);
        assertThat(Approvals.recover(List.of(SIGNATURE), ADDRESS, DIGEST)).containsExactly(LOCK_ADDRESS);
    }

    @Test
    void signingTheHexStringAsTextRecoversSomeoneElse() {
        // 常見錯誤：把 message 的 0x… 字串當文字簽（viem 的 signMessage({ message: '0x…' })）
        String wrong = new TestSigner(LOCK_KEY).signText(ADDRESS + DIGEST.substring(2));
        assertThat(wrong).isNotEqualTo(SIGNATURE);
        assertThat(Approvals.recover(List.of(wrong), ADDRESS, DIGEST)).containsExactly("0x8fe3bce57700a356098e54a00bf99ef70f3f8a6b");
    }

    @Test
    void anApprovalIsBoundToTheSigningAddressAndTheDigest() {
        String other = "0x" + "11".repeat(20);
        assertThat(Approvals.recover(List.of(SIGNATURE), other, DIGEST)).doesNotContain(LOCK_ADDRESS);
        assertThat(Approvals.recover(List.of(SIGNATURE), ADDRESS, "0x" + "22".repeat(32))).doesNotContain(LOCK_ADDRESS);
    }

    @Test
    void vMayBe27Or28Or0Or1AndHighSStillRecoversTheSameSigner() {
        String body = SIGNATURE.substring(0, 130);
        int v = Integer.parseInt(SIGNATURE.substring(130), 16);
        assertThat(Approvals.recover(List.of(body + "%02x".formatted(v - 27)), ADDRESS, DIGEST)).containsExactly(LOCK_ADDRESS);
        // 同一個簽章的另一種寫法（s 換成 N-s、v 翻轉）：還原出同一個人，計數時以位址去重
        BigInteger s = new BigInteger(SIGNATURE.substring(66, 130), 16);
        String flipped = SIGNATURE.substring(0, 66) + "%064x".formatted(N.subtract(s)) + "%02x".formatted(v == 27 ? 28 : 27);
        assertThat(Approvals.recover(List.of(flipped), ADDRESS, DIGEST)).containsExactly(LOCK_ADDRESS);
        assertThat(Approvals.approvedBy(Approvals.recover(List.of(SIGNATURE, flipped), ADDRESS, DIGEST), Set.of(LOCK_ADDRESS))).containsExactly(LOCK_ADDRESS);
    }

    @Test
    void signaturesThatCannotBeRecoveredAreRejected() {
        String body = SIGNATURE.substring(0, 130);
        for (String bad : List.of(body + "1d", body + "02", "0x" + "00".repeat(64) + "1b", SIGNATURE.substring(0, 66) + "00".repeat(32) + "1b",
            "0x" + "%064x".formatted(N) + SIGNATURE.substring(66))) {
            assertThatThrownBy(() -> Approvals.recover(List.of(SIGNATURE, bad), ADDRESS, DIGEST)).as(bad)
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.status()).isEqualTo(400);
                    assertThat(e.code()).isEqualTo("INVALID_LOCK_SIGNATURE");
                    assertThat(e.getMessage()).contains("approvals[1]");
                });
        }
    }

    @Test
    void theFormatIsCheckedNoMatterWhat() {
        assertThat(Approvals.parse(null)).isEmpty();
        assertThat(Approvals.parse(node("null"))).isEmpty();
        assertThat(Approvals.parse(node("[]"))).isEmpty();
        assertThat(Approvals.parse(node("[\"" + SIGNATURE.toUpperCase().replace("0X", "0x") + "\"]"))).containsExactly(SIGNATURE);
        StringBuilder eleven = new StringBuilder("[");
        for (int i = 0; i < 11; i++) eleven.append(i == 0 ? "" : ",").append('"').append(SIGNATURE).append('"');
        for (String bad : List.of("\"" + SIGNATURE + "\"", "{}", "[1]", "[null]", "[\"0x1234\"]", "[\"" + SIGNATURE.substring(2) + "\"]",
            "[\"" + SIGNATURE + "00\"]", "[\"0x" + "zz".repeat(65) + "\"]", eleven + "]")) {
            assertThatThrownBy(() -> Approvals.parse(node(bad))).as(bad)
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("INVALID_LOCK_SIGNATURE"));
        }
        assertThat(Approvals.parse(node(eleven.substring(0, eleven.lastIndexOf(",")) + "]"))).hasSize(10);
    }

    @Test
    void theIdempotencyFingerprintIgnoresOrderAndCase() {
        String a = SIGNATURE, b = new TestSigner(LOCK_KEY).signText("other");
        assertThat(Approvals.fingerprint(List.of())).isNull();
        assertThat(Approvals.fingerprint(List.of(a, b))).isEqualTo(Approvals.fingerprint(List.of(b, a))).hasSize(64);
        assertThat(Approvals.fingerprint(Approvals.parse(node("[\"" + a.toUpperCase().replace("0X", "0x") + "\"]")))).isEqualTo(Approvals.fingerprint(List.of(a)));
        assertThat(Approvals.fingerprint(List.of(a))).isNotEqualTo(Approvals.fingerprint(List.of(a, b)));
    }

    @Test
    void onlyRegisteredDistinctSignersAreApprovedSortedByAddress() {
        assertThat(Approvals.approvedBy(List.of("0xbb", "0xaa", "0xbb", "0xcc"), Set.of("0xaa", "0xbb"))).containsExactly("0xaa", "0xbb");
        assertThat(Approvals.approvedBy(List.of("0xcc"), Set.of("0xaa"))).isEmpty();
    }
}
