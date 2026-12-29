package com.kellen.rag.service.impl;

import com.kellen.rag.model.KnowledgeChunkDraft;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 一份文件解析、去重之后要写入的切片。
 *
 * @param sourceType     文件类型
 * @param duplicateCount 内容重复、被合并掉的条数
 * @param chunks         切片，按 {@code chunk_index} 排好
 */
record IndexPlan(String sourceType, int duplicateCount, List<IndexedChunk> chunks) {

    int size() {
        return chunks.size();
    }

    /** 还没写过的切片，按批切好。 */
    List<List<IndexedChunk>> missing(Set<String> written, int batchSize) {
        List<IndexedChunk> missing = chunks.stream().filter(chunk -> !written.contains(chunk.id())).toList();
        List<List<IndexedChunk>> batches = new ArrayList<>();
        for (int start = 0; start < missing.size(); start += batchSize) {
            batches.add(missing.subList(start, Math.min(missing.size(), start + batchSize)));
        }
        return batches;
    }

    /**
     * 一条切片。
     *
     * @param id          切片 ID，由文档 ID 与内容摘要算出，同样的内容重写还是同一个
     * @param index       在文档里的序号
     * @param contentHash 内容摘要
     * @param draft       内容与定位
     * @param locators    内容相同的各处位置
     * @param metadata    内容相同的各处元数据
     */
    record IndexedChunk(String id, int index, String contentHash, KnowledgeChunkDraft draft, List<String> locators,
                        List<Map<String, Object>> metadata) {
    }
}
