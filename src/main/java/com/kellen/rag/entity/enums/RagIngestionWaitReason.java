package com.kellen.rag.entity.enums;

import com.baomidou.mybatisplus.annotation.IEnum;

/**
 * 文档摄取任务在等什么。
 */
public enum RagIngestionWaitReason implements IEnum<String> {

    /** 对方限流。 */
    RATE_LIMITED,
    /** 对方暂时不可用。 */
    UPSTREAM_UNAVAILABLE,
    /** 图谱服务正忙：排队满了，或者正在做整库同步。 */
    GRAPH_BUSY,
    /** 图谱这次没建成，等着重新建。 */
    GRAPH_RETRY;

    @Override
    public String getValue() {
        return name();
    }
}
