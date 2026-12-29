package com.kellen.rag.entity.enums;

import com.baomidou.mybatisplus.annotation.IEnum;

/**
 * 文档摄取任务做到哪一步。
 */
public enum RagIngestionStage implements IEnum<String> {

    /** 解析文件。 */
    PARSE,
    /** 分批向量化并写成暂存切片。 */
    EMBED,
    /** 读回校验并启用。 */
    ACTIVATE,
    /** 生成图谱；走到这一步文档已经能检索。 */
    GRAPH,
    /** 放弃之后清理暂存切片。 */
    CLEANUP;

    @Override
    public String getValue() {
        return name();
    }
}
