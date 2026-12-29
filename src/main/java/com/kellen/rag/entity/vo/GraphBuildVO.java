package com.kellen.rag.entity.vo;

import java.util.List;

/**
 * 异步派生图任务状态；已接收与完成分别表达，错误只返回受控代码。
 *
 * @param sourceCount          本次要抽取的切片数
 * @param processedSourceCount 已处理完的切片数，含跳过的
 * @param skippedSourceCount   抽不出合格关系而跳过的切片数
 * @param skippedSources       跳过的明细，最多 20 条
 */
public record GraphBuildVO(
        String buildId,
        String knowledgeBase,
        String status,
        int documentCount,
        int processedDocumentCount,
        int nodeCount,
        int edgeCount,
        String errorCode,
        String createdAt,
        String updatedAt,
        int sourceCount,
        int processedSourceCount,
        int skippedSourceCount,
        List<GraphSkippedSourceVO> skippedSources
) {
}
