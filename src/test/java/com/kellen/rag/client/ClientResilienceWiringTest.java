package com.kellen.rag.client;

import com.kellen.rag.config.RagEngineProperties;
import com.kellen.rag.config.RagVectorProperties;
import com.kellen.rag.exception.ExternalServiceException;
import com.kellen.rag.support.EngineTokenFixture;
import com.kellen.resilience.CallRejectedException;
import com.kellen.resilience.FleetResilienceAutoConfiguration;
import com.kellen.security.oauth2.client.FleetOAuth2Clients;
import com.kellen.utils.context.TenantContextHolder;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.context.ConfigurationPropertiesAutoConfiguration;
import org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 服务里的 Qdrant 与引擎客户端用的是 utils 自动配置的那一个熔断（服务间熔断设计稿“rag 调引擎和 Qdrant”）：两个客户端由 Spring 按服务里的
 * 构造器建，档位只配了 {@code fleet.resilience.mode=enforce}，其余用缺省（最近 10 次里至少 5 次、失败率过半就打开）。各回 5 次 503 以后，
 * 第 6 次就地被拒，打开的转换记在上下文的指标注册表里。
 *
 * <p>Qdrant 与引擎是同一个本机回环替身，随机端口，对所有请求回 503，响应带 {@code Connection: close}。</p>
 */
@SpringBootTest(classes = ClientResilienceWiringTest.Config.class, webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {"spring.config.name=rag-resilience-wiring-isolated", "spring.cloud.nacos.config.enabled=false",
                "spring.cloud.nacos.discovery.enabled=false", "spring.cloud.nacos.config.import-check.enabled=false",
                "fleet.resilience.mode=enforce",
                "rag.vector.enabled=true", "rag.vector.collection-name=" + ClientResilienceWiringTest.COLLECTION,
                "rag.vector.default-knowledge-base=" + ClientResilienceWiringTest.KNOWLEDGE_BASE,
                "rag.vector.embedding-model=fixture-embedding", "rag.vector.embedding-dimension=8"})
class ClientResilienceWiringTest {

    static final String COLLECTION = "wiring-collection";

    static final String KNOWLEDGE_BASE = "kb";

    private static final String SCROLL = "/collections/" + COLLECTION + "/points/scroll";

    private static final String RETRIEVALS = "/v1/retrievals";

    private static final List<String> RECEIVED = new CopyOnWriteArrayList<>();

    private static final HttpServer UPSTREAM = overloaded();

    @Autowired
    QdrantVectorStoreClient qdrant;

    @Autowired
    RagEngineClient engine;

    @Autowired
    SimpleMeterRegistry meters;

    @DynamicPropertySource
    static void endpoints(DynamicPropertyRegistry registry) {
        registry.add("rag.vector.qdrant-url", () -> "http://127.0.0.1:" + UPSTREAM.getAddress().getPort());
        registry.add("rag.engine.base-url", () -> "http://127.0.0.1:" + UPSTREAM.getAddress().getPort());
    }

    @AfterAll
    static void stop() {
        UPSTREAM.stop(0);
    }

    @BeforeEach
    void tenant() {
        TenantContextHolder.setTenantId("t1");
    }

    @AfterEach
    void clear() {
        TenantContextHolder.clear();
    }

    @Test
    void qdrantOpensWithTheConfiguredBreaker() {
        for (int i = 0; i < 5; i++) {
            assertThatThrownBy(this::list).isInstanceOfSatisfying(ExternalServiceException.class,
                    failure -> assertThat(failure.getStatusCode()).isEqualTo(503));
        }
        assertThatThrownBy(this::list).isInstanceOf(ExternalServiceException.class)
                .cause().isInstanceOfSatisfying(CallRejectedException.class, rejected -> {
                    assertThat(rejected.reason()).isEqualTo(CallRejectedException.Reason.BREAKER);
                    assertThat(rejected.target()).isEqualTo("qdrant.interactive");
                });
        assertThat(received(SCROLL)).as("第 6 次就地被拒，Qdrant 只收到前 5 次").isEqualTo(5);
        assertThat(opened("qdrant.interactive")).isEqualTo(1);
    }

    @Test
    void theEngineOpensWithTheConfiguredBreaker() {
        for (int i = 0; i < 5; i++) {
            assertThatThrownBy(this::retrieve).isInstanceOfSatisfying(ExternalServiceException.class,
                    failure -> assertThat(failure.getStatusCode()).isEqualTo(503));
        }
        assertThatThrownBy(this::retrieve).isInstanceOf(ExternalServiceException.class)
                .cause().isInstanceOfSatisfying(CallRejectedException.class, rejected -> {
                    assertThat(rejected.reason()).isEqualTo(CallRejectedException.Reason.BREAKER);
                    assertThat(rejected.target()).isEqualTo("rag-engine.retrieval");
                });
        assertThat(received(RETRIEVALS)).as("第 6 次就地被拒，引擎只收到前 5 次").isEqualTo(5);
        assertThat(opened("rag-engine.retrieval")).isEqualTo(1);
    }

    private void list() {
        qdrant.scroll(VectorWorkload.INTERACTIVE, Map.of("tenant_id", "t1"), 10, false);
    }

    private void retrieve() {
        engine.retrieve("synthetic question", KNOWLEDGE_BASE, 3, 30, 0.2D, 12000);
    }

    private static int received(String path) {
        return Collections.frequency(RECEIVED, path);
    }

    private double opened(String target) {
        Counter counter = meters.find("fleet.resilience.transitions")
                .tags("target", target, "lane", "stable", "state", "open").counter();
        return counter == null ? 0 : counter.count();
    }

    private static HttpServer overloaded() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(Executors.newCachedThreadPool());
            server.createContext("/", exchange -> {
                RECEIVED.add(exchange.getRequestURI().getPath());
                try {
                    exchange.getRequestBody().readAllBytes();
                    byte[] body = "{\"status\":{\"error\":\"synthetic overload\"}}".getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.getResponseHeaders().set("Connection", "close");
                    exchange.sendResponseHeaders(503, body.length);
                    exchange.getResponseBody().write(body);
                } finally {
                    exchange.close();
                }
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration({FleetResilienceAutoConfiguration.class, ConfigurationPropertiesAutoConfiguration.class,
            PropertyPlaceholderAutoConfiguration.class})
    @Import({QdrantVectorStoreClient.class, RagEngineClient.class, RagVectorProperties.class, RagEngineProperties.class})
    static class Config {

        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper();
        }

        @Bean
        FleetOAuth2Clients engineTokens() {
            return EngineTokenFixture.fixedToken();
        }

        @Bean
        SimpleMeterRegistry meters() {
            return new SimpleMeterRegistry();
        }
    }
}
