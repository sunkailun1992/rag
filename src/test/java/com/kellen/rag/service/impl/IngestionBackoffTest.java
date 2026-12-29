package com.kellen.rag.service.impl;

import com.kellen.rag.entity.enums.RagIngestionWaitReason;
import com.kellen.rag.exception.DocumentRejectedException;
import com.kellen.rag.exception.ExternalServiceException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Duration;
import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/** 一次失败之后等多久、什么时候放弃。 */
class IngestionBackoffTest {

    private long now;
    private final IngestionBackoff backoff = new IngestionBackoff(() -> now);

    @Test
    void aRateLimitWithoutAHintDoublesUpToAMinute() {
        assertThat(seconds(7, status(429))).containsExactly(4L, 8L, 16L, 32L, 60L, 60L, 60L);
        backoff.succeeded();
        assertThat(seconds(1, status(429))).as("成功一次就重新计").containsExactly(4L);
    }

    @ParameterizedTest
    @CsvSource({"60, 60", "0, 1", "120, 120", "3600, 120"})
    void aRateLimitHintIsFollowedWithinReason(long hint, long expected) {
        IngestionBackoff.Wait wait = backoff.after(ExternalServiceException.httpFailure("Qwen", 429, Duration.ofSeconds(hint), null));

        assertThat(wait.reason()).isEqualTo(RagIngestionWaitReason.RATE_LIMITED);
        assertThat(wait.delay()).isEqualTo(Duration.ofSeconds(expected));
    }

    @Test
    void rateLimitsEndOnlyAfterHalfAnHourWithoutASingleSuccess() {
        now = Duration.ofMinutes(29).toNanos();
        seconds(20, status(429)); // 次数再多也不算失败
        backoff.succeeded();
        now += Duration.ofMinutes(30).toNanos() - 1;
        seconds(1, status(429));
        now += 1;

        assertGivesUp(status(429), IngestionFailedException.RATE_LIMITED, "模型接口连续 30 分钟限流");
    }

    @ParameterizedTest
    @CsvSource({"408", "500", "502", "503", "504"})
    void anOutageIsRetriedFiveTimes(int code) {
        assertThat(seconds(5, status(code))).containsExactly(2L, 4L, 8L, 16L, 32L);
        assertGivesUp(status(code), IngestionFailedException.UPSTREAM_UNAVAILABLE, "模型接口连续 6 次没有正常响应");
    }

    @Test
    void noAnswerAtAllCountsAsAnOutageAndSuccessResetsTheCount() {
        ExternalServiceException unreachable = ExternalServiceException.connectionFailure("Qdrant", null);
        assertThat(seconds(5, unreachable)).containsExactly(2L, 4L, 8L, 16L, 32L);
        backoff.succeeded();
        assertThat(seconds(5, unreachable)).containsExactly(2L, 4L, 8L, 16L, 32L);
        assertGivesUp(unreachable, IngestionFailedException.UPSTREAM_UNAVAILABLE, "向量库连续 6 次没有正常响应");
    }

    @Test
    void anOutageHintCanOnlyLengthenTheWait() {
        assertThat(backoff.after(ExternalServiceException.httpFailure("Qwen", 503, Duration.ofSeconds(20), null)).delay())
                .isEqualTo(Duration.ofSeconds(20));
        assertThat(backoff.after(ExternalServiceException.httpFailure("Qwen", 503, Duration.ofSeconds(1), null)).delay())
                .isEqualTo(Duration.ofSeconds(4));
    }

    @Test
    void whatRetryingCannotFixGivesUpAtOnce() {
        assertGivesUp(status(401), IngestionFailedException.UPSTREAM_REJECTED, "模型接口拒绝访问，请检查密钥或权限后重试");
        assertGivesUp(status(403), IngestionFailedException.UPSTREAM_REJECTED, "模型接口拒绝访问");
        assertGivesUp(ExternalServiceException.httpFailure("RAG engine", 400), IngestionFailedException.UPSTREAM_REJECTED,
                "文件识别服务拒绝了请求（HTTP 400）");
        DocumentRejectedException rejected = new DocumentRejectedException("文件是空的");
        assertGivesUp(rejected, IngestionFailedException.FILE_REJECTED, "文件是空的");
        assertThatExceptionOfType(IngestionFailedException.class).isThrownBy(() -> backoff.after(rejected))
                .as("日志里要看得到解析器给的真正原因").withCause(rejected);
        IllegalStateException bug = new IllegalStateException("内部细节");
        assertThatExceptionOfType(IngestionFailedException.class).isThrownBy(() -> backoff.after(bug)).withCause(bug)
                .withMessageNotContaining("内部细节")
                .satisfies(failure -> assertThat(failure.code()).isEqualTo(IngestionFailedException.INTERNAL_ERROR));
    }

    /** 识别一次最多要一分多钟，按别的故障那样试六次，排在后面的文件就得多等好几分钟。 */
    @Test
    void aFileThatTimesOutTwiceIsGivenUpEarly() {
        ExternalServiceException timeout = ExternalServiceException.httpFailure("RAG engine", 504, null, "PARSER_TIMEOUT");
        assertThat(seconds(3, ExternalServiceException.connectionFailure("RAG engine", null))).containsExactly(2L, 4L, 8L);
        assertThat(seconds(1, timeout)).as("别的故障不算在这两次里").containsExactly(16L);
        assertGivesUp(timeout, IngestionFailedException.UPSTREAM_UNAVAILABLE, "识别这份文件已经超时 2 次，请拆成几份再传");
        backoff.succeeded();
        assertThat(seconds(1, timeout)).containsExactly(2L);
    }

    private void assertGivesUp(RuntimeException failure, String code, String message) {
        assertThatExceptionOfType(IngestionFailedException.class).isThrownBy(() -> backoff.after(failure))
                .withMessageStartingWith(message).satisfies(gaveUp -> assertThat(gaveUp.code()).isEqualTo(code));
    }

    private List<Long> seconds(int times, RuntimeException failure) {
        return IntStream.range(0, times).mapToObj(time -> backoff.after(failure).delay().toSeconds()).toList();
    }

    private static ExternalServiceException status(int code) {
        return ExternalServiceException.httpFailure("Qwen", code);
    }
}
