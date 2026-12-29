package com.kellen.rag.service.impl;

import com.kellen.rag.client.VectorStoreClient;
import com.kellen.rag.client.VectorWorkload;
import com.kellen.rag.exception.ExternalServiceException;
import com.kellen.rag.model.StoredVectorPoint;
import com.kellen.rag.model.VectorPoint;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;

/**
 * 内存里的向量库：条件匹配、覆盖与“已启用的不覆盖”照 QdrantVectorStoreClient 发出的请求做，请求本身由它自己的用例验。
 * 集合没建之前读写都报 404；每个带条件的请求都得限定租户，漏了就报错。
 */
class InMemoryVectors implements VectorStoreClient {

    private final Map<String, VectorPoint> points = new LinkedHashMap<>();
    private boolean created;

    /** 用例核对用：满足条件的切片。 */
    List<Map<String, Object>> chunks(String field, Object value) {
        return points.values().stream().map(VectorPoint::payload).filter(payload -> value.equals(payload.get(field))).toList();
    }

    @Override
    public boolean collectionExists(VectorWorkload workload) {
        return created;
    }

    @Override
    public void ensureCollection(VectorWorkload workload) {
        created = true;
    }

    @Override
    public void upsert(VectorWorkload workload, List<VectorPoint> batch) {
        requireCollection();
        for (VectorPoint point : batch) {
            VectorPoint stored = points.get(point.id());
            if (stored == null || !DocumentPayload.ACTIVE.equals(stored.payload().get("document_status"))) {
                points.put(point.id(), new VectorPoint(point.id(), point.vector(), new LinkedHashMap<>(point.payload())));
            }
        }
    }

    @Override
    public void delete(VectorWorkload workload, Map<String, Object> exactFilter, Map<String, Object> except) {
        requireCollection();
        if (!exactFilter.containsKey("tenant_id")
                || Stream.of(exactFilter, except).anyMatch(filter -> filter.values().stream().anyMatch(Objects::isNull))) {
            throw new IllegalArgumentException("删除切片的条件不完整");
        }
        points.values().removeIf(point -> matches(point, exactFilter)
                && except.entrySet().stream().noneMatch(entry -> same(point, entry)));
    }

    @Override
    public List<StoredVectorPoint> scroll(VectorWorkload workload, Map<String, Object> exactFilter, int limit,
                                          boolean withVector) {
        return matching(exactFilter).limit(limit).map(point -> new StoredVectorPoint(point.id(),
                new LinkedHashMap<>(point.payload()), withVector ? point.vector().length : 0)).toList();
    }

    @Override
    public List<StoredVectorPoint> scrollPayload(VectorWorkload workload, Map<String, Object> exactFilter, int limit,
                                                 Set<String> includeFields) {
        List<StoredVectorPoint> selected = scroll(workload, exactFilter, limit, false);
        selected.forEach(point -> point.payload().keySet().retainAll(includeFields));
        return selected;
    }

    @Override
    public void setPayload(VectorWorkload workload, Map<String, Object> exactFilter, Map<String, Object> payload) {
        matching(exactFilter).forEach(point -> point.payload().putAll(payload));
    }

    @Override
    public long count(VectorWorkload workload, Map<String, Object> exactFilter) {
        return matching(exactFilter).count();
    }

    private void requireCollection() {
        if (!created) {
            throw ExternalServiceException.httpFailure("Qdrant", 404);
        }
    }

    private Stream<VectorPoint> matching(Map<String, Object> exactFilter) {
        requireCollection();
        if (!exactFilter.containsKey("tenant_id")) {
            throw new IllegalArgumentException("没有限定租户");
        }
        return points.values().stream().filter(point -> matches(point, exactFilter));
    }

    private static boolean matches(VectorPoint point, Map<String, Object> exactFilter) {
        return exactFilter.entrySet().stream().allMatch(entry -> same(point, entry));
    }

    private static boolean same(VectorPoint point, Map.Entry<String, Object> condition) {
        return Objects.equals(point.payload().get(condition.getKey()), condition.getValue());
    }
}
