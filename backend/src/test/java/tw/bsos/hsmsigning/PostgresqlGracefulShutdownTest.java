package tw.bsos.hsmsigning;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.SecureRandom;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import tw.bsos.hsmsigning.hsm.FakeHsm;
import tw.bsos.hsmsigning.hsm.Secp256k1;
import tw.bsos.hsmsigning.support.PostgresDb;
import tw.bsos.hsmsigning.support.TestClockConfig;
import tw.bsos.hsmsigning.support.TestDb;
import tw.bsos.hsmsigning.support.TestHsmConfig;

/**
 * 服務收到停止訊號時，進行中的簽名照常做完才關（server.shutdown=graceful）。要真的 HTTP 伺服器，所以獨立一個 context。
 * 用 context.stop() 走和關閉服務同一段停機流程（先等網頁伺服器的請求做完，bean 才銷毀）；直接 close 的話測試框架收尾時會拿不到 context。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@Import({TestClockConfig.class, TestHsmConfig.class})
@DirtiesContext
class PostgresqlGracefulShutdownTest extends ClientApiTestBase {
    static final TestDb DB = new PostgresDb();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        DB.register(registry);
        gatewayProperties(registry);
    }

    @Override
    TestDb db() {
        return DB;
    }

    @Autowired FakeHsm hsm;
    @Autowired ConfigurableApplicationContext context;
    @LocalServerPort int port;

    @Test
    void aSignatureInProgressWhenTheServiceStopsStillCompletes() throws Exception {
        Seeded s = seed();
        String label = "KM-SIGN-" + hex(12);
        byte[] pub = hsm.generateKey(label);
        String address = Secp256k1.address(pub);
        app().update("insert into custody.signing_address (id, institution_id, seq, hsm_key_label, address, public_key) values (?, ?, 1, ?, ?, ?)",
            "addr_" + hex(12), s.institutionId(), label, address, Secp256k1.toHex(pub));

        CountDownLatch signing = new CountDownLatch(1), release = new CountDownLatch(1);
        hsm.beforeSign = () -> {
            signing.countDown();
            try {
                release.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        byte[] digest = new byte[32];
        new SecureRandom().nextBytes(digest);
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/sign"))
            .header("Content-Type", "application/json").header("X-Gateway-Secret", GATEWAY_SECRET).header("X-Forwarded-For", CLIENT_IP)
            .header("X-API-Key", s.secret()).header("client_cert_sha256_fingerprint", s.fingerprint()).header("Idempotency-Key", "graceful-" + hex(8))
            .POST(HttpRequest.BodyPublishers.ofString("{\"address\":\"" + address + "\",\"hash\":\"" + Secp256k1.toHex(digest) + "\"}")).build();
        CompletableFuture<HttpResponse<String>> response = HttpClient.newHttpClient().sendAsync(request, HttpResponse.BodyHandlers.ofString());
        assertThat(signing.await(10, TimeUnit.SECONDS)).as("簽名已經在等 HSM").isTrue();

        Thread stopper = Thread.ofVirtual().start(context::stop);
        Thread.sleep(500);
        assertThat(stopper.isAlive()).as("停止中：在等進行中的請求").isTrue();
        release.countDown();

        HttpResponse<String> r = response.get(10, TimeUnit.SECONDS);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("\"signature\"");
        stopper.join(20_000);
        assertThat(stopper.isAlive()).as("請求做完後服務關閉").isFalse();
    }
}
