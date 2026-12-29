package com.kellen.rag.service.impl;

import com.kellen.rag.client.EmbeddingClient;
import com.kellen.rag.client.RagEngineClient;
import com.kellen.rag.client.VectorStoreClient;
import com.kellen.rag.config.RagVectorProperties;
import com.kellen.rag.exception.ExternalServiceException;
import com.kellen.rag.model.VectorSearchHit;
import com.kellen.rpc.rag.RagRetrievalRpcDTO;
import com.kellen.rpc.rag.RagRetrievalRpcRequest;
import com.kellen.utils.context.TenantContextHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 真实服务 Bean 的检索路由。外部端口使用可控替身，验证请求参数、上下文组装和失败路径，而非仅验证替身返回值。
 */
@SpringBootTest(classes = RagEngineRoutingIntegrationTest.TestConfig.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.config.name=rag-engine-routing-isolated",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.config.import-check.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false"
})
class RagEngineRoutingIntegrationTest {
    @Autowired private DefaultRagRetrievalService retrievalService;
    @Autowired private RagVectorProperties properties;
    @MockitoBean private RagEngineClient engine;
    @MockitoBean private EmbeddingClient embedding;
    @MockitoBean private VectorStoreClient vectors;
    private String tenant;

    @Configuration(proxyBeanMethods = false)
    @Import({DefaultRagRetrievalService.class, RagVectorProperties.class})
    static class TestConfig {
    }

    @BeforeEach
    void prepareScope() {
        tenant = UUID.randomUUID().toString();
        TenantContextHolder.setTenantId(tenant);
        properties.setEnabled(true);
        properties.setDefaultKnowledgeBase("routing-test");
        properties.setTopK(6);
        properties.setCandidateCount(30);
        properties.setSimilarityThreshold(.2D);
        properties.setMaxContextCharacters(12000);
    }

    @AfterEach
    void clearScope() {
        TenantContextHolder.clear();
    }

    @Test
    void shouldBuildExistingRpcContextFromEngineHitsWithoutLegacyCalls() {
        VectorSearchHit hit = hit("Engine evidence", "source.pdf", "第2页");
        when(engine.retrieve(anyString(), anyString(), anyInt(), anyInt(), anyDouble(), anyInt()))
                .thenReturn(List.of(hit));
        RagRetrievalRpcRequest request = request();
        request.setQuery("  synthetic query  ");

        RagRetrievalRpcDTO result = retrievalService.retrieve(request);

        assertThat(result.isMatched()).isTrue();
        assertThat(result.getMessage()).isEqualTo("ok");
        assertThat(result.getContext()).isEqualTo("[来源: source.pdf / 第2页]\nEngine evidence");
        assertThat(result.getSourceCount()).isEqualTo(1);
        assertThat(result.getChunks()).hasSize(1);
        assertThat(result.getChunks().get(0).getDocumentId()).isEqualTo(hit.payload().get("document_id"));
        verify(engine).retrieve("synthetic query", "routing-test", 6, 30, .2D, 12000);
        verifyNoInteractions(embedding, vectors);
    }

    @Test
    void shouldNotCallAnyExternalPortWhenRagIsDisabled() {
        properties.setEnabled(false);

        RagRetrievalRpcDTO result = retrievalService.retrieve(request());

        assertThat(result.isEnabled()).isFalse();
        assertThat(result.isMatched()).isFalse();
        assertThat(result.getContext()).isEmpty();
        assertThat(result.getMessage()).isEqualTo("RAG retrieval is disabled");
        verifyNoInteractions(engine, embedding, vectors);
    }

    @Test
    void shouldNotAppendLegacyWorkAfterEngineFailure() {
        when(engine.retrieve(anyString(), anyString(), anyInt(), anyInt(), anyDouble(), anyInt()))
                .thenThrow(ExternalServiceException.httpFailure("RAG engine", 504));

        RagRetrievalRpcDTO result = retrievalService.retrieve(request());

        assertThat(result.isMatched()).isFalse();
        assertThat(result.getContext()).isEmpty();
        assertThat(result.getChunks()).isEmpty();
        assertThat(result.getMessage()).isEqualTo("RAG retrieval is temporarily unavailable");
        verifyNoInteractions(embedding, vectors);
    }

    @Test
    void shouldReturnEngineNoMatchWithoutRetryingLegacy() {
        when(engine.retrieve(anyString(), anyString(), anyInt(), anyInt(), anyDouble(), anyInt()))
                .thenReturn(List.of());

        RagRetrievalRpcDTO result = retrievalService.retrieve(request());

        assertThat(result.getMessage()).isEqualTo("no knowledge matched");
        assertThat(result.isMatched()).isFalse();
        verifyNoInteractions(embedding, vectors);
    }

    @Test
    void shouldRejectMissingTenantBeforeExternalWork() {
        TenantContextHolder.clear();

        RagRetrievalRpcDTO result = retrievalService.retrieve(request());

        assertThat(result.getMessage()).isEqualTo("tenant context is missing");
        assertThat(result.getContext()).isEmpty();
        verifyNoInteractions(engine, embedding, vectors);
    }

    @Test
    void shouldPreserveContextBudgetAndWholeChunkAssemblyContract() {
        String first = "A".repeat(600);
        String second = "B".repeat(600);
        when(engine.retrieve(anyString(), anyString(), anyInt(), anyInt(), anyDouble(), anyInt()))
                .thenReturn(List.of(hit(first, "first.pdf", "第1页"), hit(second, "second.pdf", "第1页")));
        RagRetrievalRpcRequest request = request();
        request.setMaxContextCharacters(1000);

        RagRetrievalRpcDTO result = retrievalService.retrieve(request);

        assertThat(result.getContext()).contains(first).doesNotContain(second);
        assertThat(result.getContext().length()).isLessThanOrEqualTo(1000);
        // RPC chunks 仍返回完整命中列表；context 继续按原 Java 契约整块截取。
        assertThat(result.getChunks()).hasSize(2);
        verify(engine).retrieve("synthetic query", "routing-test", 6, 30, .2D, 1000);
    }

    @Test
    void shouldClampRequestBudgetsBeforeEngineCallAndUseConfiguredDefault() {
        when(engine.retrieve(anyString(), anyString(), anyInt(), anyInt(), anyDouble(), anyInt()))
                .thenReturn(List.of());
        properties.setCandidateCount(500);
        RagRetrievalRpcRequest request = request();
        request.setTopK(500);
        request.setSimilarityThreshold(-1D);
        request.setMaxContextCharacters(1);

        retrievalService.retrieve(request);

        verify(engine).retrieve("synthetic query", "routing-test", 20, 100, 0D, 1000);
        request.setMaxContextCharacters(50000);
        retrievalService.retrieve(request);
        verify(engine).retrieve("synthetic query", "routing-test", 20, 100, 0D, 30000);
        request.setMaxContextCharacters(null);
        properties.setMaxContextCharacters(9000);
        retrievalService.retrieve(request);
        verify(engine).retrieve("synthetic query", "routing-test", 20, 100, 0D, 9000);
    }

    private RagRetrievalRpcRequest request() {
        RagRetrievalRpcRequest request = new RagRetrievalRpcRequest();
        request.setQuery("synthetic query");
        return request;
    }

    private VectorSearchHit hit(String content, String sourceName, String locator) {
        return new VectorSearchHit(UUID.randomUUID().toString(), .9D,
                Map.of("document_id", UUID.randomUUID().toString(), "chunk_id", UUID.randomUUID().toString(),
                        "document_title", "Synthetic", "source_name", sourceName, "source_locator", locator,
                        "content", content, "content_sha256", UUID.randomUUID().toString()));
    }
}
