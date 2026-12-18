package com.kellen.rag.client;

import com.kellen.rag.model.StoredVectorPoint;
import com.kellen.rag.model.VectorPoint;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Qdrant 向量存储端口。
 *
 * <p>每个方法的第一个参数指明这次属于哪一类操作（{@link VectorWorkload}）：同一个读写方法两类都在用，两类各算各的熔断与限时。</p>
 */
public interface VectorStoreClient {

    boolean collectionExists(VectorWorkload workload);

    void ensureCollection(VectorWorkload workload);

    void upsert(VectorWorkload workload, List<VectorPoint> points);

    List<StoredVectorPoint> scroll(VectorWorkload workload, Map<String, Object> exactFilter, int limit,
                                   boolean withVector);

    /** 显式选择来源身份字段；适配器不得静默退回下载全文。 */
    default List<StoredVectorPoint> scrollPayload(VectorWorkload workload, Map<String, Object> exactFilter, int limit,
                                                  Set<String> includeFields) {
        throw new UnsupportedOperationException("向量存储未实现 payload 字段投影查询");
    }

    default com.kellen.rag.model.VectorPointPage scrollPage(VectorWorkload workload, Map<String, Object> exactFilter,
                                                            int limit, String offset) {
        throw new UnsupportedOperationException("向量存储未实现分页查询");
    }

    void setPayload(VectorWorkload workload, Map<String, Object> exactFilter, Map<String, Object> payload);

    long count(VectorWorkload workload, Map<String, Object> exactFilter);
}
