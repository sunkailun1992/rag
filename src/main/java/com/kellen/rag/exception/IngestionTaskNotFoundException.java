package com.kellen.rag.exception;

/** 当前租户下没有这条摄取任务，或它已被放弃。 */
public class IngestionTaskNotFoundException extends RuntimeException {

    public IngestionTaskNotFoundException() {
        super("找不到这条上传任务，可能已经放弃或过期清理");
    }
}
