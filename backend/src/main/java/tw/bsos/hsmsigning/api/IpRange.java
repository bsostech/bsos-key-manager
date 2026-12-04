package tw.bsos.hsmsigning.api;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.Objects;
import java.util.regex.Pattern;

/** 單一 IP 或 CIDR（IPv4、IPv6）。只接受 IP 字面值，不做 DNS 查詢。 */
public final class IpRange {
    private static final String OCTET = "(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)";
    /** 四段十進位、不補零；"127.1"、"0x7f.1"、"abc" 這類 InetAddress 會當成別的寫法或主機名稱的字串一律不收。 */
    private static final Pattern IPV4 = Pattern.compile("^" + OCTET + "(\\." + OCTET + "){3}$");
    /** 第一個字元要是十六進位或冒號：InetAddress 只在這種情況下當成 IP 字面值解析，其他開頭（例如「.」）會被當成主機名稱去查 DNS。 */
    private static final Pattern IPV6 = Pattern.compile("^(?=[0-9a-fA-F:])[0-9a-fA-F:.]*:[0-9a-fA-F:.]*:[0-9a-fA-F:.]*$");
    private final byte[] base;
    private final int prefix;

    private IpRange(byte[] base, int prefix) {
        this.base = base;
        this.prefix = prefix;
    }

    public static IpRange parse(String text) {
        String[] parts = text.trim().split("/", 2);
        byte[] addr = literal(parts[0]);
        if (addr == null) throw new IllegalArgumentException("不是合法的 IP 或 CIDR：" + text);
        int max = addr.length * 8;
        int prefix = max;
        if (parts.length == 2) {
            try {
                prefix = Integer.parseInt(parts[1]);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("不是合法的 IP 或 CIDR：" + text);
            }
            if (prefix < 0 || prefix > max) throw new IllegalArgumentException("不是合法的 IP 或 CIDR：" + text);
        }
        return new IpRange(addr, prefix);
    }

    public boolean contains(String ip) {
        byte[] addr = literal(ip);
        if (addr == null || addr.length != base.length) return false;
        int full = prefix / 8;
        if (!Arrays.equals(Arrays.copyOf(addr, full), Arrays.copyOf(base, full))) return false;
        int rest = prefix % 8;
        if (rest == 0) return true;
        int mask = 0xFF << (8 - rest) & 0xFF;
        return (addr[full] & mask) == (base[full] & mask);
    }

    /** 兩個寫法是不是同一個位址：IPv4-mapped IPv6（::ffff:10.0.0.5）與 IPv4、IPv6 縮寫不同都算同一個；不是 IP 字面值就比字串。 */
    public static boolean sameAddress(String a, String b) {
        byte[] x = literal(a), y = literal(b);
        return x != null && y != null ? Arrays.equals(x, y) : Objects.equals(a, b);
    }

    /** 合法 IP 字面值轉位元組；IPv4-mapped IPv6 還原成 IPv4；其餘回 null。 */
    static byte[] literal(String s) {
        if (s == null) return null;
        String t = s.trim();
        // 通過上面兩種格式的字串都不會觸發 DNS 查詢：四段數字、或含冒號的 IPv6 字面值
        if (!IPV4.matcher(t).matches() && !IPV6.matcher(t).matches()) return null;
        try {
            byte[] b = InetAddress.getByName(t).getAddress();
            if (b.length == 16) {
                boolean mapped = true;
                for (int i = 0; i < 10; i++) mapped &= b[i] == 0;
                if (mapped && b[10] == (byte) 0xFF && b[11] == (byte) 0xFF) return Arrays.copyOfRange(b, 12, 16);
            }
            return b;
        } catch (UnknownHostException e) {
            return null;
        }
    }
}
