package com.kellen.rag.service.impl;

import com.kellen.rag.client.EmbeddingClient;
import com.kellen.rag.client.LexicalSparseVector;
import com.kellen.rag.client.VectorStoreClient;
import com.kellen.rag.client.VectorWorkload;
import com.kellen.rag.config.RagVectorProperties;
import com.kellen.rag.entity.RagIngestionTask;
import com.kellen.rag.exception.DocumentRejectedException;
import com.kellen.rag.model.KnowledgeChunkDraft;
import com.kellen.rag.model.ParsedKnowledgeDocument;
import com.kellen.rag.model.StoredVectorPoint;
import com.kellen.rag.model.VectorPoint;
import com.kellen.rag.parser.KnowledgeDocumentParser;
import com.kellen.rag.service.impl.IndexPlan.IndexedChunk;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 把一份文件变成可检索的切片：解析、分批写成暂存、读回校验后启用。
 *
 * <p>每一步都能重做：切片 ID 由内容算出，重写只会覆盖自己；接着做时只补没写的。暂存切片都带任务的版次，清理只认版次，
 * 不会碰到同一份文件后来重新上传的内容。什么时候重试、任务还归不归本实例，由 {@link RagIngestionProcessor} 管。</p>
 */
@Component
public class DocumentIndexer {

    /** 一份文件最多多少条切片：读回校验与图谱来源快照一次最多取这么多。 */
    static final int MAX_CHUNKS = 10000;

    private static final Set<String> IDENTITY_FIELDS = Set.of("document_id", "document_title", "document_code",
            "document_version", "document_revision", "document_chunk_count");

    private final RagVectorProperties properties;
    private final KnowledgeDocumentParser parser;
    private final EmbeddingClient embeddingClient;
    private final VectorStoreClient vectors;

    public DocumentIndexer(RagVectorProperties properties, KnowledgeDocumentParser parser,
                           EmbeddingClient embeddingClient, VectorStoreClient vectors) {
        this.properties = properties;
        this.parser = parser;
        this.embeddingClient = embeddingClient;
        this.vectors = vectors;
    }

    /** 准备好集合与索引，再看同一份文件是不是已经启用。 */
    Optional<ActiveDocument> findActive(RagIngestionTask task) {
        vectors.ensureCollection(VectorWorkload.BULK);
        Map<String, Object> filter = firstChunk(task);
        filter.put("file_sha256", task.getFileSha256());
        filter.put("document_status", DocumentPayload.ACTIVE);
        return vectors.scrollPayload(VectorWorkload.BULK, filter, 100, IDENTITY_FIELDS).stream().findFirst()
                .map(StoredVectorPoint::payload)
                .map(payload -> new ActiveDocument(DocumentPayload.text(payload, "document_title"),
                        DocumentPayload.text(payload, "document_code"),
                        DocumentPayload.number(payload, "document_version"),
                        DocumentPayload.longNumber(payload, "document_revision"),
                        DocumentPayload.number(payload, "document_chunk_count")));
    }

    /** 解析并合并内容相同的切片。 */
    IndexPlan plan(RagIngestionTask task, byte[] content) {
        ParsedKnowledgeDocument parsed = parser.parse(task.getSourceName(), task.getDocumentTitle(), content);
        Map<String, List<KnowledgeChunkDraft>> unique = new LinkedHashMap<>();
        for (KnowledgeChunkDraft chunk : parsed.chunks()) {
            unique.computeIfAbsent(DocumentPayload.contentHash(chunk.content()), ignored -> new ArrayList<>()).add(chunk);
        }
        if (unique.size() > MAX_CHUNKS) {
            throw new DocumentRejectedException("文件里有 " + unique.size() + " 条内容，超过单个文件 " + MAX_CHUNKS
                    + " 条的上限，请拆成几份再传");
        }
        List<IndexedChunk> chunks = new ArrayList<>(unique.size());
        unique.forEach((hash, same) -> chunks.add(new IndexedChunk(DocumentPayload.chunkId(task.getDocumentId(), hash),
                chunks.size(), hash, same.getFirst(), same.stream().map(KnowledgeChunkDraft::locator).toList(),
                same.stream().map(KnowledgeChunkDraft::metadata).toList())));
        return new IndexPlan(parsed.sourceType(), parsed.chunks().size() - chunks.size(), List.copyOf(chunks));
    }

    /**
     * 第一次处理：清掉这份文件以前没写完的暂存切片，定下编码、版本号与版次。同一份文件同时只有一条任务，这时留着的暂存都是没人要的。
     */
    Edition begin(RagIngestionTask task, Instant now) {
        vectors.delete(VectorWorkload.BULK, Map.of("tenant_id", task.getTenantId(), "document_id", task.getDocumentId(),
                "document_status", DocumentPayload.STAGING), Map.of());
        String code = continuesLegacyCode(task) ? DocumentPayload.legacyCode(task.getDocumentTitle()) : task.getDocumentCode();
        Map<String, Object> sameCode = firstChunk(task);
        sameCode.put("document_code", code);
        int version = 1;
        long revision = now.toEpochMilli();
        for (StoredVectorPoint document : vectors.scrollPayload(VectorWorkload.BULK, sameCode, MAX_CHUNKS, IDENTITY_FIELDS)) {
            version = Math.max(version, DocumentPayload.number(document.payload(), "document_version") + 1);
            // 启用时靠版次分新旧，所以时钟往回拨过也要比旧版本大。
            revision = Math.max(revision, DocumentPayload.longNumber(document.payload(), "document_revision") + 1);
        }
        return new Edition(code, version, revision);
    }

    /** 没填编码，而同名的那份是以前按旧规则编的码、现在还启用着：新版本接着用旧编码，才换得下它。 */
    private boolean continuesLegacyCode(RagIngestionTask task) {
        String title = task.getDocumentTitle();
        return task.getDocumentCode().equals(DocumentPayload.generatedCode(title))
                && active(task, DocumentPayload.legacyCode(title)).stream()
                .anyMatch(document -> title.equals(DocumentPayload.text(document.payload(), "document_title")));
    }

    /**
     * 这个任务已经写好、不用再写的切片 ID。
     *
     * <p>重新识别后结果可能变了：不在这次结果里的删掉；文字没变、序号或总数变了的不算写好，重写一遍就覆盖了。</p>
     */
    Set<String> written(RagIngestionTask task, IndexPlan plan) {
        Map<String, Integer> expected = plan.chunks().stream().collect(Collectors.toMap(IndexedChunk::id, IndexedChunk::index));
        Set<String> written = new HashSet<>();
        for (StoredVectorPoint point : vectors.scrollPayload(VectorWorkload.BULK, revision(task), MAX_CHUNKS,
                Set.of("chunk_id", "chunk_index", "document_chunk_count"))) {
            String chunkId = DocumentPayload.text(point.payload(), "chunk_id");
            Integer index = expected.get(chunkId);
            if (index == null) {
                Map<String, Object> unexpected = revision(task);
                unexpected.put("chunk_id", chunkId);
                vectors.delete(VectorWorkload.BULK, unexpected, Map.of());
            } else if (DocumentPayload.number(point.payload(), "chunk_index") == index
                    && DocumentPayload.number(point.payload(), "document_chunk_count") == plan.size()) {
                written.add(chunkId);
            }
        }
        return written;
    }

    /** 向量化一批切片，不写库。 */
    List<VectorPoint> embed(RagIngestionTask task, IndexPlan plan, List<IndexedChunk> batch) {
        List<float[]> embeddings = embeddingClient.embedDocuments(batch.stream()
                .map(chunk -> chunk.draft().content()).toList());
        List<VectorPoint> points = new ArrayList<>(batch.size());
        for (int index = 0; index < batch.size(); index++) {
            IndexedChunk chunk = batch.get(index);
            points.add(new VectorPoint(chunk.id(), embeddings.get(index), payload(task, plan, chunk)));
        }
        return points;
    }

    void stage(List<VectorPoint> points) {
        vectors.upsert(VectorWorkload.BULK, points);
    }

    /**
     * 读回校验，通过才启用，再把同编码的旧版本换下来，同一份文件以前停用或失败留下的切片删掉。上次做到一半断了的，再做一遍结果一样。
     *
     * @return false 表示写进去的和解析出来的对不上，没有启用
     */
    boolean activate(RagIngestionTask task) {
        if (!verified(task)) {
            return false;
        }
        // 只启用暂存的：上次已经启用、后来又被用户停用的，不能再启用回来。
        vectors.setPayload(VectorWorkload.BULK, staged(task), Map.of("document_status", DocumentPayload.ACTIVE));
        supersede(task);
        vectors.delete(VectorWorkload.BULK, Map.of("tenant_id", task.getTenantId(), "document_id", task.getDocumentId()),
                Map.of("document_revision", task.getDocumentRevision()));
        return true;
    }

    /** 同编码启用着的只留最新的一份，其余标成已替换。重做一遍结果一样。 */
    void supersede(RagIngestionTask task) {
        List<StoredVectorPoint> documents = active(task, task.getDocumentCode());
        // 两个实例同时启用同编码的两份文件，版次可能一样：读回按切片 ID 排序，两边留下的是同一份。
        StoredVectorPoint newest = documents.stream().max(Comparator.comparingLong(point ->
                DocumentPayload.longNumber(point.payload(), "document_revision"))).orElse(null);
        for (StoredVectorPoint document : documents) {
            if (document != newest) {
                vectors.setPayload(VectorWorkload.BULK, Map.of("tenant_id", task.getTenantId(),
                                "document_id", DocumentPayload.text(document.payload(), "document_id")),
                        Map.of("document_status", DocumentPayload.SUPERSEDED));
            }
        }
    }

    /**
     * 放弃之后的清理：没启用的切片删掉；新版本已经启用、旧版本还没来得及换下的，换下来，免得两版一起被检索到。
     *
     * <p>还没定版次说明什么都没写，集合都没有了也就没什么可清。</p>
     */
    void abandon(RagIngestionTask task) {
        if (task.getDocumentRevision() == null || !vectors.collectionExists(VectorWorkload.BULK)) {
            return;
        }
        discard(task);
        supersede(task);
    }

    /** 删掉这个任务写下、还没启用的切片。 */
    void discard(RagIngestionTask task) {
        vectors.delete(VectorWorkload.BULK, staged(task), Map.of());
    }

    private boolean verified(RagIngestionTask task) {
        List<StoredVectorPoint> points = vectors.scroll(VectorWorkload.BULK, revision(task), MAX_CHUNKS, true);
        return points.size() == task.getTotalCount() && points.stream().allMatch(point ->
                point.vectorDimension() == properties.getEmbeddingDimension()
                        && DocumentPayload.contentHash(DocumentPayload.text(point.payload(), "content"))
                        .equals(DocumentPayload.text(point.payload(), "content_sha256")));
    }

    private Map<String, Object> payload(RagIngestionTask task, IndexPlan plan, IndexedChunk chunk) {
        KnowledgeChunkDraft draft = chunk.draft();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("tenant_id", task.getTenantId());
        payload.put("knowledge_base", task.getKnowledgeBase());
        payload.put("document_id", task.getDocumentId());
        payload.put("document_code", task.getDocumentCode());
        payload.put("document_version", task.getDocumentVersion());
        payload.put("document_revision", task.getDocumentRevision());
        payload.put("document_status", DocumentPayload.STAGING);
        payload.put("document_title", task.getDocumentTitle());
        payload.put("source_name", task.getSourceName());
        payload.put("source_type", plan.sourceType());
        payload.put("file_sha256", task.getFileSha256());
        payload.put("chunk_id", chunk.id());
        payload.put("chunk_index", chunk.index());
        payload.put("chunk_type", draft.chunkType());
        payload.put("section_path", draft.sectionPath());
        payload.put("source_locator", draft.locator());
        // 独立命名空间保存解析器元数据，不能覆盖 tenant_id、状态或版本。
        payload.put("source_metadata", draft.metadata());
        payload.put("duplicate_source_metadata", chunk.metadata());
        payload.put("duplicate_locators", chunk.locators());
        payload.put("duplicate_occurrence_count", chunk.locators().size());
        payload.put("content", draft.content());
        payload.put("content_sha256", chunk.contentHash());
        payload.put("embedding_model", properties.getEmbeddingModel());
        payload.put("embedding_dimension", properties.getEmbeddingDimension());
        if (properties.isHybridWriteEnabled()) {
            payload.put("sparse_model", LexicalSparseVector.MODEL);
        }
        payload.put("document_chunk_count", plan.size());
        payload.put("duplicate_chunk_count", plan.duplicateCount());
        // 版次就是第一次处理的时刻；分几次写完，各片的入库时间也一致。
        payload.put("ingested_at", Instant.ofEpochMilli(task.getDocumentRevision()).toString());
        return payload;
    }

    /** 这个编码下启用着的文档，每份一条。 */
    private List<StoredVectorPoint> active(RagIngestionTask task, String code) {
        Map<String, Object> filter = firstChunk(task);
        filter.put("document_code", code);
        filter.put("document_status", DocumentPayload.ACTIVE);
        return vectors.scrollPayload(VectorWorkload.BULK, filter, MAX_CHUNKS, IDENTITY_FIELDS);
    }

    /** 每份文档只看第一片，不下载全部切片。 */
    private static Map<String, Object> firstChunk(RagIngestionTask task) {
        Map<String, Object> filter = new LinkedHashMap<>();
        filter.put("tenant_id", task.getTenantId());
        filter.put("knowledge_base", task.getKnowledgeBase());
        filter.put("chunk_index", 0);
        return filter;
    }

    private static Map<String, Object> revision(RagIngestionTask task) {
        Map<String, Object> filter = new LinkedHashMap<>();
        filter.put("tenant_id", task.getTenantId());
        filter.put("document_id", task.getDocumentId());
        filter.put("document_revision", task.getDocumentRevision());
        return filter;
    }

    private static Map<String, Object> staged(RagIngestionTask task) {
        Map<String, Object> filter = revision(task);
        filter.put("document_status", DocumentPayload.STAGING);
        return filter;
    }

    /** 这次写入用的编码、版本号（同编码的最大版本加一）与版次（毫秒时刻，同编码里最大）。 */
    record Edition(String code, int version, long revision) {
    }

    /** 已启用的文档；同一份文件算出的文档 ID 相同，所以只带会不一样的几项。 */
    record ActiveDocument(String title, String code, int version, long revision, int chunkCount) {
    }
}
