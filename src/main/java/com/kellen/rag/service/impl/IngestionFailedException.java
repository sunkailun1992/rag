package com.kellen.rag.service.impl;

import java.util.Set;

/** 摄取任务失败，不再自动重试；原因写进任务给用户看。 */
final class IngestionFailedException extends RuntimeException {

    /** 文件本身的问题，原样重试没有用。 */
    static final String FILE_REJECTED = "FILE_REJECTED";
    static final String RATE_LIMITED = "RATE_LIMITED";
    static final String UPSTREAM_UNAVAILABLE = "UPSTREAM_UNAVAILABLE";
    static final String UPSTREAM_REJECTED = "UPSTREAM_REJECTED";
    static final String VERIFICATION_FAILED = "VERIFICATION_FAILED";
    static final String INTERRUPTED = "INTERRUPTED";
    static final String INTERNAL_ERROR = "INTERNAL_ERROR";

    private static final Set<String> NOT_RETRYABLE = Set.of(FILE_REJECTED);

    private final String code;

    IngestionFailedException(String code, String message) {
        this(code, message, null);
    }

    /**
     * @param code    失败代码
     * @param message 给用户看的原因
     * @param cause   真正的原因，只进日志；没有更多可说的为空
     */
    IngestionFailedException(String code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    String code() {
        return code;
    }

    static boolean retryable(String code) {
        return !NOT_RETRYABLE.contains(code);
    }
}
