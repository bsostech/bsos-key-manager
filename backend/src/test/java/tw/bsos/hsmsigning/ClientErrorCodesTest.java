package tw.bsos.hsmsigning;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

import tw.bsos.hsmsigning.api.ClientErrorCodes;

class ClientErrorCodesTest {
    private static final Pattern THROWN = Pattern.compile("(?:ApiException\\(|fail\\(\\w+, )\\d{3}, \"([A-Z_]+)\"");
    private static final Pattern DOCUMENTED = Pattern.compile("\\b([A-Z][A-Z_]{4,}[A-Z])\\b");

    @Test
    void theListCoversEveryCodeTheClientApiThrowsAndDocuments() throws IOException {
        Set<String> thrown = new TreeSet<>();
        try (Stream<Path> files = Files.list(Path.of("src/main/java/tw/bsos/hsmsigning/api"))) {
            for (Path f : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                Matcher m = THROWN.matcher(Files.readString(f));
                while (m.find()) thrown.add(m.group(1));
            }
        }
        assertThat(thrown).as("程式裡找得到錯誤碼").isNotEmpty();
        assertThat(ClientErrorCodes.ALL).containsAll(thrown);

        // openapi 裡全大寫、底線分隔的字只有錯誤碼（標頭名稱有連字號，比對不到）
        Set<String> documented = new TreeSet<>();
        Matcher m = DOCUMENTED.matcher(Files.readString(Path.of("../docs/openapi.yaml")));
        while (m.find()) if (m.group(1).contains("_")) documented.add(m.group(1));
        assertThat(ClientErrorCodes.ALL).containsAll(documented);
        assertThat(ClientErrorCodes.ALL).as("500 由入口統一回").contains("INTERNAL_ERROR");
    }
}
