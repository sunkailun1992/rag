package com.kellen.rag.client;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.kellen.rag.config.RagVectorProperties;
import com.kellen.rag.exception.ExternalServiceException;
import com.kellen.rag.model.StoredVectorPoint;
import com.kellen.rag.model.VectorPoint;
import com.kellen.resilience.FleetResilience;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.HashSet;
import java.util.regex.Pattern;

/**
 * Qdrant REST 向量存储客户端。
 *
 * <p>按操作分两个熔断目标（{@link VectorWorkload}），调用方每次指明是哪一类。交互类每次请求按
 * {@code rag.vector.interactive-timeout-millis} 限时，批量类保留各操作原来的时限；时限都管到正文收完。连接超时
 * {@code rag.vector.connect-timeout-millis} 在建客户端时读取，改了要重启。</p>
 */
@Component
public class QdrantVectorStoreClient extends JsonHttpSupport implements VectorStoreClient {

    private static final Pattern SAFE_COLLECTION = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    private static final List<String> KEYWORD_INDEX_FIELDS = List.of(
            "tenant_id", "knowledge_base", "document_id", "document_code", "document_status",
            "file_sha256", "content_sha256", "sparse_model"
    );

    /** 翻页拿回来的正文大，让 Qdrant 压缩后再传；其余请求的响应很小，不用压。 */
    private static final Map<String, String> COMPRESSED = Map.of("Accept-Encoding", "gzip");

    private final RagVectorProperties properties;
    private final OperationBreaker interactive;
    private final OperationBreaker bulk;

    /**
     * 服务里用的构造器：熔断用 utils 自动配置的那一个，没有时（只起部分 Bean 的测试）不加熔断。
     *
     * @param objectMapper JSON
     * @param properties   向量配置
     * @param resilience   熔断与并发上限
     */
    @Autowired
    public QdrantVectorStoreClient(ObjectMapper objectMapper, RagVectorProperties properties,
                                   ObjectProvider<FleetResilience> resilience) {
        this(objectMapper, properties, resilience.getIfAvailable(FleetResilience::disabled));
    }

    /**
     * @param objectMapper JSON
     * @param properties   向量配置
     * @param resilience   熔断与并发上限
     */
    public QdrantVectorStoreClient(ObjectMapper objectMapper, RagVectorProperties properties,
                                   FleetResilience resilience) {
        super(objectMapper, "Qdrant", Duration.ofMillis(bounded(properties.getConnectTimeoutMillis(), 100, 10000)));
        this.properties = properties;
        this.interactive = new OperationBreaker(resilience, VectorWorkload.INTERACTIVE.target(), "Qdrant");
        this.bulk = new OperationBreaker(resilience, VectorWorkload.BULK.target(), "Qdrant");
    }

    @Override
    public boolean collectionExists(VectorWorkload workload) {
        requireConfig();
        int collectionStatus = status(collectionUrl(), Map.of(), timeout(workload, 15), breaker(workload));
        if (collectionStatus == 404) {
            int apiStatus = status(collectionsUrl(), Map.of(), timeout(workload, 15), breaker(workload));
            if (apiStatus >= 200 && apiStatus < 300) {
                return false;
            }
            throw ExternalServiceException.httpFailure("Qdrant API", apiStatus);
        }
        if (collectionStatus < 200 || collectionStatus >= 300) {
            throw ExternalServiceException.httpFailure("Qdrant", collectionStatus);
        }
        return true;
    }

    @Override
    public void ensureCollection(VectorWorkload workload) {
        requireConfig();
        int collectionStatus = status(collectionUrl(), Map.of(), timeout(workload, 15), breaker(workload));
        if (collectionStatus == 404) {
            // payload 常驻内存：知识库切片规模小，放在 NAS 机械盘上时重启或空闲后首个检索的召回与图扩展回读会冷读变慢，
            // 可能超出 0.4 秒图扩展预算。已有集合不在此处改动，由运维按 README 显式更新。
            Map<String, Object> schema = new LinkedHashMap<>(Map.of(
                    "vectors", Map.of(
                            "size", properties.getEmbeddingDimension(),
                            "distance", "Cosine"
                    ),
                    "on_disk_payload", false
            ));
            if (properties.isHybridWriteEnabled()) schema.put("sparse_vectors",
                    Map.of(LexicalSparseVector.MODEL, Map.of("modifier", "idf")));
            put(collectionUrl(), schema, Map.of(), timeout(workload, 60), breaker(workload));
        } else if (collectionStatus < 200 || collectionStatus >= 300) {
            throw ExternalServiceException.httpFailure("Qdrant", collectionStatus);
        }
        if (properties.isHybridWriteEnabled()) {
            JsonNode collection = get(collectionUrl(), Map.of(), timeout(workload, 30), breaker(workload));
            if (!collection.path("result").path("config").path("params").path("sparse_vectors")
                    .path(LexicalSparseVector.MODEL).path("modifier").asText().equals("idf")) {
                throw new IllegalStateException("混合索引尚未准备，请先执行显式 schema/回填迁移");
            }
        }
        for (String field : KEYWORD_INDEX_FIELDS) {
            ensureIndex(workload, field, "keyword");
        }
        // 文档列表只取每份文档的第一片，靠它过滤。
        ensureIndex(workload, "chunk_index", "integer");
    }

    private void ensureIndex(VectorWorkload workload, String field, String schema) {
        put(collectionUrl() + "/index?wait=true", Map.of(
                "field_name", field,
                "field_schema", schema
        ), Map.of(), timeout(workload, 60), breaker(workload));
    }

    @Override
    public void upsert(VectorWorkload workload, List<VectorPoint> points) {
        if (points == null || points.isEmpty()) {
            return;
        }
        List<Map<String, Object>> bodyPoints = points.stream().map(point -> {
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("id", point.id());
            value.put("vector", properties.isHybridWriteEnabled()
                    ? Map.of("", point.vector(), LexicalSparseVector.MODEL,
                            LexicalSparseVector.encode(String.valueOf(point.payload().get("content")))) : point.vector());
            value.put("payload", point.payload());
            return value;
        }).toList();
        // update_filter 只管已有的点，新点照常写入：停顿很久才醒来的旧写入不能把已启用的切片改回暂存。
        put(collectionUrl() + "/points?wait=true", Map.of("points", bodyPoints, "update_filter",
                Map.of("must_not", matches(Map.of("document_status", "ACTIVE")))), Map.of(), timeout(workload, 120),
                breaker(workload));
    }

    @Override
    public void delete(VectorWorkload workload, Map<String, Object> exactFilter, Map<String, Object> except) {
        if (exactFilter.isEmpty() || exactFilter.values().stream().anyMatch(Objects::isNull)
                || except.values().stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException("删除切片的条件不完整");
        }
        post(collectionUrl() + "/points/delete?wait=true", Map.of("filter",
                Map.of("must", matches(exactFilter), "must_not", matches(except))), Map.of(), timeout(workload, 60),
                breaker(workload));
    }

    @Override
    public List<StoredVectorPoint> scroll(VectorWorkload workload, Map<String, Object> exactFilter, int limit,
                                          boolean withVector) {
        int boundedLimit = Math.min(Math.max(limit, 1), 10000);
        List<StoredVectorPoint> points = new ArrayList<>();
        JsonNode offset = null;
        while (points.size() < boundedLimit) {
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("filter", filter(exactFilter));
            // 带向量时一条能有一百多 KB（长切片加上稠密、稀疏两种向量），一页少要一些，别撞上单个响应 32 MiB 的上限。
            request.put("limit", Math.min(withVector ? 64 : 256, boundedLimit - points.size()));
            request.put("with_payload", true);
            request.put("with_vector", withVector);
            if (offset != null && !offset.isNull()) {
                request.put("offset", offset);
            }
            JsonNode result = post(collectionUrl() + "/points/scroll", request, COMPRESSED, timeout(workload, 60),
                    breaker(workload)).path("result");
            for (JsonNode point : result.path("points")) {
                points.add(new StoredVectorPoint(
                        point.path("id").asText(),
                        objectMapper.convertValue(point.path("payload"), new TypeReference<>() { }),
                        vectorDimension(point.path("vector"))
                ));
            }
            offset = result.get("next_page_offset");
            if (offset == null || offset.isNull() || result.path("points").isEmpty()) {
                break;
            }
        }
        return points;
    }

    /** 仅从服务端下载明确选择的身份字段，完整分页；不改变旧全文 scroll 契约。 */
    @Override
    public List<StoredVectorPoint> scrollPayload(VectorWorkload workload, Map<String, Object> exactFilter, int limit,
                                                 Set<String> includeFields) {
        if (includeFields == null || includeFields.isEmpty() || includeFields.size() > 32
                || includeFields.stream().anyMatch(field -> field == null || !field.matches("[a-z][a-z0-9_]{0,63}"))) {
            throw new IllegalArgumentException("payload 投影字段不合法");
        }
        List<String> fields = includeFields.stream().sorted().toList();
        int boundedLimit = Math.min(Math.max(limit, 1), 10000);
        List<StoredVectorPoint> points = new ArrayList<>();
        Set<String> seenOffsets = new HashSet<>();
        JsonNode offset = null;
        while (points.size() < boundedLimit) {
            int pageLimit = Math.min(256, boundedLimit - points.size());
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("filter", filter(exactFilter));
            request.put("limit", pageLimit);
            request.put("with_payload", Map.of("include", fields));
            request.put("with_vector", false);
            if (offset != null) request.put("offset", offset);
            JsonNode result = post(collectionUrl() + "/points/scroll", request, COMPRESSED, timeout(workload, 60),
                    breaker(workload)).path("result");
            JsonNode values = result.path("points");
            if (!values.isArray() || values.size() > pageLimit || !result.has("next_page_offset")) {
                throw ExternalServiceException.httpFailure("Qdrant projection response", 502);
            }
            for (JsonNode point : values) {
                JsonNode payload = point.path("payload");
                JsonNode id = point.path("id");
                if (!payload.isObject() || !(id.isTextual() || id.isIntegralNumber())) {
                    throw ExternalServiceException.httpFailure("Qdrant projection response", 502);
                }
                Map<String, Object> selected = new LinkedHashMap<>();
                for (String field : fields) {
                    if (payload.has(field)) selected.put(field, objectMapper.convertValue(payload.get(field), Object.class));
                }
                points.add(new StoredVectorPoint(id.asText(), selected, 0));
            }
            offset = result.path("next_page_offset");
            if (offset.isNull()) return points;
            // 截断、空页续游标或循环游标均不构成完整快照，不能交给下游发布或清理。
            if (values.isEmpty() || points.size() >= boundedLimit
                    || !(offset.isTextual() || offset.isIntegralNumber()) || !seenOffsets.add(offset.toString())) {
                throw ExternalServiceException.httpFailure("Qdrant projection pagination", 502);
            }
        }
        return points;
    }

    @Override
    public com.kellen.rag.model.VectorPointPage scrollPage(VectorWorkload workload, Map<String, Object> exactFilter,
                                                          int limit, String offset) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("filter", filter(exactFilter));
        request.put("limit", limit);
        request.put("with_payload", true);
        request.put("with_vector", false);
        if (offset != null) request.put("offset", offset);
        JsonNode result = post(collectionUrl() + "/points/scroll", request, COMPRESSED, timeout(workload, 30),
                breaker(workload)).path("result");
        if (!result.path("points").isArray() || result.path("points").size() > limit) {
            throw new IllegalStateException("切片上游响应超过分页范围");
        }
        List<StoredVectorPoint> points = new ArrayList<>();
        for (JsonNode point : result.path("points")) {
            points.add(new StoredVectorPoint(point.path("id").asText(),
                    objectMapper.convertValue(point.path("payload"), new TypeReference<>() { }), 0));
        }
        JsonNode next = result.path("next_page_offset");
        if (offset != null && offset.equals(next.asText())) {
            throw new IllegalStateException("切片上游游标未前进");
        }
        return new com.kellen.rag.model.VectorPointPage(List.copyOf(points),
                next.isMissingNode() || next.isNull() ? null : next.asText());
    }

    @Override
    public void setPayload(VectorWorkload workload, Map<String, Object> exactFilter, Map<String, Object> payload) {
        post(collectionUrl() + "/points/payload?wait=true", Map.of(
                "payload", payload,
                "filter", filter(exactFilter)
        ), Map.of(), timeout(workload, 60), breaker(workload));
    }

    @Override
    public long count(VectorWorkload workload, Map<String, Object> exactFilter) {
        return post(collectionUrl() + "/points/count", Map.of(
                "filter", filter(exactFilter),
                "exact", true
        ), Map.of(), timeout(workload, 60), breaker(workload)).path("result").path("count").asLong();
    }

    /** 交互类每次请求按配置限时；批量类保留各操作原来的时限（秒）。 */
    private Duration timeout(VectorWorkload workload, int bulkSeconds) {
        return switch (workload) {
            case INTERACTIVE -> Duration.ofMillis(bounded(properties.getInteractiveTimeoutMillis(), 100, 60000));
            case BULK -> Duration.ofSeconds(bulkSeconds);
        };
    }

    private OperationBreaker breaker(VectorWorkload workload) {
        return switch (workload) {
            case INTERACTIVE -> interactive;
            case BULK -> bulk;
        };
    }

    private static int bounded(int value, int minimum, int maximum) {
        return Math.max(minimum, Math.min(value, maximum));
    }

    private Map<String, Object> filter(Map<String, Object> exactFilter) {
        return Map.of("must", matches(exactFilter));
    }

    private List<Map<String, Object>> matches(Map<String, Object> exact) {
        return exact.entrySet().stream()
                .filter(entry -> entry.getValue() != null)
                .map(entry -> Map.<String, Object>of(
                        "key", entry.getKey(),
                        "match", Map.of("value", entry.getValue())
                ))
                .toList();
    }

    private int vectorDimension(JsonNode vector) {
        if (vector.isArray()) {
            return vector.size();
        }
        if (vector.isObject()) {
            JsonNode first = vector.get("");
            return first != null && first.isArray() ? first.size() : 0;
        }
        return 0;
    }

    private String collectionUrl() {
        return collectionsUrl() + "/" + properties.getCollectionName();
    }

    private String collectionsUrl() {
        requireConfig();
        return properties.getQdrantUrl().replaceAll("/+$", "") + "/collections";
    }

    private void requireConfig() {
        if (!StringUtils.hasText(properties.getQdrantUrl())) {
            throw new IllegalStateException("Qdrant 地址未配置");
        }
        if (!SAFE_COLLECTION.matcher(properties.getCollectionName()).matches()) {
            throw new IllegalStateException("Qdrant collection 名称不合法");
        }
    }
}
