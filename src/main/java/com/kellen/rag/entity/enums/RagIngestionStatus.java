package com.kellen.rag.entity.enums;

import com.baomidou.mybatisplus.annotation.IEnum;

/**
 * 文档摄取任务的状态。
 */
public enum RagIngestionStatus implements IEnum<String> {

    /** 等着处理。 */
    QUEUED,
    /** 处理中。 */
    RUNNING,
    /** 限流或对方暂时不可用，到点自动接着做。 */
    WAITING,
    /** 完成。 */
    SUCCEEDED,
    /** 失败，等用户重试或放弃。 */
    FAILED,
    /** 用户已放弃，等后台清掉暂存切片；不再给页面看。 */
    DISMISSED;

    @Override
    public String getValue() {
        return name();
    }
}
