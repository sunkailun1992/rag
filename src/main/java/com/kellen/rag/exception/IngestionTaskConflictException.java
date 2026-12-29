package com.kellen.rag.exception;

/** 摄取任务现在的状态不能重试。 */
public class IngestionTaskConflictException extends RuntimeException {

    public IngestionTaskConflictException() {
        super("这条任务现在不能重试，请刷新后再看");
    }
}
