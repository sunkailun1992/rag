package com.kellen.rag.service.impl;

import com.kellen.rag.client.VectorStoreClient;
import com.kellen.rag.client.VectorWorkload;
import com.kellen.rag.config.RagVectorProperties;
import com.kellen.rag.entity.vo.RagDocumentVO;
import com.kellen.rag.entity.vo.RagDocumentValidationVO;
import com.kellen.rag.model.StoredVectorPoint;
import com.kellen.rag.service.RagDocumentService;
import com.kellen.rag.service.RagKnowledgeGraphService;
import com.kellen.utils.context.TenantContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.kellen.rag.service.impl.DocumentPayload.number;
import static com.kellen.rag.service.impl.DocumentPayload.text;

/**
 * 基于 Qdrant payload 的文档列表、切片、读回校验与停用。上传见 {@link DefaultRagIngestionService}。
 *
 * <p>调 Qdrant 按操作分类（{@link VectorWorkload}）：单独的校验是批量类；文档列表、切片与删除是交互类，页面在等，每次请求限时更短。</p>
 */
@Service
public class DefaultRagDocumentService implements RagDocumentService {

    /** 列表用到的字段；不取切片正文，它占了绝大部分体积。 */
    private static final Set<String> SUMMARY_FIELDS = Set.of("document_id", "knowledge_base", "document_code",
            "document_title", "source_name", "source_type", "document_version", "document_status",
            "document_chunk_count", "duplicate_chunk_count", "file_sha256", "ingested_at");

    private final RagVectorProperties properties;
    private final VectorStoreClient vectorStoreClient;
    private final RagKnowledgeGraphService graphService;

    public DefaultRagDocumentService(RagVectorProperties properties, VectorStoreClient vectorStoreClient,
                                     RagKnowledgeGraphService graphService) {
        this.properties = properties;
        this.vectorStoreClient = vectorStoreClient;
        this.graphService = graphService;
    }

    @Override
    public List<RagDocumentVO> list(String knowledgeBase) {
        String tenantId = requireTenant();
        if (!vectorStoreClient.collectionExists(VectorWorkload.INTERACTIVE)) {
            return List.of();
        }
        Map<String, Object> filters = new LinkedHashMap<>();
        filters.put("tenant_id", tenantId);
        if (StringUtils.hasText(knowledgeBase)) {
            filters.put("knowledge_base", DocumentPayload.safeCode(knowledgeBase, null, "知识库编码"));
        }
        filters.put("chunk_index", 0); // 每份文档只取第一片，切片再多也不拖慢列表
        Map<String, StoredVectorPoint> documents = new LinkedHashMap<>();
        for (StoredVectorPoint point : vectorStoreClient.scrollPayload(VectorWorkload.INTERACTIVE, filters, 10000,
                SUMMARY_FIELDS)) {
            // 还在写的由上传任务显示进度。
            if (!DocumentPayload.STAGING.equals(text(point.payload(), "document_status"))) {
                documents.putIfAbsent(text(point.payload(), "document_id"), point);
            }
        }
        return documents.values().stream()
                .map(this::toDocument)
                .sorted(Comparator.comparing(RagDocumentVO::ingestedAt,
                        Comparator.nullsLast(Comparator.reverseOrder())))
                .toList();
    }

    @Override
    public RagDocumentValidationVO validate(String documentId) {
        List<StoredVectorPoint> points = vectorStoreClient.scroll(
                VectorWorkload.BULK, document(requireTenant(), requiredId(documentId)), 10000, true);
        if (points.isEmpty()) {
            return new RagDocumentValidationVO(false, 0, 0, 0, 0, 0);
        }
        int expected = number(points.get(0).payload(), "document_chunk_count");
        int invalidHash = 0;
        int invalidDimension = 0;
        int valid = 0;
        for (StoredVectorPoint point : points) {
            boolean hashValid = DocumentPayload.contentHash(text(point.payload(), "content"))
                    .equals(text(point.payload(), "content_sha256"));
            boolean dimensionValid = point.vectorDimension() == properties.getEmbeddingDimension();
            if (!hashValid) {
                invalidHash++;
            }
            if (!dimensionValid) {
                invalidDimension++;
            }
            if (hashValid && dimensionValid) {
                valid++;
            }
        }
        boolean allValid = points.size() == expected && invalidHash == 0 && invalidDimension == 0;
        return new RagDocumentValidationVO(allValid, expected, points.size(), valid, invalidHash, invalidDimension);
    }

    @Override
    public com.kellen.rag.entity.vo.RagChunkPageVO chunks(String documentId, int limit, String cursor) {
        String tenant = requireTenant();
        String id = requiredId(documentId);
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("切片每页数量必须在1到100之间");
        String offset = null;
        if (StringUtils.hasText(cursor)) {
            try {
                if (cursor.length() > 256) throw new IllegalArgumentException();
                String decoded = new String(java.util.Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
                String[] parts = decoded.split("\\n", -1);
                if (parts.length != 2 || !id.equals(parts[0])) throw new IllegalArgumentException();
                offset = UUID.fromString(parts[1]).toString();
            } catch (IllegalArgumentException exception) {
                throw new IllegalArgumentException("切片游标不合法");
            }
        }
        if (!vectorStoreClient.collectionExists(VectorWorkload.INTERACTIVE)) {
            return new com.kellen.rag.entity.vo.RagChunkPageVO(id, List.of(), null);
        }
        // 每页都重新施加可信租户及文档过滤；游标不能改变可见范围。
        var page = vectorStoreClient.scrollPage(VectorWorkload.INTERACTIVE, document(tenant, id), limit, offset);
        var chunks = page.points().stream().map(point -> {
            Map<String, Object> payload = point.payload();
            if (!tenant.equals(text(payload, "tenant_id")) || !id.equals(text(payload, "document_id"))) {
                throw new IllegalStateException("切片读回范围不匹配");
            }
            Map<String, Object> metadata = new LinkedHashMap<>();
            if (payload.get("source_metadata") instanceof Map<?, ?> source) {
                for (String key : List.of("page", "block_type", "bbox", "ocr_capabilities")) {
                    if (source.get(key) != null) metadata.put(key, source.get(key));
                }
            }
            List<String> duplicates = payload.get("duplicate_locators") instanceof List<?> locators
                    ? locators.stream().filter(String.class::isInstance).map(String.class::cast).toList() : List.of();
            return new com.kellen.rag.entity.vo.RagChunkPageVO.Chunk(text(payload, "chunk_id"),
                    number(payload, "chunk_index"), text(payload, "chunk_type"), text(payload, "section_path"),
                    text(payload, "source_name"), text(payload, "source_locator"), text(payload, "content"),
                    Map.copyOf(metadata), duplicates);
        }).toList();
        String next = page.nextOffset() == null ? null : java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString((id + "\n" + UUID.fromString(page.nextOffset())).getBytes(StandardCharsets.UTF_8));
        return new com.kellen.rag.entity.vo.RagChunkPageVO(id, chunks, next);
    }

    @Override
    public boolean deactivate(String documentId) {
        String tenantId = requireTenant();
        String id = requiredId(documentId);
        long count = vectorStoreClient.count(VectorWorkload.INTERACTIVE, document(tenantId, id));
        if (count == 0) {
            return false;
        }
        var fence = graphService.deactivateDocumentWithFence(id);
        try {
            vectorStoreClient.setPayload(VectorWorkload.INTERACTIVE, document(tenantId, id),
                    Map.of("document_status", DocumentPayload.DELETED));
        } catch (RuntimeException exception) {
            try {
                graphService.restoreDocument(id, fence); // 仅本次屏障票据可恢复，迟到补偿不能清除新删除。
            } catch (RuntimeException ignored) {
                // 原异常优先；即使恢复失败也只会暂时少展示图谱，不会暴露已停用文档。
            }
            throw exception;
        }
        return true;
    }

    private RagDocumentVO toDocument(StoredVectorPoint point) {
        Map<String, Object> payload = point.payload();
        String hash = text(payload, "file_sha256");
        return new RagDocumentVO(
                text(payload, "document_id"),
                text(payload, "knowledge_base"),
                text(payload, "document_code"),
                text(payload, "document_title"),
                text(payload, "source_name"),
                text(payload, "source_type"),
                number(payload, "document_version"),
                text(payload, "document_status"),
                number(payload, "document_chunk_count"),
                number(payload, "duplicate_chunk_count"),
                hash.length() > 12 ? hash.substring(0, 12) : hash,
                text(payload, "ingested_at")
        );
    }

    private static Map<String, Object> document(String tenantId, String documentId) {
        Map<String, Object> filter = new LinkedHashMap<>();
        filter.put("tenant_id", tenantId);
        filter.put("document_id", documentId);
        return filter;
    }

    private String requireTenant() {
        String tenantId = TenantContextHolder.getTenantId();
        if (!StringUtils.hasText(tenantId)) {
            throw new IllegalStateException("缺少当前租户上下文");
        }
        return tenantId;
    }

    private String requiredId(String value) {
        if (!StringUtils.hasText(value) || value.length() > 64) {
            throw new IllegalArgumentException("文档 ID 不合法");
        }
        return value;
    }
}
