package tw.bsos.hsmsigning;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class HsmSigningApplication {
    public static void main(String[] args) {
        // 後端讀 /run/secrets/：Podman 把沒放的祕密檔掛成空資料夾時，在這裡就停下來說清楚
        SecretFiles.check(SecretFiles.DEFAULT_DIR);
        SpringApplication.run(HsmSigningApplication.class, args);
    }
}
