package tw.bsos.hsmsigning.api;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

import tools.jackson.databind.JsonNode;
import tw.bsos.hsmsigning.hsm.Secp256k1;
import tw.bsos.hsmsigning.signlock.SignLockStore;

/**
 * POST /v1/sign 的 approvals（簽核鎖簽章）：格式檢查、還原簽名者、算放行的位址、算冪等比對用的指紋。
 * 簽核人員以 EIP-191（personal_sign）簽「簽名地址 20 bytes 接上摘要 32 bytes」共 52 bytes 的原始位元組。
 * 格式一律檢查；還原簽名者只在地址要求簽核鎖時、冪等檢查之後才做。
 */
final class Approvals {
    static final int MAX = SignLockStore.MAX_APPROVALS;
    private static final Pattern SIGNATURE = Pattern.compile("^0x[0-9a-fA-F]{130}$");
    private static final HexFormat HEX = HexFormat.of();

    private Approvals() {}

    static List<String> parse(JsonNode approvals) {
        if (approvals == null || approvals.isNull()) return List.of();
        if (!approvals.isArray()) throw invalid("approvals 需為簽章字串的陣列");
        if (approvals.size() > MAX) throw invalid("approvals 最多 " + MAX + " 個");
        List<String> out = new ArrayList<>();
        for (int i = 0; i < approvals.size(); i++) {
            JsonNode n = approvals.get(i);
            if (!n.isString() || !SIGNATURE.matcher(n.asString()).matches()) throw invalid("approvals[" + i + "] 需為 0x 開頭的 65 bytes 十六進位簽章");
            out.add(n.asString().toLowerCase());
        }
        return out;
    }

    /** 簽核鎖簽的內容：簽名地址（20 bytes）接上摘要（32 bytes）。兩個參數都是已檢查過格式的 0x 十六進位。 */
    static byte[] message(String address, String digest) {
        byte[] a = Secp256k1.fromHex(address), d = Secp256k1.fromHex(digest);
        byte[] m = new byte[a.length + d.length];
        System.arraycopy(a, 0, m, 0, a.length);
        System.arraycopy(d, 0, m, a.length, d.length);
        return m;
    }

    /** 逐一還原簽名者（小寫地址，順序同請求）。v 不合法、r 或 s 超出範圍、還原不出公鑰：400 INVALID_LOCK_SIGNATURE。 */
    static List<String> recover(List<String> signatures, String address, String digest) {
        return recoverPersonal(signatures, message(address, digest));
    }

    /** 對任意訊息的 EIP-191 簽名逐一還原簽名者（提早同意待生效的變更也用它）。錯誤同 {@link #recover}。 */
    static List<String> recoverPersonal(List<String> signatures, byte[] message) {
        byte[] hash = Secp256k1.personalMessageHash(message);
        List<String> signers = new ArrayList<>();
        for (int i = 0; i < signatures.size(); i++) {
            try {
                signers.add(Secp256k1.recoverSigner(hash, Secp256k1.fromHex(signatures.get(i))));
            } catch (IllegalArgumentException e) {
                throw invalid("approvals[" + i + "] 無法還原簽名者");
            }
        }
        return signers;
    }

    static List<String> approvedBy(List<String> signers, Set<String> registered) {
        TreeSet<String> out = new TreeSet<>();
        for (String s : signers) if (registered.contains(s)) out.add(s);
        return List.copyOf(out);
    }

    static String fingerprint(List<String> signatures) {
        if (signatures.isEmpty()) return null;
        List<String> sorted = new ArrayList<>(signatures);
        sorted.sort(null);
        try {
            return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(String.join(",", sorted).getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static ApiException invalid(String message) {
        return new ApiException(400, "INVALID_LOCK_SIGNATURE", message);
    }
}
