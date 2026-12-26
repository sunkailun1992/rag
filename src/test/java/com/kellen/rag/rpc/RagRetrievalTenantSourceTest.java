package com.kellen.rag.rpc;

import com.kellen.rag.client.RagEngineClient;
import com.kellen.rag.config.RagEngineProperties;
import com.kellen.rag.config.RagVectorProperties;
import com.kellen.rag.service.impl.DefaultRagRetrievalService;
import com.kellen.rpc.rag.RagRetrievalRpcDTO;
import com.kellen.resilience.FleetResilience;
import com.kellen.rpc.rag.RagRetrievalRpcRequest;
import com.kellen.security.oauth2.client.FleetOAuth2Clients;
import com.kellen.traffic.CanaryTestPolicies;
import com.kellen.utils.context.TenantContextHolder;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * rag 检索用的租户固定取自租户上下文（服务身份第三期）：提供方过滤器核过事务令牌后把令牌租户写进租户上下文，检索按它发给检索引擎
 * （{@code X-Tenant-Id}），也只收这个租户的命中；检索请求里没有租户可取，发给引擎的请求体里也不带租户。走 RPC 入口、真实检索服务与
 * 引擎客户端，引擎是本机回环替身，它的命中固定标为租户 t1。
 */
class RagRetrievalTenantSourceTest {

    private static final String REGISTRATION = "github-rag-engine";

    private static final List<EngineRequest> ENGINE_REQUESTS = new CopyOnWriteArrayList<>();

    private static final HttpServer ENGINE = engine();

    @AfterAll
    static void stop() {
        ENGINE.stop(0);
    }

    @BeforeEach
    void reset() {
        ENGINE_REQUESTS.clear();
    }

    @AfterEach
    void clear() {
        TenantContextHolder.clear();
    }

    @Test
    void tenantComesFromTheTenantContextNotTheRequest() {
        RagRetrievalRpcServiceImpl rpc = rpc();

        TenantContextHolder.setTenantId("t1");
        RagRetrievalRpcDTO result = rpc.retrieve(request());
        assertThat(result.isMatched()).isTrue();
        assertThat(result.getChunks()).singleElement().satisfies(chunk -> assertThat(chunk.getChunkId()).isEqualTo("chunk-fixture"));

        // 同一个请求换成租户 t2：引擎收到 t2，标为 t1 的命中整体拒收
        TenantContextHolder.setTenantId("t2");
        RagRetrievalRpcDTO other = rpc.retrieve(request());
        assertThat(other.isMatched()).isFalse();
        assertThat(other.getChunks()).isEmpty();

        assertThat(ENGINE_REQUESTS).extracting(EngineRequest::tenant).containsExactly("t1", "t2");
        assertThat(ENGINE_REQUESTS).extracting(EngineRequest::body).allSatisfy(body -> assertThat(body).doesNotContainIgnoringCase("tenant"));
    }

    private static RagRetrievalRpcServiceImpl rpc() {
        RagEngineProperties engine = new RagEngineProperties();
        engine.setBaseUrl("http://127.0.0.1:" + ENGINE.getAddress().getPort());
        engine.setRetrievalTimeoutMillis(3000);
        engine.setMaxResponseBytes(1024 * 1024);
        RagVectorProperties vector = new RagVectorProperties();
        vector.setEnabled(true);
        vector.setDefaultKnowledgeBase("kb");
        vector.setEmbeddingModel("fixture-embedding");
        vector.setEmbeddingDimension(8);
        FleetOAuth2Clients clients = mock(FleetOAuth2Clients.class);
        when(clients.bearerToken(REGISTRATION)).thenReturn("synthetic-token");
        RagEngineClient client = new RagEngineClient(engine, vector, new ObjectMapper(), clients,
                FleetResilience.disabled());
        return new RagRetrievalRpcServiceImpl(new DefaultRagRetrievalService(vector, client), CanaryTestPolicies.stable("rag"));
    }

    private static RagRetrievalRpcRequest request() {
        RagRetrievalRpcRequest request = new RagRetrievalRpcRequest();
        request.setQuery("synthetic question");
        request.setTopK(3);
        return request;
    }

    private static HttpServer engine() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.setExecutor(Executors.newCachedThreadPool());
            server.createContext("/v1/retrievals", exchange -> {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                ENGINE_REQUESTS.add(new EngineRequest(exchange.getRequestHeaders().getFirst("X-Tenant-Id"), body));
                byte[] response = ("{\"mode\":\"dense\",\"degraded\":false,\"hits\":[{\"id\":\"hit-fixture\",\"score\":0.9,\"payload\":{"
                        + "\"tenant_id\":\"t1\",\"knowledge_base\":\"kb\",\"document_status\":\"ACTIVE\","
                        + "\"embedding_model\":\"fixture-embedding\",\"embedding_dimension\":8,\"content\":\"synthetic content\","
                        + "\"document_id\":\"document-fixture\",\"chunk_id\":\"chunk-fixture\",\"document_title\":\"synthetic title\","
                        + "\"source_name\":\"synthetic source\",\"content_sha256\":\"sha-fixture\"}}]}").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                try (OutputStream output = exchange.getResponseBody()) {
                    output.write(response);
                }
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private record EngineRequest(String tenant, String body) {
    }
}
