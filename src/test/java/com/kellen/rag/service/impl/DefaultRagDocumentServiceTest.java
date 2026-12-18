package com.kellen.rag.service.impl;

import com.kellen.rag.client.EmbeddingClient;
import com.kellen.rag.client.VectorStoreClient;
import com.kellen.rag.client.VectorWorkload;
import com.kellen.rag.config.RagVectorProperties;
import com.kellen.rag.parser.KnowledgeDocumentParser;
import com.kellen.rag.service.RagKnowledgeGraphService;
import com.kellen.utils.context.TenantContextHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.invocation.Invocation;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DefaultRagDocumentServiceTest {

    @AfterEach
    void clearTenantContext() {
        TenantContextHolder.clear();
    }

    @Test
    void shouldReturnEmptyDocumentListWhenCollectionHasNotBeenCreated() {
        VectorStoreClient vectorStoreClient = mock(VectorStoreClient.class);
        when(vectorStoreClient.collectionExists(VectorWorkload.INTERACTIVE)).thenReturn(false);
        DefaultRagDocumentService service = new DefaultRagDocumentService(
                new RagVectorProperties(),
                mock(KnowledgeDocumentParser.class),
                mock(EmbeddingClient.class),
                vectorStoreClient,
                mock(RagKnowledgeGraphService.class)
        );
        TenantContextHolder.setTenantId("tenant-test");

        assertTrue(service.list(null).isEmpty());
        verify(vectorStoreClient).collectionExists(VectorWorkload.INTERACTIVE);
        verify(vectorStoreClient, never()).scroll(any(), org.mockito.ArgumentMatchers.anyMap(),
                org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyBoolean());
    }

    @Test
    void shouldHideGraphBeforeDeactivatingVectorDocument() {
        VectorStoreClient vectorStoreClient = mock(VectorStoreClient.class);
        RagKnowledgeGraphService graphService = mock(RagKnowledgeGraphService.class);
        when(vectorStoreClient.count(eq(VectorWorkload.INTERACTIVE), anyMap())).thenReturn(1L);
        TenantContextHolder.setTenantId("tenant-test");
        DefaultRagDocumentService service = service(vectorStoreClient, graphService);

        assertTrue(service.deactivate("document-1"));

        var ordered = inOrder(graphService, vectorStoreClient);
        ordered.verify(graphService).deactivateDocumentWithFence("document-1");
        ordered.verify(vectorStoreClient).setPayload(eq(VectorWorkload.INTERACTIVE), anyMap(),
                org.mockito.ArgumentMatchers.eq(java.util.Map.of("document_status", "DELETED")));
    }

    @Test
    void shouldTryToRestoreGraphWhenVectorDeactivationFails() {
        VectorStoreClient vectorStoreClient = mock(VectorStoreClient.class);
        RagKnowledgeGraphService graphService = mock(RagKnowledgeGraphService.class);
        when(vectorStoreClient.count(eq(VectorWorkload.INTERACTIVE), anyMap())).thenReturn(1L);
        org.mockito.Mockito.doThrow(new IllegalStateException("vector unavailable"))
                .when(vectorStoreClient).setPayload(eq(VectorWorkload.INTERACTIVE), anyMap(), anyMap());
        TenantContextHolder.setTenantId("tenant-test");

        assertThrows(IllegalStateException.class,
                () -> service(vectorStoreClient, graphService).deactivate("document-1"));

        verify(graphService).restoreDocument("document-1", null);
    }

    @Test
    void shouldStopVectorDeletionWhenGraphBarrierFails() {
        VectorStoreClient vectors = mock(VectorStoreClient.class);
        RagKnowledgeGraphService graphs = mock(RagKnowledgeGraphService.class);
        TenantContextHolder.setTenantId("tenant-test");
        when(vectors.count(eq(VectorWorkload.INTERACTIVE), anyMap())).thenReturn(1L);
        org.mockito.Mockito.doThrow(new IllegalStateException("graph unavailable"))
                .when(graphs).deactivateDocumentWithFence("document-1");

        assertThrows(IllegalStateException.class, () -> service(vectors, graphs).deactivate("document-1"));

        verify(vectors, never()).setPayload(any(), anyMap(), anyMap());
    }

    @Test
    void shouldScopeEveryChunkPageAndOmitRawGovernanceMetadata() {
        VectorStoreClient vectors = mock(VectorStoreClient.class);
        when(vectors.collectionExists(VectorWorkload.INTERACTIVE)).thenReturn(true);
        var payload = new java.util.LinkedHashMap<String,Object>();
        payload.put("tenant_id", "tenant-test"); payload.put("document_id", "doc-1");
        payload.put("chunk_id", "chunk-1"); payload.put("chunk_index", 0); payload.put("content", "安全文本");
        payload.put("source_metadata", java.util.Map.of("page", 1, "secret", "must-not-return"));
        when(vectors.scrollPage(eq(VectorWorkload.INTERACTIVE), anyMap(), org.mockito.ArgumentMatchers.eq(20),
                org.mockito.ArgumentMatchers.isNull()))
                .thenReturn(new com.kellen.rag.model.VectorPointPage(java.util.List.of(
                        new com.kellen.rag.model.StoredVectorPoint("id", payload, 0)), null));
        TenantContextHolder.setTenantId("tenant-test");
        var result = service(vectors, mock(RagKnowledgeGraphService.class)).chunks("doc-1",20,null);
        org.junit.jupiter.api.Assertions.assertEquals(java.util.Map.of("page",1),result.items().get(0).sourceMetadata());
        verify(vectors).scrollPage(VectorWorkload.INTERACTIVE, java.util.Map.of("tenant_id","tenant-test","document_id","doc-1"),
                20, null);
        assertThrows(IllegalArgumentException.class, () -> service(vectors, mock(RagKnowledgeGraphService.class)).chunks("doc-1",101,null));
        assertThrows(IllegalArgumentException.class, () -> service(vectors, mock(RagKnowledgeGraphService.class)).chunks("doc-1",20,"invalid"));
        payload.put("tenant_id","tenant-other");
        assertThrows(IllegalStateException.class, () -> service(vectors, mock(RagKnowledgeGraphService.class)).chunks("doc-1",20,null));
    }

    /**
     * 调 Qdrant 按操作分类（服务间熔断设计稿“rag 调引擎和 Qdrant”）：文档列表、切片、删除是交互类，校验是批量类，两类各自熔断与限时。
     */
    @Test
    void listChunksAndDeletionAreInteractiveAndValidationIsBulk() {
        VectorStoreClient vectors = mock(VectorStoreClient.class);
        when(vectors.collectionExists(any())).thenReturn(true);
        when(vectors.count(any(), anyMap())).thenReturn(1L);
        when(vectors.scrollPage(any(), anyMap(), org.mockito.ArgumentMatchers.anyInt(), any()))
                .thenReturn(new com.kellen.rag.model.VectorPointPage(java.util.List.of(), null));
        TenantContextHolder.setTenantId("tenant-test");
        DefaultRagDocumentService service = service(vectors, mock(RagKnowledgeGraphService.class));

        service.list(null);
        service.chunks("doc-1", 20, null);
        service.deactivate("doc-1");
        assertThat(mockingDetails(vectors).getInvocations()).extracting(Invocation::getArguments)
                .extracting(arguments -> arguments[0]).hasSize(6).containsOnly(VectorWorkload.INTERACTIVE);

        org.mockito.Mockito.clearInvocations(vectors);
        service.validate("doc-1");
        assertThat(mockingDetails(vectors).getInvocations()).extracting(Invocation::getArguments)
                .extracting(arguments -> arguments[0]).isNotEmpty().containsOnly(VectorWorkload.BULK);
        verify(vectors).scroll(VectorWorkload.BULK, Map.of("tenant_id", "tenant-test", "document_id", "doc-1"), 10000, true);
    }

    private DefaultRagDocumentService service(VectorStoreClient vectorStoreClient,
                                               RagKnowledgeGraphService graphService) {
        return new DefaultRagDocumentService(
                new RagVectorProperties(),
                mock(KnowledgeDocumentParser.class),
                mock(EmbeddingClient.class),
                vectorStoreClient,
                graphService
        );
    }
}
