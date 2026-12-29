package com.kellen.rag.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.kellen.entity.TenantEntityBase;
import com.kellen.rag.entity.enums.RagIngestionStage;
import com.kellen.rag.entity.enums.RagIngestionStatus;
import com.kellen.rag.entity.enums.RagIngestionWaitReason;
import lombok.Getter;
import lombok.Setter;

import java.time.OffsetDateTime;

/**
 * 文档摄取任务。各列含义见迁移脚本 {@code V3__create_rag_ingestion_task.sql} 的列注释。
 */
@Getter
@Setter
@TableName("rag_ingestion_task")
public class RagIngestionTask extends TenantEntityBase {

    private String knowledgeBase;
    private String sourceName;
    private String documentTitle;
    private String documentCode;
    private String fileSha256;
    private Long fileSize;

    /** 最大 20 MB，查询一律不带出，只在开始处理时单独读。 */
    @TableField(select = false)
    private byte[] fileContent;

    private String documentId;
    private Integer documentVersion;
    private Long documentRevision;
    private Boolean reused;
    private RagIngestionStatus status;
    private RagIngestionStage stage;
    private Integer processedCount;
    private Integer totalCount;
    private RagIngestionWaitReason waitReason;
    private String failureCode;
    private String failureMessage;
    private Integer failureCount;
    private Integer recoveryCount;
    private String leaseOwner;
    private OffsetDateTime leaseUntil;
    private OffsetDateTime nextRunTime;
    private OffsetDateTime submittedTime;
    private OffsetDateTime progressTime;
    private OffsetDateTime finishedTime;
    private Integer graphAttempt;
    private Integer graphUncertainCount;
    private String graphBuildId;
    private String graphStatus;
    private Integer graphSourceCount;
    private Integer graphProcessedCount;
    private Integer graphNodeCount;
    private Integer graphEdgeCount;
    private Integer graphSkippedCount;
    private String graphSkippedSources;
    private OffsetDateTime graphStartedTime;
}
