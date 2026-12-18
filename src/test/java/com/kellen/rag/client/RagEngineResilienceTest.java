package com.kellen.rag.client;

import com.kellen.rag.config.RagEngineProperties;
import com.kellen.rag.config.RagVectorProperties;
import com.kellen.rag.exception.ExternalServiceException;
import com.kellen.rag.rpc.RagRetrievalRpcServiceImpl;
import com.kellen.rag.service.impl.DefaultRagRetrievalService;
import com.kellen.rag.support.EngineTokenFixture;
import com.kellen.resilience.CallRejectedException;
import com.kellen.resilience.FleetResilience;
import com.kellen.resilience.ResilienceMode;
import com.kellen.resilience.ResilienceSettings;
import com.kellen.resilience.ResilienceSettings.Limits;
import com.kellen.resilience.ResilienceSettings.WindowType;
import com.kellen.rpc.rag.RagRetrievalRpcDTO;
import com.kellen.rpc.rag.RagRetrievalRpcRequest;
import com.kellen.security.oauth2.client.FleetOAuth2Clients;
import com.kellen.traffic.CanaryContext;
import com.kellen.traffic.CanaryGrant;
import com.kellen.utils.context.TenantContextHolder;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.dubbo.rpc.RpcException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.core.OAuth2AuthorizationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.web.client.ResourceAccessException;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * rag 调引擎按操作熔断（服务间熔断设计稿“rag 调引擎和 Qdrant”）：检索、图谱、解析是三个目标（{@code rag-engine.retrieval}、
 * {@code rag-engine.graph}、{@code rag-engine.parse}），按“目标 + 泳道”各算各的。取引擎令牌在发请求之前，失败不计入引擎。熔断打开时，
 * 稳定泳道的检索照旧返回“暂时不可用”的空结果，灰度报错。
 *
 * <p>引擎是本机回环上的 JDK HttpServer 替身，每个用例独占随机端口，按路径回设定的状态码，响应带 {@code Connection: close}。
 * “立刻失败”用替身没收到请求和拒绝原因证明，不卡耗时。</p>
 */
class RagEngineResilienceTest {

    private static final String RETRIEVALS = "/v1/retrievals";

    private static final String DEACTIVATIONS = "/v1/graphs/deactivations";

    private static final String BUILDS = "/v1/graphs/builds";

    private static final String PARSES = "/v1/parses";

    private static final String KNOWLEDGE_BASE = "kb";

    private static final String TENANT = "t1";

    private static final String STABLE = "stable";

    private static final String CANARY = "blue";

    private static final String HIT = "{\"mode\":\"dense\",\"degraded\":false,\"hits\":[{\"id\":\"hit-fixture\",\"score\":0.9,\"payload\":{"
            + "\"tenant_id\":\"" + TENANT + "\",\"knowledge_base\":\"" + KNOWLEDGE_BASE + "\",\"document_status\":\"ACTIVE\","
            + "\"embedding_model\":\"fixture-embedding\",\"embedding_dimension\":8,\"content\":\"synthetic content\","
            + "\"document_id\":\"document-fixture\",\"chunk_id\":\"chunk-fixture\",\"document_title\":\"synthetic title\","
            + "\"source_name\":\"synthetic source\",\"content_sha256\":\"sha-fixture\"}}]}";

    private static final String PARSED = "{\"chunks\":[{\"chunkType\":\"pdf-text\",\"sectionPath\":\"第1页\","
            + "\"locator\":\"第1页 / 区块1\",\"content\":\"Synthetic fixture paragraph\","
            + "\"metadata\":{\"page\":1,\"block_type\":\"pdf-text\"}}]}";

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    private final FleetResilience resilience = new FleetResilience(new ResilienceSettings(ResilienceMode.ENFORCE,
            new Limits(WindowType.COUNT, 10, 5, 50f, Duration.ofSeconds(10), 50), 32, Map.of()), meters);

    private final List<String> received = new CopyOnWriteArrayList<>();

    /** 各路径回的状态码；没设的回 200 和该路径的正常应答。 */
    private final Map<String, Integer> statuses = new ConcurrentHashMap<>();

    private final ExecutorService handlers = Executors.newCachedThreadPool();

    private HttpServer engine;

    @BeforeEach
    void start() throws IOException {
        TenantContextHolder.setTenantId(TENANT);
        engine = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        engine.setExecutor(handlers);
        engine.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            received.add(path);
            try {
                exchange.getRequestBody().readAllBytes();
                int status = statuses.getOrDefault(path, 200);
                byte[] body = (status != 200 ? "{\"error\":{\"code\":\"SYNTHETIC\"}}"
                        : path.equals(PARSES) ? PARSED : HIT).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.getResponseHeaders().set("Connection", "close");
                exchange.sendResponseHeaders(status, body.length);
                exchange.getResponseBody().write(body);
            } finally {
                exchange.close();
            }
        });
        engine.start();
    }

    @AfterEach
    void stop() {
        TenantContextHolder.clear();
        CanaryContext.clear();
        resilience.apply(ResilienceSettings.DISABLED);
        engine.stop(0);
        handlers.shutdownNow();
    }

    @Test
    void retrievalGraphAndParseOpenSeparately() {
        RagEngineClient client = client(EngineTokenFixture.fixedToken());
        statuses.put(DEACTIVATIONS, 503);

        for (int i = 0; i < 5; i++) {
            assertThatThrownBy(() -> client.deactivateGraphDocument("document-fixture", 1))
                    .isInstanceOfSatisfying(ExternalServiceException.class, failure -> assertThat(failure.getStatusCode()).isEqualTo(503));
        }
        assertThatThrownBy(() -> client.deactivateGraphDocument("document-fixture", 1)).isInstanceOf(ExternalServiceException.class)
                .cause().isInstanceOfSatisfying(CallRejectedException.class, rejected -> {
                    assertThat(rejected.reason()).isEqualTo(CallRejectedException.Reason.BREAKER);
                    assertThat(rejected.target()).isEqualTo("rag-engine.graph");
                    assertThat(rejected.lane()).isEqualTo(STABLE);
                });
        assertThatThrownBy(() -> client.graphBuild("build-fixture", KNOWLEDGE_BASE)).as("查构建状态也是图谱")
                .isInstanceOf(ExternalServiceException.class).hasCauseInstanceOf(CallRejectedException.class);
        assertThat(received(DEACTIVATIONS)).isEqualTo(5);
        assertThat(received(BUILDS + "/build-fixture")).isZero();

        assertThat(retrieve(client)).as("图谱打开后检索照常").hasSize(1);
        assertThat(client.parse("fixture.pdf", "Synthetic", "pdf", new byte[]{1}).chunks()).as("解析照常").hasSize(1);
        assertThat(received(RETRIEVALS)).isEqualTo(1);
        assertThat(received(PARSES)).isEqualTo(1);
    }

    @Test
    void anOpenEngineAnswersEmptyForStableAndFailsForCanary() {
        RagEngineClient client = client(EngineTokenFixture.fixedToken());
        RagVectorProperties vector = vectorProperties();
        RagRetrievalRpcServiceImpl rpc = new RagRetrievalRpcServiceImpl(new DefaultRagRetrievalService(vector, client));
        statuses.put(RETRIEVALS, 503);

        for (int i = 0; i < 6; i++) {
            RagRetrievalRpcDTO result = rpc.retrieve(request());
            assertThat(result.isMatched()).isFalse();
            assertThat(result.getChunks()).isEmpty();
            assertThat(result.getMessage()).isEqualTo("RAG retrieval is temporarily unavailable");
        }
        assertThat(received(RETRIEVALS)).as("稳定泳道第 6 次就地被拒").isEqualTo(5);
        assertThat(transitions("rag-engine.retrieval", STABLE, "open")).isEqualTo(1);

        CanaryContext.set(new CanaryContext.Snapshot(new CanaryGrant("ai", CANARY, Instant.parse("2099-01-01T00:00:00Z")),
                "synthetic-grant"));
        for (int i = 0; i < 6; i++) {
            assertThatThrownBy(() -> rpc.retrieve(request())).isInstanceOf(RpcException.class)
                    .hasMessageContaining("RAG_CANARY_ENGINE_UNAVAILABLE");
        }
        assertThat(received(RETRIEVALS)).as("灰度泳道单独计：前 5 次发出，第 6 次就地被拒").isEqualTo(10);
        assertThat(transitions("rag-engine.retrieval", CANARY, "open")).isEqualTo(1);
    }

    /**
     * Keycloak 连不上（原因链里是连接被拒，放进熔断就会记成连不上）：取令牌在发请求之前，10 次都不经过熔断，引擎也没收到请求。
     */
    @Test
    void aMissingTokenIsNotCounted() {
        AtomicBoolean keycloakDown = new AtomicBoolean(true);
        RagEngineClient client = client(EngineTokenFixture.from(() -> {
            if (keycloakDown.get()) {
                throw new OAuth2AuthorizationException(new OAuth2Error("invalid_token_response"),
                        new ResourceAccessException("I/O error", new ConnectException("Connection refused")));
            }
            return EngineTokenFixture.TOKEN;
        }));

        for (int i = 0; i < 10; i++) {
            assertThatThrownBy(() -> retrieve(client)).isInstanceOf(ExternalServiceException.class);
        }
        assertThat(received).isEmpty();
        assertThat(recordedCalls("rag-engine.retrieval")).isZero();
        assertThat(transitions("rag-engine.retrieval", STABLE, "open")).isZero();

        keycloakDown.set(false);
        assertThat(retrieve(client)).hasSize(1);
        assertThat(received(RETRIEVALS)).isEqualTo(1);
        assertThat(recordedCalls("rag-engine.retrieval")).isEqualTo(1);
    }

    private RagEngineClient client(FleetOAuth2Clients oauth2Clients) {
        RagEngineProperties properties = new RagEngineProperties();
        properties.setBaseUrl("http://127.0.0.1:" + engine.getAddress().getPort());
        properties.setParseEnabled(true);
        properties.setMaxResponseBytes(1024 * 1024);
        return new RagEngineClient(properties, vectorProperties(), new ObjectMapper(), oauth2Clients, resilience);
    }

    private static RagVectorProperties vectorProperties() {
        RagVectorProperties vector = new RagVectorProperties();
        vector.setEnabled(true);
        vector.setDefaultKnowledgeBase(KNOWLEDGE_BASE);
        vector.setEmbeddingModel("fixture-embedding");
        vector.setEmbeddingDimension(8);
        return vector;
    }

    private static List<?> retrieve(RagEngineClient client) {
        return client.retrieve("synthetic question", KNOWLEDGE_BASE, 3, 30, 0.2D, 12000);
    }

    private static RagRetrievalRpcRequest request() {
        RagRetrievalRpcRequest request = new RagRetrievalRpcRequest();
        request.setQuery("synthetic question");
        request.setTopK(3);
        return request;
    }

    private int received(String path) {
        return Collections.frequency(received, path);
    }

    /** 这个目标上登记了结果（成功或失败）的尝试次数。 */
    private long recordedCalls(String target) {
        return meters.find("resilience4j.circuitbreaker.calls").tag("target", target).timers().stream()
                .mapToLong(Timer::count).sum();
    }

    private double transitions(String target, String lane, String state) {
        Counter counter = meters.find("fleet.resilience.transitions").tags("target", target, "lane", lane, "state", state).counter();
        return counter == null ? 0 : counter.count();
    }
}
