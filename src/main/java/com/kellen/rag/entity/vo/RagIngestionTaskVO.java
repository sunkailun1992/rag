package com.kellen.rag.entity.vo;

import com.kellen.rag.entity.enums.RagIngestionStage;
import com.kellen.rag.entity.enums.RagIngestionStatus;
import com.kellen.rag.entity.enums.RagIngestionWaitReason;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

/**
 * 文档摄取任务的状态与进度。
 *
 * @param documentId      文档 ID，解析后才有
 * @param documentVersion 文档版本，解析后才有
 * @param stage           走到哪一步；完成时停在 GRAPH
 * @param searchable      文档已启用，现在就能检索
 * @param reused          同一份文件早已启用，没有重新写入
 * @param processedCount  已写入的切片数
 * @param totalCount      切片总数，解析完之前是 0
 * @param waitReason      等待原因，只在 WAITING 时有
 * @param nextRunAt       下一次尝试的时刻，只在 WAITING 时有
 * @param failureCode     失败代码，只在 FAILED 时有
 * @param failureMessage  失败原因，可以直接给用户看，只在 FAILED 时有
 * @param retryable       失败了，而且原样重试可能有用
 * @param graph           图谱进度，走到图谱阶段才有；没有配置图谱时为空
 */
@Schema(description = "文档摄取任务的状态与进度")
public record RagIngestionTaskVO(
        String id,
        String knowledgeBase,
        String sourceName,
        long fileSize,
        String fileSha256,
        String title,
        String documentCode,
        String documentId,
        Integer documentVersion,
        RagIngestionStatus status,
        RagIngestionStage stage,
        boolean searchable,
        boolean reused,
        int processedCount,
        int totalCount,
        RagIngestionWaitReason waitReason,
        String nextRunAt,
        String failureCode,
        String failureMessage,
        boolean retryable,
        String createdAt,
        String updatedAt,
        Graph graph
) {

    /**
     * 图谱进度。
     *
     * @param sourceCount          要抽取的切片数
     * @param processedSourceCount 已处理完的，含跳过的
     * @param skippedSourceCount   抽不出合格关系而跳过的
     * @param skippedSources       跳过的明细，最多 20 条
     */
    @Schema(description = "图谱进度")
    public record Graph(
            String status,
            int sourceCount,
            int processedSourceCount,
            int nodeCount,
            int edgeCount,
            int skippedSourceCount,
            List<GraphSkippedSourceVO> skippedSources
    ) {
    }
}
