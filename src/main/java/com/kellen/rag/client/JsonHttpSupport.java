package com.kellen.rag.client;

import com.kellen.rag.exception.ExternalServiceException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 模型与向量库共用的最小 JSON HTTP 支持。
 *
 * <p>每次请求的时限管到正文收完：JDK 客户端的请求超时只管到响应头，所以先异步发出，再按时限等整个结果，到点取消。熔断由子类按操作给出，
 * 收到响应头时登记；向量化不加熔断，给 {@link OperationBreaker#NONE}。</p>
 *
 * <p>正文压缩过的先解开，解开后最多 32 MiB（{@link GzipBody}）；要不要压缩由子类在请求头里说。</p>
 */
abstract class JsonHttpSupport {

    private static final int MAX_RESPONSE_BYTES = 32 * 1024 * 1024;

    protected final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final String serviceName;

    /**
     * @param objectMapper   JSON
     * @param serviceName    异常里的服务名
     * @param connectTimeout 建连接最多等多久
     */
    protected JsonHttpSupport(ObjectMapper objectMapper, String serviceName, Duration connectTimeout) {
        this.objectMapper = objectMapper;
        this.serviceName = serviceName;
        this.httpClient = HttpClient.newBuilder().connectTimeout(connectTimeout).build();
    }

    protected JsonNode get(String url, Map<String, String> headers, Duration timeout, OperationBreaker breaker) {
        return send(HttpRequest.newBuilder(URI.create(url)).GET(), headers, timeout, breaker);
    }

    protected JsonNode post(String url, Object body, Map<String, String> headers, Duration timeout,
                            OperationBreaker breaker) {
        return send(jsonRequest(url).POST(HttpRequest.BodyPublishers.ofString(write(body))), headers, timeout, breaker);
    }

    protected JsonNode put(String url, Object body, Map<String, String> headers, Duration timeout,
                           OperationBreaker breaker) {
        return send(jsonRequest(url).PUT(HttpRequest.BodyPublishers.ofString(write(body))), headers, timeout, breaker);
    }

    protected int status(String url, Map<String, String> headers, Duration timeout, OperationBreaker breaker) {
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url)).GET();
            headers.forEach(builder::header);
            return exchange(builder, timeout, breaker, HttpResponse.BodyHandlers.discarding()).statusCode();
        } catch (ExternalServiceException exception) {
            throw exception;
        } catch (Exception exception) {
            throw connectionFailure(exception);
        }
    }

    private HttpRequest.Builder jsonRequest(String url) {
        return HttpRequest.newBuilder(URI.create(url)).header("Content-Type", "application/json");
    }

    private JsonNode send(HttpRequest.Builder builder, Map<String, String> headers, Duration timeout,
                          OperationBreaker breaker) {
        try {
            headers.forEach(builder::header);
            HttpResponse<byte[]> response = exchange(builder, timeout, breaker,
                    info -> GzipBody.of(info, MAX_RESPONSE_BYTES));
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw ExternalServiceException.httpFailure(serviceName, response.statusCode(),
                        RetryAfter.parse(response.headers(), Instant.now()), null);
            }
            String body = new String(response.body(), StandardCharsets.UTF_8);
            return body.isBlank() ? objectMapper.createObjectNode() : objectMapper.readTree(body);
        } catch (ExternalServiceException exception) {
            throw exception;
        } catch (Exception exception) {
            throw connectionFailure(exception);
        }
    }

    /** 请求在本地构建完才过熔断；收到响应头时登记结果，整次请求（含正文）到点没完成就取消。 */
    private <T> HttpResponse<T> exchange(HttpRequest.Builder builder, Duration timeout, OperationBreaker breaker,
                                         HttpResponse.BodyHandler<T> handler)
            throws InterruptedException, ExecutionException, TimeoutException {
        HttpRequest request = builder.timeout(timeout).build();
        try (OperationBreaker.Attempt attempt = breaker.enter()) {
            CompletableFuture<HttpResponse<T>> pending = httpClient.sendAsync(request, info -> {
                attempt.answered(info.statusCode());
                return handler.apply(info);
            });
            try {
                return pending.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException | ExecutionException | TimeoutException failure) {
                attempt.failed(failure);
                throw failure;
            } finally {
                pending.cancel(true);
            }
        }
    }

    private ExternalServiceException connectionFailure(Exception exception) {
        if (exception instanceof InterruptedException) {
            Thread.currentThread().interrupt();
        }
        return ExternalServiceException.connectionFailure(serviceName, exception);
    }

    private String write(Object body) {
        try {
            return objectMapper.writeValueAsString(body);
        } catch (Exception exception) {
            throw new IllegalArgumentException("JSON 请求序列化失败", exception);
        }
    }
}
