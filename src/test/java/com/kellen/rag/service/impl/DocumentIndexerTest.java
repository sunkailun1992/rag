package com.kellen.rag.service.impl;

import com.kellen.rag.client.LexicalSparseVector;
import com.kellen.rag.client.VectorStoreClient;
import com.kellen.rag.client.VectorWorkload;
import com.kellen.rag.config.RagVectorProperties;
import com.kellen.rag.entity.RagIngestionTask;
import com.kellen.rag.exception.DocumentRejectedException;
import com.kellen.rag.model.KnowledgeChunkDraft;
import com.kellen.rag.model.ParsedKnowledgeDocument;
import com.kellen.rag.model.VectorPoint;
import com.kellen.rag.parser.KnowledgeDocumentParser;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;

import static java.util.Map.entry;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 解析结果怎么变成切片：去重、条数上限、payload 里哪些字段以任务为准。 */
class DocumentIndexerTest {

    private static final long REVISION = Instant.parse("2026-01-05T02:00:00Z").toEpochMilli();

    private final RagVectorProperties properties = new RagVectorProperties();
    private final KnowledgeDocumentParser parser = mock(KnowledgeDocumentParser.class);
    private final InMemoryVectors vectors = new InMemoryVectors();
    private final DocumentIndexer indexer = new DocumentIndexer(properties, parser,
            texts -> texts.stream().map(text -> new float[]{text.length()}).toList(), vectors);

    /** 检索、文档管理和图谱都从这里取字段，少一个或写错一个都要看得出来。 */
    @Test
    void aChunkCarriesEverythingOthersReadFromIt() {
        KnowledgeChunkDraft chunk = new KnowledgeChunkDraft("xlsx-row", "表", "第2行 / 片段1", "正文", Map.of("row", 2));
        KnowledgeChunkDraft same = new KnowledgeChunkDraft("xlsx-row", "表", "第9行 / 片段1", "正文", Map.of("row", 9));
        IndexPlan plan = plan(chunk, same, row(10, "乙"));

        VectorPoint point = indexer.embed(task(), plan, plan.chunks()).getFirst();

        String hash = DocumentPayload.contentHash("正文");
        String id = DocumentPayload.chunkId("doc-1", hash);
        assertThat(point.id()).isEqualTo(id);
        assertThat(point.vector()).containsExactly(2);
        assertThat(point.payload()).isEqualTo(Map.ofEntries(entry("tenant_id", "100"), entry("knowledge_base", "kb"),
                entry("document_id", "doc-1"), entry("document_code", "guide"), entry("document_version", 2),
                entry("document_revision", REVISION), entry("document_status", "STAGING"), entry("document_title", "指南"),
                entry("source_name", "量表.xlsx"), entry("source_type", "xlsx"), entry("file_sha256", "a".repeat(64)),
                entry("chunk_id", id), entry("chunk_index", 0), entry("chunk_type", "xlsx-row"), entry("section_path", "表"),
                entry("source_locator", "第2行 / 片段1"), entry("source_metadata", Map.of("row", 2)),
                entry("duplicate_source_metadata", List.of(Map.of("row", 2), Map.of("row", 9))),
                entry("duplicate_locators", List.of("第2行 / 片段1", "第9行 / 片段1")), entry("duplicate_occurrence_count", 2),
                entry("content", "正文"), entry("content_sha256", hash), entry("embedding_model", "text-embedding-v4"),
                entry("embedding_dimension", 1024), entry("document_chunk_count", 2), entry("duplicate_chunk_count", 1),
                entry("ingested_at", "2026-01-05T02:00:00Z")));
        properties.setHybridWriteEnabled(true);
        assertThat(indexer.embed(task(), plan, plan.chunks()).getFirst().payload())
                .containsEntry("sparse_model", LexicalSparseVector.MODEL);
    }

    @Test
    void parserMetadataCannotOverrideTenantStatusOrVersion() {
        Map<String, Object> metadata = Map.of("tenant_id", "999", "knowledge_base", "other", "document_status", "ACTIVE",
                "document_version", 999, "page", 1);
        IndexPlan plan = plan(new KnowledgeChunkDraft("pdf-text", "第1页", "第1页 / 区块1", "正文", metadata));

        assertThat(indexer.embed(task(), plan, plan.chunks()).getFirst().payload())
                .containsEntry("tenant_id", "100").containsEntry("knowledge_base", "kb")
                .containsEntry("document_status", "STAGING").containsEntry("document_version", 2)
                .containsEntry("source_metadata", metadata);
    }

    @Test
    void rowsWithTheSameContentBecomeOneChunkThatKeepsEveryPlace() {
        IndexPlan plan = plan(row(2, "甲"), row(3, "乙"), row(9, "甲"));

        assertThat(plan.size()).isEqualTo(2);
        assertThat(plan.duplicateCount()).isEqualTo(1);
        assertThat(plan.chunks()).extracting(IndexPlan.IndexedChunk::index).containsExactly(0, 1);
        assertThat(plan.chunks().getFirst().locators()).containsExactly("第2行", "第9行");
    }

    @Test
    void theSameContentAlwaysGetsTheSameIdSoRewritingOnlyReplacesItself() {
        assertThat(plan(row(2, "甲"), row(3, "乙")).chunks()).extracting(IndexPlan.IndexedChunk::id)
                .isEqualTo(plan(row(2, "甲"), row(3, "乙")).chunks().stream().map(IndexPlan.IndexedChunk::id).toList())
                .doesNotHaveDuplicates();
    }

    @Test
    void onlyChunksNotWrittenYetAreBatched() {
        IndexPlan plan = plan(IntStream.range(0, 7).mapToObj(index -> row(index, "第" + index + "条"))
                .toArray(KnowledgeChunkDraft[]::new));
        Set<String> written = Set.of(plan.chunks().get(0).id(), plan.chunks().get(3).id());

        assertThat(plan.missing(written, 2)).extracting(batch -> batch.stream().map(IndexPlan.IndexedChunk::index).toList())
                .containsExactly(List.of(1, 2), List.of(4, 5), List.of(6));
        assertThat(plan.missing(Set.of(), 10)).hasSize(1);
    }

    @Test
    void moreThanTenThousandPiecesAreRefusedWithAWayOut() {
        KnowledgeChunkDraft[] tooMany = IntStream.rangeClosed(0, DocumentIndexer.MAX_CHUNKS)
                .mapToObj(index -> row(index, "第" + index + "条")).toArray(KnowledgeChunkDraft[]::new);

        assertThatThrownBy(() -> plan(tooMany)).isInstanceOf(DocumentRejectedException.class)
                .hasMessageContaining("10001 条").hasMessageContaining("拆成几份");
    }

    @Test
    void anythingMissingOrOfTheWrongSizeIsNotActivated() {
        RagIngestionTask task = task();
        IndexPlan plan = plan(row(2, "甲"));
        vectors.ensureCollection(VectorWorkload.BULK);
        indexer.stage(indexer.embed(task, plan, plan.chunks()));
        task.setTotalCount(1);
        assertThat(indexer.activate(task)).as("配置的维度是 1024，写进去的只有 1").isFalse();
        properties.setEmbeddingDimension(1);
        task.setTotalCount(2);
        assertThat(indexer.activate(task)).as("少了一条").isFalse();
        task.setTotalCount(1);
        assertThat(indexer.activate(task)).isTrue();
    }

    /** 启用之后断了一下，接着做之前用户把它停用了：不能又启用回来。 */
    @Test
    void activatingAgainDoesNotBringBackWhatWasDeactivatedMeanwhile() {
        RagIngestionTask task = task();
        IndexPlan plan = plan(row(2, "甲"));
        properties.setEmbeddingDimension(1);
        task.setTotalCount(1);
        vectors.ensureCollection(VectorWorkload.BULK);
        indexer.stage(indexer.embed(task, plan, plan.chunks()));
        assertThat(indexer.activate(task)).isTrue();
        vectors.setPayload(VectorWorkload.BULK, Map.of("tenant_id", "100"), Map.of("document_status", "DELETED"));

        assertThat(indexer.activate(task)).isTrue();

        assertThat(vectors.chunks("document_status", "DELETED")).hasSize(1);
    }

    @Test
    void nothingIsDeletedForATaskThatNeverWroteAnything() {
        VectorStoreClient vectors = mock(VectorStoreClient.class);
        DocumentIndexer indexer = new DocumentIndexer(properties, parser, texts -> List.of(), vectors);
        indexer.abandon(task()); // 有版次，但集合已经不在了
        when(vectors.collectionExists(VectorWorkload.BULK)).thenReturn(true);
        RagIngestionTask queued = task();
        queued.setDocumentRevision(null);
        indexer.abandon(queued);

        verify(vectors, never()).delete(any(), any(), any());
        indexer.abandon(task());
        verify(vectors).delete(VectorWorkload.BULK, Map.of("tenant_id", "100", "document_id", "doc-1",
                "document_revision", REVISION, "document_status", "STAGING"), Map.of());
    }

    private IndexPlan plan(KnowledgeChunkDraft... chunks) {
        when(parser.parse(any(), any(), any())).thenReturn(new ParsedKnowledgeDocument("指南", "量表.xlsx", "xlsx", List.of(chunks)));
        return indexer.plan(task(), new byte[0]);
    }

    private static KnowledgeChunkDraft row(int number, String text) {
        return new KnowledgeChunkDraft("xlsx-row", "表", "第" + number + "行",
                "文档: 指南\n位置: 表 / 第" + number + "行 / 片段1\n表头语义与记录:\n- 内容: " + text);
    }

    private static RagIngestionTask task() {
        RagIngestionTask task = new RagIngestionTask();
        task.setTenantId("100");
        task.setKnowledgeBase("kb");
        task.setDocumentId("doc-1");
        task.setDocumentCode("guide");
        task.setDocumentTitle("指南");
        task.setSourceName("量表.xlsx");
        task.setFileSha256("a".repeat(64));
        task.setDocumentVersion(2);
        task.setDocumentRevision(REVISION);
        return task;
    }
}
