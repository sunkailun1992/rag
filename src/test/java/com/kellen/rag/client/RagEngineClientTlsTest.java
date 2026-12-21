package com.kellen.rag.client;

import tools.jackson.databind.ObjectMapper;
import com.kellen.rag.config.RagEngineProperties;
import com.kellen.rag.config.RagVectorProperties;
import com.kellen.rag.exception.ExternalServiceException;
import com.kellen.rag.support.EngineTokenFixture;
import com.kellen.resilience.CallRejectedException;
import com.kellen.resilience.FleetResilience;
import com.kellen.resilience.ResilienceMode;
import com.kellen.resilience.ResilienceSettings;
import com.kellen.resilience.ResilienceSettings.Limits;
import com.kellen.resilience.ResilienceSettings.WindowType;
import com.kellen.security.identity.FakeIdentitySource;
import com.kellen.security.identity.SecurityMode;
import com.kellen.security.identity.SecurityStartupModes;
import com.kellen.security.identity.SpiffeId;
import com.kellen.security.identity.TestPki;
import com.kellen.security.identity.WorkloadIdentitySource;
import com.kellen.utils.context.TenantContextHolder;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsExchange;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.mock.env.MockEnvironment;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManager;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * rag 调检索引擎改走 mTLS（服务身份第二期）：内部 HTTP 打开时出示 rag 的证书、按 {@code spiffe://<信任域>/rag-engine} 核对引擎
 * （引擎由 Envoy 边车终止 TLS），身份不符时请求不发出；{@code rag.engine.base-url} 必须是 https；off 时仍是原来的明文客户端。
 */
class RagEngineClientTlsTest {

    private static final TestPki PKI = TestPki.create("github-dev");

    private final List<Optional<SpiffeId>> engineCallers = new CopyOnWriteArrayList<>();

    private HttpServer engine;

    @BeforeEach
    void tenant() {
        TenantContextHolder.setTenantId("t1");
        SecurityStartupModes.resetForTests();
    }

    @AfterEach
    void stop() {
        if (engine != null) {
            engine.stop(0);
        }
        TenantContextHolder.clear();
        SecurityStartupModes.resetForTests();
    }

    @Test
    void retrievalReachesAnEnginePresentingRagEngine() throws Exception {
        String url = tlsEngine("rag-engine");

        assertThat(client(url, new FakeIdentitySource(PKI, "rag")).retrieve("q", "kb", 3, 10, 0.0, 2000)).isEmpty();
        assertThat(engineCallers).containsExactly(Optional.of(SpiffeId.forService("github-dev", "rag")));
    }

    @Test
    void engineWithTheWrongIdentityReceivesNoRequest() throws Exception {
        String url = tlsEngine("rag");

        assertThatThrownBy(() -> client(url, new FakeIdentitySource(PKI, "rag")).retrieve("q", "kb", 3, 10, 0.0, 2000));
        assertThat(engineCallers).isEmpty();
    }

    /**
     * 引擎身份不符是配置或安全问题，不是引擎忙不过来（服务间熔断设计稿“什么算失败”：证书或身份不符不计）：熔断照常执行时连续 10 次都不记，
     * 不会打开，每次都照样握手、不被就地拒绝，引擎一个请求也没收到。
     */
    @Test
    void aWrongEngineIdentityIsNotCounted() throws Exception {
        String url = tlsEngine("rag");
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        FleetResilience resilience = new FleetResilience(new ResilienceSettings(ResilienceMode.ENFORCE,
                new Limits(WindowType.COUNT, 10, 5, 50f, Duration.ofSeconds(10), 50), 32, Map.of()), meters);
        try {
            RagEngineClient client = new RagEngineClient(properties(url), vector(), new ObjectMapper(),
                    EngineTokenFixture.from(() -> "engine-token"), new FakeIdentitySource(PKI, "rag"), "github-dev", resilience);

            for (int i = 0; i < 10; i++) {
                assertThatThrownBy(() -> client.retrieve("q", "kb", 3, 10, 0.0, 2000)).isInstanceOf(ExternalServiceException.class)
                        .matches(failure -> !(failure.getCause() instanceof CallRejectedException), "不是熔断就地拒绝");
            }
            assertThat(engineCallers).isEmpty();
            assertThat(meters.find("resilience4j.circuitbreaker.calls").tag("target", "rag-engine.retrieval").timers())
                    .as("身份不符一次也没记进熔断").allSatisfy(timer -> assertThat(timer.count()).isZero());
            Counter opened = meters.find("fleet.resilience.transitions").tags("target", "rag-engine.retrieval", "state", "open").counter();
            assertThat(opened == null ? 0 : opened.count()).isZero();
        } finally {
            resilience.apply(ResilienceSettings.DISABLED);
        }
    }

    @Test
    void plainHttpBaseUrlIsRejectedWhenTheModeIsNotOff() {
        assertThatThrownBy(() -> client("http://127.0.0.1:1", new FakeIdentitySource(PKI, "rag")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("rag.engine.base-url");
    }

    @Test
    void offModeKeepsThePlainClient() throws Exception {
        String url = plainEngine();

        assertThat(client(url, null).retrieve("q", "kb", 3, 10, 0.0, 2000)).isEmpty();
        assertThat(engineCallers).hasSize(1);
    }

    @Test
    void springConstructorFollowsTheHttpStartupMode() throws Exception {
        String url = tlsEngine("rag-engine");
        SecurityStartupModes.record("http", SecurityMode.STRICT);
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("workloadIdentitySource", new FakeIdentitySource(PKI, "rag"));

        RagEngineClient client = new RagEngineClient(properties(url), vector(), new ObjectMapper(),
                EngineTokenFixture.from(() -> "engine-token"), beans.getBeanProvider(WorkloadIdentitySource.class),
                new MockEnvironment().withProperty("fleet.security.trust-domain", "github-dev"),
                beans.getBeanProvider(FleetResilience.class));

        assertThat(client.retrieve("q", "kb", 3, 10, 0.0, 2000)).isEmpty();
        assertThat(engineCallers).containsExactly(Optional.of(SpiffeId.forService("github-dev", "rag")));
    }

    private RagEngineClient client(String baseUrl, WorkloadIdentitySource identity) {
        return new RagEngineClient(properties(baseUrl), vector(), new ObjectMapper(), EngineTokenFixture.from(() -> "engine-token"),
                identity, identity == null ? null : "github-dev", FleetResilience.disabled());
    }

    private static RagEngineProperties properties(String baseUrl) {
        RagEngineProperties properties = new RagEngineProperties();
        properties.setBaseUrl(baseUrl);
        properties.setRetrievalTimeoutMillis(3000);
        properties.setMaxResponseBytes(1024 * 1024);
        return properties;
    }

    private static RagVectorProperties vector() {
        RagVectorProperties vector = new RagVectorProperties();
        vector.setEnabled(true);
        vector.setDefaultKnowledgeBase("kb");
        return vector;
    }

    /** 出示 {@code identity} 证书、要客户端证书但不强制的引擎替身（同 Envoy permissive 的握手）。 */
    private String tlsEngine(String identity) throws Exception {
        FakeIdentitySource source = new FakeIdentitySource(PKI, identity);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(new KeyManager[]{source.keyManager()}, new TrustManager[]{source.trustManager()}, null);
        HttpsServer server = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(context) {
            @Override
            public void configure(HttpsParameters params) {
                SSLParameters parameters = context.getDefaultSSLParameters();
                parameters.setWantClientAuth(true);
                params.setSSLParameters(parameters);
            }
        });
        start(server);
        return "https://localhost:" + server.getAddress().getPort();
    }

    private String plainEngine() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        start(server);
        return "http://localhost:" + server.getAddress().getPort();
    }

    private void start(HttpServer server) {
        server.createContext("/v1/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            Optional<SpiffeId> caller = Optional.empty();
            if (exchange instanceof HttpsExchange https) {
                try {
                    caller = SpiffeId.fromCertificate((X509Certificate) https.getSSLSession().getPeerCertificates()[0]);
                } catch (javax.net.ssl.SSLPeerUnverifiedException none) {
                    caller = Optional.empty();
                }
            }
            engineCallers.add(caller);
            byte[] body = "{\"mode\":\"dense\",\"degraded\":false,\"hits\":[]}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(body);
            }
        });
        server.start();
        engine = server;
    }
}
