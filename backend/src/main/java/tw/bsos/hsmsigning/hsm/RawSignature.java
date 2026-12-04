package tw.bsos.hsmsigning.hsm;

import java.math.BigInteger;

/** HSM 回傳的原始 ECDSA 簽章，s 可能在高值那一半。 */
public record RawSignature(BigInteger r, BigInteger s) {}
