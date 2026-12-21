package com.kellen.rag.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * RAG 向量存储与模型配置。
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "rag.vector")
public class RagVectorProperties {

    private boolean enabled = true;
    /** schema 已准备后启用，摄取时原子写 dense+sparse，停用/换版共享同一 payload 状态。 */
    private boolean hybridWriteEnabled = false;
    private String qdrantUrl;
    /** 连 Qdrant 的连接超时，毫秒，取 100–10000；改后重启 rag 生效。向量化另有自己的 10 秒，不受它影响。 */
    private int connectTimeoutMillis = 2000;
    /**
     * 交互类操作（文档列表、切片、删除与图谱）每次请求 Qdrant 的总时限，毫秒，含正文，取 100–60000；改后重启 rag 生效。
     * 上传与校验不受它影响，保留各自原来的时限。
     */
    private int interactiveTimeoutMillis = 7000;
    private String collectionName = "knowledge-vectors";
    private String defaultKnowledgeBase = "general-knowledge";
    private String qwenBaseUrl;
    private String qwenApiKey;
    private String embeddingModel = "text-embedding-v4";
    private int embeddingDimension = 1024;
    private int embeddingBatchSize = 10;
    private int vectorBatchSize = 64;
    private int candidateCount = 30;
    private int topK = 6;
    private double similarityThreshold = 0.2D;
    private int maxContextCharacters = 12000;
    private long maxFileBytes = 20L * 1024 * 1024;
    private long maxUncompressedBytes = 50L * 1024 * 1024;
    private int maxRows = 10000;
    private int maxChunkCharacters = 6000;
}
