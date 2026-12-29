package com.kellen.rag.service.impl;

import com.kellen.rag.entity.enums.RagIngestionWaitReason;
import com.kellen.rag.exception.DocumentRejectedException;
import com.kellen.rag.exception.ExternalServiceException;

import java.time.Duration;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * 一份文档处理过程中的等待规则。
 *
 * <p>限流（429）按对方给的时间等，没给就 4、8、16、32、60 秒翻倍，不算失败，连续 30 分钟没有一次成功才放弃；其余暂时故障
 * 2 秒起翻倍，连续 6 次才放弃，其中识别文件超时一次就要一分多钟，两次就放弃；别的错误再试也没用，马上放弃。任何一次成功都重新计。</p>
 */
final class IngestionBackoff {

    private static final int MAX_FAILURES = 6;
    private static final int MAX_PARSER_TIMEOUTS = 2;
    private static final long PATIENCE_NANOS = Duration.ofMinutes(30).toNanos();
    private static final Duration LONGEST_REQUESTED = Duration.ofSeconds(120);
    private static final Set<Integer> TRANSIENT = Set.of(408, 500, 502, 503, 504);

    private final LongSupplier nanoTime;
    private long lastSuccess;
    private int rateLimited;
    private int failures;
    private int parserTimeouts;

    IngestionBackoff(LongSupplier nanoTime) {
        this.nanoTime = nanoTime;
        succeeded();
    }

    void succeeded() {
        lastSuccess = nanoTime.getAsLong();
        rateLimited = 0;
        failures = 0;
        parserTimeouts = 0;
    }

    /**
     * 一次失败之后怎么办。
     *
     * @param failure 这次的失败
     * @return 等多久、为什么等
     * @throws IngestionFailedException 不该再自动重试
     */
    Wait after(RuntimeException failure) {
        if (failure instanceof DocumentRejectedException) {
            throw new IngestionFailedException(IngestionFailedException.FILE_REJECTED, failure.getMessage(), failure);
        }
        if (!(failure instanceof ExternalServiceException external)) {
            throw new IngestionFailedException(IngestionFailedException.INTERNAL_ERROR, "处理时出错，请重试；还不行就看服务日志",
                    failure);
        }
        String name = displayName(external.getServiceName());
        Integer status = external.getStatusCode();
        if (status != null && status == 429) {
            if (nanoTime.getAsLong() - lastSuccess >= PATIENCE_NANOS) {
                throw new IngestionFailedException(IngestionFailedException.RATE_LIMITED,
                        name + "连续 30 分钟限流，已完成的部分都留着，稍后点重试接着做");
            }
            Duration doubled = doubled(4, ++rateLimited);
            return new Wait(RagIngestionWaitReason.RATE_LIMITED, external.getRetryAfter() == null ? doubled
                    : requested(external.getRetryAfter()));
        }
        if (status != null && !TRANSIENT.contains(status)) {
            throw new IngestionFailedException(IngestionFailedException.UPSTREAM_REJECTED, Set.of(401, 403).contains(status)
                    ? name + "拒绝访问，请检查密钥或权限后重试" : name + "拒绝了请求（HTTP " + status + "）");
        }
        if ("PARSER_TIMEOUT".equals(external.getErrorCode()) && ++parserTimeouts >= MAX_PARSER_TIMEOUTS) {
            throw new IngestionFailedException(IngestionFailedException.UPSTREAM_UNAVAILABLE,
                    "识别这份文件已经超时 " + MAX_PARSER_TIMEOUTS + " 次，请拆成几份再传");
        }
        if (++failures >= MAX_FAILURES) {
            throw new IngestionFailedException(IngestionFailedException.UPSTREAM_UNAVAILABLE,
                    name + "连续 " + MAX_FAILURES + " 次没有正常响应，已完成的部分都留着，稍后点重试接着做");
        }
        Duration doubled = doubled(2, failures);
        Duration requested = external.getRetryAfter() == null ? Duration.ZERO : requested(external.getRetryAfter());
        return new Wait(RagIngestionWaitReason.UPSTREAM_UNAVAILABLE, doubled.compareTo(requested) >= 0 ? doubled : requested);
    }

    private static Duration doubled(int first, int times) {
        return Duration.ofSeconds(Math.min(60, (long) first << Math.min(times - 1, 10)));
    }

    /** 对方给的等待时间夹在 1 到 120 秒之间：给 0 也不立刻撞上去，给得离谱也不傻等。 */
    private static Duration requested(Duration value) {
        if (value.compareTo(Duration.ofSeconds(1)) < 0) {
            return Duration.ofSeconds(1);
        }
        return value.compareTo(LONGEST_REQUESTED) > 0 ? LONGEST_REQUESTED : value;
    }

    private static String displayName(String serviceName) {
        if (serviceName.startsWith("Qdrant")) {
            return "向量库";
        }
        return serviceName.startsWith("RAG engine") ? "文件识别服务" : "模型接口";
    }

    /** 等多久、为什么等。 */
    record Wait(RagIngestionWaitReason reason, Duration delay) {
    }
}
