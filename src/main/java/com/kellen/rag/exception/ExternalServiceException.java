package com.kellen.rag.exception;

import java.time.Duration;

/**
 * RAG 调用外部模型或向量存储失败。
 *
 * <p>异常只保留可安全返回给前端的服务名、HTTP 状态、对方要求的重试等待和引擎的固定错误码，不携带请求地址、密钥或响应正文。</p>
 */
public class ExternalServiceException extends RuntimeException {

    private final String serviceName;
    private final Integer statusCode;
    private final String publicMessage;
    private final Duration retryAfter;
    private final String errorCode;

    private ExternalServiceException(String serviceName, Integer statusCode, String publicMessage,
                                     Duration retryAfter, String errorCode, Throwable cause) {
        super(publicMessage, cause);
        this.serviceName = serviceName;
        this.statusCode = statusCode;
        this.publicMessage = publicMessage;
        this.retryAfter = retryAfter;
        this.errorCode = errorCode;
    }

    public static ExternalServiceException httpFailure(String serviceName, int statusCode) {
        return httpFailure(serviceName, statusCode, null, null);
    }

    /**
     * @param serviceName 服务名
     * @param statusCode  HTTP 状态
     * @param retryAfter  对方要求等多久再试，没给为空
     * @param errorCode   引擎的固定错误码，没有为空
     * @return 异常
     */
    public static ExternalServiceException httpFailure(String serviceName, int statusCode, Duration retryAfter,
                                                       String errorCode) {
        String message;
        if ("Qdrant".equals(serviceName) && statusCode == 404) {
            message = "Qdrant collection 不存在或配置不匹配";
        } else {
            message = serviceName + " 请求失败，HTTP " + statusCode;
        }
        return new ExternalServiceException(serviceName, statusCode, message, retryAfter, errorCode, null);
    }

    public static ExternalServiceException connectionFailure(String serviceName, Throwable cause) {
        return new ExternalServiceException(serviceName, null,
                serviceName + " 连接失败，请检查服务地址和网络", null, null, cause);
    }

    public String getServiceName() {
        return serviceName;
    }

    public Integer getStatusCode() {
        return statusCode;
    }

    public String getPublicMessage() {
        return publicMessage;
    }

    /** 对方要求等多久再试；没给时为空。 */
    public Duration getRetryAfter() {
        return retryAfter;
    }

    /** 引擎返回的固定错误码，如 {@code GRAPH_QUEUE_FULL}；没有时为空。 */
    public String getErrorCode() {
        return errorCode;
    }
}
