package tw.bsos.hsmsigning.hsm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigInteger;
import java.security.MessageDigest;
import java.time.Duration;

import org.bouncycastle.crypto.params.ECPublicKeyParameters;
import org.bouncycastle.crypto.signers.ECDSASigner;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class HsmServiceTest {
    // 私鑰 1 對應公鑰 G，地址是公開的測試向量
    static final String ADDRESS_OF_PRIVATE_KEY_ONE = "0x7e5f4552091a69125d5dfcb7b8c2659029395bdf";
    static final BigInteger HALF_N = FakeHsm.CURVE.getN().shiftRight(1);

    final FakeHsm hsm = new FakeHsm();
    final HsmService service = new HsmService(hsm, Duration.ofSeconds(2));

    @AfterEach
    void closeService() {
        service.close();
    }

    static byte[] digest(String text) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(text.getBytes());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void generatedKeyReturnsTheEthereumAddressOfItsPublicKey() {
        hsm.importKey("KM-SIGN-IN-0001-1", BigInteger.ONE);
        HsmKey key = service.getKey("KM-SIGN-IN-0001-1");
        assertThat(key.address()).isEqualTo(ADDRESS_OF_PRIVATE_KEY_ONE);
        assertThat(key.publicKey()).startsWith("0x04").hasSize(2 + 130);
    }

    @Test
    void generateKeyThenGetKeyGiveTheSameKey() {
        HsmKey created = service.generateKey("KM-SIGN-IN-0002-1");
        assertThat(created.address()).matches("0x[0-9a-f]{40}");
        assertThat(service.getKey("KM-SIGN-IN-0002-1")).isEqualTo(created);
    }

    @Test
    void getKeyOfUnknownLabelFails() {
        assertThatThrownBy(() -> service.getKey("KM-SIGN-NONE-1")).isInstanceOf(HsmKeyNotFoundException.class);
    }

    @Test
    void signatureIsLowSAndRecoversToTheSigningAddress() {
        HsmKey key = service.generateKey("KM-SIGN-IN-0003-1");
        // 假 HSM 約一半回 high-s，跑多次確保兩種都遇到
        for (int i = 0; i < 40; i++) {
            byte[] digest = digest("digest-" + i);
            Signature sig = service.sign(key.label(), digest, key.publicKey());

            BigInteger s = new BigInteger(1, Secp256k1.fromHex(sig.s()));
            assertThat(s).as("low-s").isLessThanOrEqualTo(HALF_N);
            assertThat(Secp256k1.recoverAddress(digest, sig)).isEqualTo(key.address());

            // 另外用標準 ECDSA 驗證 (r, s)，不依賴恢復碼的計算
            ECDSASigner verifier = new ECDSASigner();
            verifier.init(false, new ECPublicKeyParameters(FakeHsm.CURVE.getCurve().decodePoint(Secp256k1.fromHex(key.publicKey())),
                new org.bouncycastle.crypto.params.ECDomainParameters(FakeHsm.CURVE.getCurve(), FakeHsm.CURVE.getG(), FakeHsm.CURVE.getN(), FakeHsm.CURVE.getH())));
            assertThat(verifier.verifySignature(digest, new BigInteger(1, Secp256k1.fromHex(sig.r())), s)).isTrue();
        }
    }

    @Test
    void signatureFollowsTheDocumentedFormat() {
        HsmKey key = service.generateKey("KM-SIGN-IN-0004-1");
        Signature sig = service.sign(key.label(), digest("format"), key.publicKey());
        assertThat(sig.r()).matches("0x[0-9a-f]{64}");
        assertThat(sig.s()).matches("0x[0-9a-f]{64}");
        assertThat(sig.v()).isIn(27, 28);
        assertThat(sig.yParity()).isEqualTo(sig.v() - 27).isIn(0, 1);
        assertThat(sig.hex()).matches("0x[0-9a-f]{130}");
        String vByte = "%02x".formatted(sig.v());
        assertThat(sig.hex()).isEqualTo(sig.r() + sig.s().substring(2) + vByte);
    }

    @Test
    void digestMustBe32Bytes() {
        HsmKey key = service.generateKey("KM-SIGN-IN-0005-1");
        assertThatThrownBy(() -> service.sign(key.label(), new byte[31], key.publicKey())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.sign(key.label(), new byte[33], key.publicKey())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void signatureValuesOutsideOneToNMinusOneAreReportedAsAnHsmFault() {
        HsmKey key = service.generateKey("KM-SIGN-IN-0007-1");
        BigInteger n = FakeHsm.CURVE.getN();
        for (RawSignature bad : new RawSignature[] {new RawSignature(BigInteger.ZERO, BigInteger.ONE), new RawSignature(BigInteger.ONE, BigInteger.ZERO),
                new RawSignature(n, BigInteger.ONE), new RawSignature(BigInteger.ONE, n)}) {
            assertThatThrownBy(() -> Secp256k1.encode(bad, digest("x"), Secp256k1.fromHex(key.publicKey())))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("HSM 回傳的簽章值異常");
        }
    }

    @Test
    void signatureThatDoesNotBelongToTheRegisteredKeyIsRejected() {
        HsmKey key = service.generateKey("KM-SIGN-IN-0006-1");
        HsmKey other = service.generateKey("KM-SIGN-IN-0006-2");
        assertThatThrownBy(() -> service.sign(key.label(), digest("x"), other.publicKey())).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void healthRemembersWhatTheHsmReports() {
        assertThat(service.info()).isNull();
        service.health();
        assertThat(service.info()).isEqualTo(FakeHsm.INFO);
        hsm.down = true;
        assertThatThrownBy(service::health).isInstanceOf(HsmUnavailableException.class);
        assertThat(service.info()).as("連不上時保留上次的值").isEqualTo(FakeHsm.INFO);
    }

    @Test
    void hsmThatIsDownFailsWithAClearError() {
        hsm.down = true;
        assertThatThrownBy(service::health).isInstanceOf(HsmUnavailableException.class);
        assertThatThrownBy(() -> service.generateKey("KM-SIGN-IN-0007-1")).isInstanceOf(HsmUnavailableException.class);
    }

    @Test
    void hsmThatDoesNotAnswerFailsWithinTheTimeout() {
        HsmKey key = service.generateKey("KM-SIGN-IN-0008-1");
        HsmService fast = new HsmService(hsm, Duration.ofMillis(300));
        hsm.beforeSign = () -> {
            try {
                Thread.sleep(10_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        long start = System.nanoTime();
        assertThatThrownBy(() -> fast.sign(key.label(), digest("slow"), key.publicKey())).isInstanceOf(HsmUnavailableException.class);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(2));
    }

    @Test
    void closedServiceRefusesCallsAndInterruptsPendingOnes() throws Exception {
        HsmKey key = service.generateKey("KM-SIGN-IN-0009-1");
        java.util.concurrent.atomic.AtomicBoolean interrupted = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.CountDownLatch started = new java.util.concurrent.CountDownLatch(1);
        hsm.beforeSign = () -> {
            started.countDown();
            try {
                Thread.sleep(10_000);
            } catch (InterruptedException e) {
                interrupted.set(true);
            }
        };
        HsmService slow = new HsmService(hsm, Duration.ofSeconds(30));
        Thread caller = Thread.ofVirtual().start(() -> {
            try {
                slow.sign(key.label(), digest("pending"), key.publicKey());
            } catch (RuntimeException ignored) {
                // 關閉時被中斷，這裡不關心結果
            }
        });
        assertThat(started.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();

        slow.close();
        caller.join(2000);

        assertThat(interrupted.get()).as("等待中的請求被中斷").isTrue();
        assertThatThrownBy(slow::health).isInstanceOf(HsmUnavailableException.class).hasMessageContaining("已關閉");
    }

    @Test
    void defaultTimeoutIsFiveSeconds() {
        assertThat(HsmService.DEFAULT_TIMEOUT).isEqualTo(Duration.ofSeconds(5));
        try (HsmService withDefault = new HsmService(hsm)) {
            assertThat(withDefault.generateKey("KM-SIGN-IN-0010-1").address()).matches("0x[0-9a-f]{40}");
        }
    }

    @Test
    void keyLabelHasPrefixCustomerCodeAndSequence() {
        HsmKeyLabels labels = new HsmKeyLabels(HsmKeyLabels.DEFAULT_PREFIX);
        assertThat(labels.of("IN-0001", 1)).isEqualTo("KM-SIGN-IN-0001-1");
        assertThatThrownBy(() -> labels.of("IN-0001", 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> labels.of(" ", 1)).isInstanceOf(IllegalArgumentException.class);
        assertThat(new HsmKeyLabels("ACME-SIGN2").of("IN-0001", 2)).as("前綴可以設定").isEqualTo("ACME-SIGN2-IN-0001-2");
        for (String bad : new String[] {"", "km-sign", "KM_SIGN", "-KM", "KM-", "KM--SIGN", "A".repeat(33)}) {
            assertThatThrownBy(() -> new HsmKeyLabels(bad)).as(bad).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void thePairCheckPassesForAKeyThatSignsForItsPublicKey() {
        service.generateKey("KM-SIGN-IN-0090-1");
        service.requireKeyPair(service.getKey("KM-SIGN-IN-0090-1"));
    }

    @Test
    void thePairCheckNamesWhyAKeyCannotBeReused() {
        String missing = "KM-SIGN-IN-0091-1", mismatch = "KM-SIGN-IN-0092-1", unsignable = "KM-SIGN-IN-0093-1";
        service.generateKey(missing);
        hsm.publicKeyOnlyLabels.add(missing);
        service.generateKey(mismatch);
        hsm.mismatchedPublicKeys.put(mismatch, hsm.generateKey("KM-SIGN-OTHER-0092"));
        service.generateKey(unsignable);
        hsm.unsignableLabels.add(unsignable);
        HsmKey mismatchKey = service.getKey(mismatch);
        assertThatThrownBy(() -> service.requireKeyPair(mismatchKey)).hasMessage("HSM 金鑰代號 " + mismatch + " 的私鑰與公鑰不是同一對");
        assertThat(reasonFor(missing)).isEqualTo(HsmKeyPairException.Reason.PRIVATE_KEY_MISSING);
        assertThat(reasonFor(mismatch)).isEqualTo(HsmKeyPairException.Reason.MISMATCH);
        assertThat(reasonFor(unsignable)).isEqualTo(HsmKeyPairException.Reason.NOT_SIGNABLE);
    }

    @Test
    void aSignatureOutOfRangeIsAnHsmFaultNotAMismatch() {
        service.generateKey("KM-SIGN-IN-0094-1");
        hsm.brokenSignatureLabels.add("KM-SIGN-IN-0094-1");
        HsmKey key = service.getKey("KM-SIGN-IN-0094-1");
        assertThatThrownBy(() -> service.requireKeyPair(key)).isInstanceOf(HsmUnavailableException.class).hasMessageContaining("r、s");
    }

    private HsmKeyPairException.Reason reasonFor(String label) {
        HsmKey key = service.getKey(label);
        try {
            service.requireKeyPair(key);
        } catch (HsmKeyPairException e) {
            return e.reason();
        }
        throw new AssertionError("沒有拒絕 " + label);
    }
}
