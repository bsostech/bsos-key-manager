package tw.bsos.hsmsigning;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import tw.bsos.hsmsigning.maintenance.CallLogMaintenance;

@SpringBootApplication
public class HsmSigningApplication {
    public static void main(String[] args) {
        // 兩個進入點都讀 /run/secrets/：Podman 把沒放的祕密檔掛成空資料夾時，在這裡就停下來說清楚
        SecretFiles.check(SecretFiles.DEFAULT_DIR);
        // 同一個映像檔的另一個進入點：呼叫紀錄的分割維護（compose 的 call-log-maintenance 容器），不建立 Spring context
        if (args.length > 0 && args[0].equals(CallLogMaintenance.COMMAND)) {
            CallLogMaintenance.run(System.getenv());
        } else {
            SpringApplication.run(HsmSigningApplication.class, args);
        }
    }
}
