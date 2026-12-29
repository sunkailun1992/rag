package com.kellen.rag.service.impl;

/** 任务已被别的实例接手，或被用户重新提交、放弃：手里的状态作废，停手就行，不算失败。 */
final class IngestionTaskLostException extends RuntimeException {

    IngestionTaskLostException() {
        super("任务不再归本实例", null, false, false);
    }
}
