package tw.bsos.hsmsigning;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

/**
 * 啟動前檢查祕密資料夾（/run/secrets/）：每個祕密都要是檔案。
 * <p>
 * compose 宣告的祕密檔在主機上不存在時，Docker 直接不讓容器啟動；Podman 只印一行警告，在主機上建一個同名的空資料夾掛進來，
 * 容器照常啟動。後端讀不到這個祕密，只會變成「功能沒作用」（例如初始密碼沒發、信寄不出去），之後在主機補檔也會因為那裡已經是資料夾而失敗。
 * 所以看到資料夾就不啟動，直接說是哪一個、怎麼修。
 * <p>
 * 只看自己的祕密（CUSTODY_ 開頭）：/run/secrets/ 不是我們專用的，RHEL 系的 Podman 會放訂閱用的 rhsm 資料夾、
 * Kubernetes 會放 ..data，那些是平台的東西，不是沒放的祕密。
 */
public final class SecretFiles {
    static final Path DEFAULT_DIR = Path.of("/run/secrets");
    /** 後端與 migrate 的祕密都用這個開頭（deploy/compose*.yaml） */
    static final String SECRET_NAME_PREFIX = "CUSTODY_";

    private SecretFiles() {}

    /** 有自己的祕密是資料夾就丟例外，訊息列出每一個；資料夾不存在（本機開發、測試）就不檢查。 */
    public static void check(Path dir) {
        List<String> folders = folders(dir);
        if (folders.isEmpty()) return;
        throw new IllegalStateException("祕密 " + String.join("、", folders) + " 在 " + dir + " 是資料夾，不是檔案："
            + "主機上沒有放這個祕密檔（Podman 會自動建一個同名的空資料夾掛進來）。刪掉主機上的這個資料夾、放好祕密檔，再重建容器");
    }

    static List<String> folders(Path dir) {
        if (!Files.isDirectory(dir)) return List.of();
        try (Stream<Path> entries = Files.list(dir)) {
            return entries.filter(p -> p.getFileName().toString().startsWith(SECRET_NAME_PREFIX))
                .filter(Files::isDirectory)
                .map(p -> p.getFileName().toString())
                .sorted()
                .toList();
        } catch (IOException e) {
            throw new UncheckedIOException("讀不到祕密資料夾 " + dir, e);
        }
    }
}
