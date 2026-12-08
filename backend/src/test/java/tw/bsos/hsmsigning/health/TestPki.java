package tw.bsos.hsmsigning.health;

import java.math.BigInteger;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;

import org.bouncycastle.asn1.ASN1Encodable;
import org.bouncycastle.asn1.ASN1Encoding;
import org.bouncycastle.asn1.ASN1Integer;
import org.bouncycastle.asn1.ASN1Object;
import org.bouncycastle.asn1.DERBitString;
import org.bouncycastle.asn1.DERSequence;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.AlgorithmIdentifier;
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo;
import org.bouncycastle.asn1.x509.Time;
import org.bouncycastle.asn1.x509.V2TBSCertListGenerator;
import org.bouncycastle.asn1.x509.V3TBSCertificateGenerator;
import org.bouncycastle.asn1.x9.X9ObjectIdentifiers;

/** 測試用：產生指定效期的自簽憑證與撤銷清單（PEM），可以做出沒有 nextUpdate 的撤銷清單。私鑰只在記憶體。 */
final class TestPki {
    private TestPki() {}

    private static final AlgorithmIdentifier ECDSA_SHA256 = new AlgorithmIdentifier(X9ObjectIdentifiers.ecdsa_with_SHA256);
    private static final KeyPair KEY = generate();
    private static final X500Name ISSUER = new X500Name("CN=health check test CA");
    private static long serial = 1;

    private static KeyPair generate() {
        try {
            KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
            g.initialize(new ECGenParameterSpec("secp256r1"));
            return g.generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static synchronized String cert(Instant notBefore, Instant notAfter) {
        V3TBSCertificateGenerator g = new V3TBSCertificateGenerator();
        g.setSerialNumber(new ASN1Integer(BigInteger.valueOf(serial++)));
        g.setSignature(ECDSA_SHA256);
        g.setIssuer(ISSUER);
        g.setSubject(ISSUER);
        g.setStartDate(new Time(Date.from(notBefore)));
        g.setEndDate(new Time(Date.from(notAfter)));
        g.setSubjectPublicKeyInfo(SubjectPublicKeyInfo.getInstance(KEY.getPublic().getEncoded()));
        return pem("CERTIFICATE", signed(g.generateTBSCertificate()));
    }

    /** nextUpdate 給 null 就是沒有下次更新日的撤銷清單。 */
    static String crl(Instant thisUpdate, Instant nextUpdate) {
        V2TBSCertListGenerator g = new V2TBSCertListGenerator();
        g.setSignature(ECDSA_SHA256);
        g.setIssuer(ISSUER);
        g.setThisUpdate(new Time(Date.from(thisUpdate)));
        if (nextUpdate != null) g.setNextUpdate(new Time(Date.from(nextUpdate)));
        return pem("X509 CRL", signed(g.generateTBSCertList()));
    }

    private static byte[] signed(ASN1Object tbs) {
        try {
            Signature s = Signature.getInstance("SHA256withECDSA");
            s.initSign(KEY.getPrivate());
            s.update(tbs.getEncoded(ASN1Encoding.DER));
            return new DERSequence(new ASN1Encodable[] {tbs, ECDSA_SHA256, new DERBitString(s.sign())}).getEncoded(ASN1Encoding.DER);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String pem(String type, byte[] der) {
        return "-----BEGIN " + type + "-----\n" + Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(der) + "\n-----END " + type + "-----\n";
    }
}
