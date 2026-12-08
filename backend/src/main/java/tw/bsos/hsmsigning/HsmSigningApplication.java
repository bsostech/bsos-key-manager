package tw.bsos.hsmsigning;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import tw.bsos.hsmsigning.maintenance.CallLogMaintenance;

@SpringBootApplication
public class HsmSigningApplication {
    public static void main(String[] args) {
        // 同一個映像檔的另一個進入點：呼叫紀錄的分割維護（compose 的 call-log-maintenance 容器），不建立 Spring context
        if (args.length > 0 && args[0].equals(CallLogMaintenance.COMMAND)) {
            CallLogMaintenance.run(System.getenv());
        } else {
            SpringApplication.run(HsmSigningApplication.class, args);
        }
    }
}
