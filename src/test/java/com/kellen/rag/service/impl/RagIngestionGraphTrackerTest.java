package com.kellen.rag.service.impl;

import com.kellen.rag.entity.RagIngestionTask;
import com.kellen.rag.entity.enums.RagIngestionStage;
import com.kellen.rag.entity.enums.RagIngestionStatus;
import com.kellen.rag.entity.enums.RagIngestionWaitReason;
import com.kellen.rag.entity.vo.GraphBuildVO;
import com.kellen.rag.exception.ExternalServiceException;
import com.kellen.rag.exception.GraphSubmissionConflictException;
import com.kellen.utils.context.TenantContextHolder;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;

import static com.kellen.rag.service.impl.IngestionBench.BASE;
import static com.kellen.rag.service.impl.IngestionBench.TENANT;
import static com.kellen.rag.service.impl.IngestionBench.as;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 摄取的图谱部分：逐份提交、看进度、建不成怎么办。引擎替身的状态值与错误码都是引擎真会返回的。 */
class RagIngestionGraphTrackerTest {

    /** 引擎数到的条数，特意和任务记着的 25 条不一样，看得出页面显示的是谁数的。 */
    private static final int COUNTED = 24;

    private final IngestionBench bench = new IngestionBench();

    @AfterEach
    void theTenantNeverOutlivesATask() {
        assertThat(TenantContextHolder.getTenantId()).isNull();
    }

    @Test
    void buildsOneGraphAtATimeAndShowsItsProgress() throws Exception {
        String a = bench.indexed("a");
        bench.clock.advance(Duration.ofSeconds(1));
        String b = bench.indexed("b");
        when(bench.graphs.buildDocument(document(a), 0)).thenReturn(build("build-a", "QUEUED", 0));
        when(bench.graphs.buildDocument(document(b), 0)).thenReturn(build("build-b", "QUEUED", 0));
        when(bench.graphs.build("build-a", BASE)).thenAnswer(call -> {
            assertThat(TenantContextHolder.getTenantId()).as("引擎按租户隔离").isEqualTo(TENANT);
            return build("build-a", "RUNNING", 10);
        }).thenReturn(build("build-a", "SUCCEEDED", COUNTED));

        bench.track(bench.first);
        verify(bench.graphs, never()).buildDocument(document(b), 0); // 排在引擎队列里也耗它的总时限，所以先不交

        bench.track(bench.first);
        assertThat(bench.task(a).getGraphStatus()).isEqualTo("RUNNING");
        assertThat(bench.task(a).getGraphProcessedCount()).isEqualTo(10);
        assertThat(bench.task(a).getGraphSourceCount()).isEqualTo(COUNTED);
        assertThat(bench.task(b).getGraphBuildId()).isNull();

        bench.track(bench.first);
        assertThat(bench.task(a).getStatus()).isEqualTo(RagIngestionStatus.SUCCEEDED);
        assertThat(bench.task(a).getGraphStatus()).isEqualTo("SUCCEEDED");
        assertThat(bench.task(a).getGraphProcessedCount()).isEqualTo(COUNTED);
        assertThat(bench.task(a).getFinishedTime()).isNotNull();
        assertThat(bench.task(b).getGraphBuildId()).as("前一份一建完就接着交").isEqualTo("build-b");
    }

    @Test
    void aFailedBuildIsTriedAgainWithANewKeyAndLongerWaitsUpToADay() throws Exception {
        String id = bench.indexed("a");
        List<Integer> keys = submissions();
        when(bench.graphs.build(any(), any())).thenAnswer(call -> failed(call.getArgument(0), "GRAPH_MODEL_NETWORK"));
        List<Long> waits = new ArrayList<>();
        for (int times = 0; times < 7; times++) {
            bench.track(bench.first); // 提交
            bench.track(bench.first); // 看到失败
            RagIngestionTask task = bench.task(id);
            assertThat(task.getStatus()).isEqualTo(RagIngestionStatus.WAITING);
            assertThat(task.getWaitReason()).isEqualTo(RagIngestionWaitReason.GRAPH_RETRY);
            waits.add(Duration.between(bench.clock.now(), task.getNextRunTime().toInstant()).toSeconds());
            bench.track(bench.first); // 没到点，不动
            bench.clock.advance(Duration.ofSeconds(waits.getLast()));
        }
        assertThat(waits).containsExactly(30L, 60L, 120L, 240L, 480L, 600L, 600L);
        assertThat(keys).as("引擎对用过的键只会还回上次的结果").containsExactly(0, 1, 2, 3, 4, 5, 6);

        bench.clock.advance(Duration.ofHours(24));
        bench.track(bench.first);
        bench.track(bench.first);

        assertFailed(id, "GRAPH_MODEL_NETWORK", "24 小时里一直没有建成");
    }

    @Test
    void whenTooManyRowsAreUnusableItFailsAtOnceAndRetryRebuildsOnlyTheGraph() throws Exception {
        String id = bench.indexed("a");
        List<Integer> keys = submissions();
        when(bench.graphs.build("build-0", BASE)).thenReturn(failed("build-0", "GRAPH_EXTRACTION_INVALID"));
        bench.track(bench.first);
        bench.track(bench.first);
        assertFailed(id, "GRAPH_EXTRACTION_INVALID", "抽不出合格关系的行太多");
        assertThat(bench.view(id).searchable()).as("文档照常可以检索").isTrue();
        assertThat(bench.view(id).retryable()).isTrue();
        bench.embedding.batches.clear();

        assertThat(as(TENANT, () -> bench.service(bench.first).retry(id)).graph().status()).isEqualTo("QUEUED");
        assertThat(bench.process(bench.first)).as("文档部分不重做").isFalse();
        bench.track(bench.first);

        assertThat(keys).containsExactly(0, 1);
        assertThat(bench.task(id).getGraphBuildId()).isEqualTo("build-1");
        assertThat(bench.embedding.batches).isEmpty();
    }

    @Test
    void anUnclearFailureIsTriedThreeTimes() throws Exception {
        String id = bench.indexed("a");
        List<Integer> keys = submissions();
        when(bench.graphs.build(any(), any())).thenAnswer(call -> failed(call.getArgument(0), null));
        for (int times = 0; times < 3; times++) {
            bench.track(bench.first);
            bench.track(bench.first);
            bench.clock.advance(Duration.ofMinutes(10));
        }

        assertFailed(id, "GRAPH_BUILD_FAILED", "构建出错（GRAPH_BUILD_FAILED）");
        assertThat(keys).containsExactly(0, 1, 2);

        as(TENANT, () -> bench.service(bench.first).retry(id));
        bench.track(bench.first);
        bench.track(bench.first);
        assertThat(bench.task(id).getStatus()).as("点了重试就重新数").isEqualTo(RagIngestionStatus.WAITING);
    }

    /** 引擎重启过两次、模型断过一次网，不能算进那三次里。 */
    @Test
    void failuresThatMayPassDoNotUseUpTheTriesForUnclearOnes() throws Exception {
        String id = bench.indexed("a");
        submissions();
        Iterator<String> codes = Arrays.asList("GRAPH_WORKER_RESTARTED", "GRAPH_MODEL_NETWORK", null, null, null).iterator();
        when(bench.graphs.build(any(), any())).thenAnswer(call -> failed(call.getArgument(0), codes.next()));
        for (int times = 1; times <= 4; times++) {
            bench.track(bench.first);
            bench.track(bench.first);
            assertThat(bench.task(id).getStatus()).as("第 %s 次失败之后", times).isEqualTo(RagIngestionStatus.WAITING);
            bench.clock.advance(Duration.ofMinutes(10));
        }

        bench.track(bench.first);
        bench.track(bench.first);

        assertFailed(id, "GRAPH_BUILD_FAILED", "构建出错（GRAPH_BUILD_FAILED）");
    }

    /** 引擎看过了明确不收，又不是认得的原因：换个键再试，也是三次为止。 */
    @Test
    void anUnclearRefusalIsTriedThreeTimesToo() throws Exception {
        String id = bench.indexed("a");
        List<Integer> keys = new ArrayList<>();
        when(bench.graphs.buildDocument(any(), anyInt())).thenAnswer(call -> {
            keys.add(call.getArgument(1));
            throw engineError(422, "INVALID_REQUEST");
        });
        for (int times = 0; times < 3; times++) {
            bench.track(bench.first);
            bench.clock.advance(Duration.ofMinutes(10));
        }

        assertFailed(id, "INVALID_REQUEST", "构建出错（INVALID_REQUEST）");
        assertThat(keys).containsExactly(0, 1, 2);
    }

    /** 引擎、模型或图库一时不行，都不算说不准的失败，三次之后照样接着建。 */
    @ParameterizedTest
    @ValueSource(strings = {"GRAPH_MODEL_TIMEOUT", "GRAPH_MODEL_NETWORK", "GRAPH_MODEL_RATE_LIMITED", "GRAPH_MODEL_UNAVAILABLE",
            "GRAPH_BUILD_TIMEOUT", "GRAPH_SOURCE_CHANGED", "GRAPH_QUEUE_FULL", "GRAPH_REQUEST_TIMEOUT", "GRAPH_STORE_UNAVAILABLE",
            "GRAPH_WORKER_RESTARTED", "GRAPH_WORKER_UNAVAILABLE", "GRAPH_WORKER_LEASE_LOST", "GRAPH_WORKER_STOPPED",
            "GRAPH_WORKER_ALREADY_RUNNING", "GRAPH_PUBLICATION_SUPERSEDED"})
    void whatMayPassIsTriedMoreThanThreeTimes(String code) throws Exception {
        String id = bench.indexed("a");
        submissions();
        when(bench.graphs.build(any(), any())).thenAnswer(call -> failed(call.getArgument(0), code));
        for (int times = 0; times < 4; times++) {
            bench.track(bench.first);
            bench.track(bench.first);
            bench.clock.advance(Duration.ofMinutes(10));
        }

        assertThat(bench.task(id).getStatus()).isEqualTo(RagIngestionStatus.WAITING);
        assertThat(bench.task(id).getFailureCount()).isEqualTo(4);
    }

    @Test
    void whileTheEngineDoesNotAnswerTheBuildIsKeptAndAskedAboutAgain() throws Exception {
        String id = bench.indexed("a");
        List<Integer> keys = submissions();
        bench.track(bench.first);
        // 连不上、图库断了、取不到验签公钥、没权限、超时、它自己出错，都不是这一份的问题。
        Throwable[] failures = {ExternalServiceException.connectionFailure("RAG engine", null),
                engineError(503, "GRAPH_STORE_UNAVAILABLE"), engineError(401, "UNAUTHORIZED"), engineError(403, "FORBIDDEN"),
                engineError(408, "REQUEST_TIMEOUT"), engineError(429, null), engineError(500, "GRAPH_BUILD_FAILED"),
                engineError(404, null), new IllegalStateException("synthetic")};
        when(bench.graphs.build("build-0", BASE)).thenThrow(failures).thenReturn(build("build-0", "SUCCEEDED", COUNTED));
        for (Throwable failure : failures) {
            bench.track(bench.first);
            RagIngestionTask task = bench.task(id);
            assertThat(task.getStatus()).as("%s", failure).isEqualTo(RagIngestionStatus.WAITING);
            assertThat(task.getWaitReason()).isEqualTo(RagIngestionWaitReason.UPSTREAM_UNAVAILABLE);
            assertThat(task.getGraphBuildId()).isEqualTo("build-0");
            assertThat(task.getFailureCount()).as("没问到不等于没建成").isZero();
            assertThat(Duration.between(bench.clock.now(), task.getNextRunTime().toInstant())).isEqualTo(Duration.ofSeconds(30));
            bench.clock.advance(Duration.ofSeconds(30));
        }

        bench.track(bench.first);

        assertThat(bench.task(id).getStatus()).isEqualTo(RagIngestionStatus.SUCCEEDED);
        assertThat(bench.task(id).getWaitReason()).isNull();
        assertThat(keys).as("没有重复提交").containsExactly(0);
    }

    /** 排队满了，或者整库同步正在建这份文档：不算失败，等它空出来。 */
    @ParameterizedTest
    @CsvSource({"429, GRAPH_QUEUE_FULL", "409, GRAPH_BUILD_IN_PROGRESS"})
    void aBusyEngineIsAskedAgainWithTheSameKey(int status, String code) throws Exception {
        String id = bench.indexed("a");
        when(bench.graphs.buildDocument(document(id), 0)).thenThrow(engineError(status, code))
                .thenReturn(build("build-0", "QUEUED", 0));

        bench.track(bench.first);

        assertThat(bench.task(id).getStatus()).isEqualTo(RagIngestionStatus.WAITING);
        assertThat(bench.task(id).getWaitReason()).isEqualTo(RagIngestionWaitReason.GRAPH_BUSY);
        assertThat(bench.task(id).getFailureCount()).isZero();
        bench.clock.advance(Duration.ofSeconds(30));
        bench.track(bench.first);
        assertThat(bench.task(id).getGraphBuildId()).isEqualTo("build-0");
        assertThat(bench.task(id).getGraphAttempt()).isZero();
    }

    /** 引擎停几个小时，每 30 秒问一次，日志里只留一条。 */
    @Test
    void oneStretchOfWaitingIsLoggedOnce() throws Exception {
        bench.indexed("a");
        submissions();
        bench.track(bench.first);
        when(bench.graphs.build(any(), any())).thenThrow(engineError(503, "GRAPH_STORE_UNAVAILABLE"));
        ListAppender<ILoggingEvent> logged = new ListAppender<>();
        Logger logger = (Logger) LoggerFactory.getLogger(RagIngestionGraphTracker.class);
        logged.start();
        logger.addAppender(logged);
        try {
            for (int times = 0; times < 3; times++) {
                bench.track(bench.first);
                bench.clock.advance(Duration.ofSeconds(30));
            }
        } finally {
            logger.detachAppender(logged);
        }

        assertThat(logged.list).filteredOn(event -> event.getLevel() == Level.WARN).singleElement()
                .extracting(ILoggingEvent::getFormattedMessage).asString().contains("503", "GRAPH_STORE_UNAVAILABLE");
    }

    @Test
    void anEngineThatStaysAwayForADayEndsTheWaiting() throws Exception {
        String id = bench.indexed("a");
        submissions();
        bench.track(bench.first);
        when(bench.graphs.build(any(), any())).thenThrow(ExternalServiceException.connectionFailure("RAG engine", null));
        bench.clock.advance(Duration.ofHours(24).minusSeconds(30));
        bench.track(bench.first);
        assertThat(bench.task(id).getStatus()).as("还没到一天").isEqualTo(RagIngestionStatus.WAITING);
        bench.clock.advance(Duration.ofSeconds(31));

        bench.track(bench.first);

        assertFailed(id, IngestionFailedException.UPSTREAM_UNAVAILABLE, "图谱服务 24 小时里一直没有正常响应");
    }

    /** 引擎当场拒收，或者建到一半才发现，结果一样。 */
    @ParameterizedTest
    @CsvSource({"GRAPH_EXTRACTION_INVALID, 抽不出合格关系的行太多", "GRAPH_EXTRACTION_UNGROUNDED, 抽不出合格关系的行太多",
            "GRAPH_EXTRACTION_LIMIT, 抽不出合格关系的行太多", "GRAPH_CONTENT_LIMIT, 内容超过图谱一次能处理的量",
            "GRAPH_SCOPE_LIMIT, 内容超过图谱一次能处理的量", "GRAPH_REQUEST_TOO_LARGE, 内容超过图谱一次能处理的量",
            "GRAPH_RESPONSE_TOO_LARGE, 内容超过图谱一次能处理的量", "GRAPH_MODEL_AUTH_FAILED, 抽取用的模型不接受请求",
            "GRAPH_MODEL_REQUEST_REJECTED, 抽取用的模型不接受请求", "GRAPH_MODEL_RESPONSE_TOO_LARGE, 抽取用的模型不接受请求"})
    void whatTryingAgainCannotFixFailsAtOnce(String code, String reason) throws Exception {
        String refused = bench.indexed("a");
        when(bench.graphs.buildDocument(document(refused), 0))
                .thenThrow(engineError(502, code)); // 引擎给这些码配的状态不一定是 4xx
        bench.track(bench.first);
        assertFailed(refused, code, reason);

        String halfway = bench.indexed("b");
        when(bench.graphs.buildDocument(document(halfway), 0)).thenReturn(build("build-b", "QUEUED", 0));
        when(bench.graphs.build("build-b", BASE)).thenReturn(failed("build-b", code));
        bench.track(bench.first);
        bench.track(bench.first);
        assertFailed(halfway, code, reason);
    }

    /** 引擎升级以前建好的图谱不带切片数。 */
    @Test
    void aGraphBuiltBeforeRowsWereCountedStillShowsAsComplete() throws Exception {
        String id = bench.indexed("a");
        when(bench.graphs.buildDocument(document(id), 0)).thenReturn(new GraphBuildVO("old", BASE, "SUCCEEDED", 1, 1, 30, 20,
                null, null, null, 0, 0, 0, List.of()));

        bench.track(bench.first);

        assertThat(bench.view(id).graph().sourceCount()).isEqualTo(25);
        assertThat(bench.view(id).graph().processedSourceCount()).isEqualTo(25);
        assertThat(bench.view(id).graph().nodeCount()).isEqualTo(30);
        assertThat(bench.view(id).graph().edgeCount()).isEqualTo(20);
    }

    @Test
    void anUnansweredSubmissionIsRepeatedWithTheSameKey() throws Exception {
        String id = bench.indexed("a");
        when(bench.graphs.buildDocument(document(id), 0))
                .thenThrow(ExternalServiceException.connectionFailure("RAG engine", null))
                .thenReturn(build("build-0", "RUNNING", 5));
        bench.track(bench.first);
        assertThat(bench.task(id).getStatus()).isEqualTo(RagIngestionStatus.WAITING);
        bench.clock.advance(Duration.ofSeconds(30));

        bench.track(bench.first);

        assertThat(bench.task(id).getGraphBuildId()).isEqualTo("build-0");
        assertThat(bench.task(id).getStatus()).isEqualTo(RagIngestionStatus.RUNNING);
        assertThat(bench.task(id).getWaitReason()).isNull();
        assertThat(bench.task(id).getGraphAttempt()).isZero();
    }

    @Test
    void aBuildTheEngineNoLongerKnowsIsSubmittedAgain() throws Exception {
        String id = bench.indexed("a");
        List<Integer> keys = submissions();
        bench.track(bench.first);
        when(bench.graphs.build("build-0", BASE))
                .thenThrow(engineError(404, "GRAPH_BUILD_NOT_FOUND"));
        bench.track(bench.first);
        assertThat(bench.task(id).getGraphBuildId()).isNull();
        bench.clock.advance(Duration.ofSeconds(30));

        bench.track(bench.first);

        assertThat(keys).containsExactly(0, 0);
        assertThat(bench.task(id).getStatus()).isEqualTo(RagIngestionStatus.RUNNING);
    }

    @Test
    void aBuildCancelledByAnEngineRestartIsSubmittedAgainAtOnce() throws Exception {
        String id = bench.indexed("a");
        List<Integer> keys = submissions();
        bench.track(bench.first);
        when(bench.graphs.build("build-0", BASE)).thenReturn(new GraphBuildVO("build-0", BASE, "CANCELLED", 1, 0, 0, 0,
                "GRAPH_WORKER_STOPPED", null, null, COUNTED, 8, 0, List.of()));

        bench.track(bench.first);

        assertThat(keys).containsExactly(0, 1);
        assertThat(bench.task(id).getStatus()).isEqualTo(RagIngestionStatus.RUNNING);
        assertThat(bench.task(id).getGraphBuildId()).isEqualTo("build-1");
    }

    /** 引擎刚回来，还不能接新构建的那一会儿。 */
    @Test
    void whileACancelledBuildWaitsToBeSubmittedTheDocumentIsStillSearchable() throws Exception {
        String id = bench.indexed("a");
        when(bench.graphs.buildDocument(document(id), 0)).thenReturn(build("build-0", "RUNNING", 5));
        bench.track(bench.first);
        when(bench.graphs.build("build-0", BASE)).thenReturn(build("build-0", "CANCELLED", 5));
        when(bench.graphs.buildDocument(document(id), 1))
                .thenThrow(engineError(503, "GRAPH_WORKER_UNAVAILABLE"));

        bench.track(bench.first);

        assertThat(bench.view(id).status()).isEqualTo(RagIngestionStatus.WAITING);
        assertThat(bench.view(id).searchable()).isTrue();
        assertThat(bench.view(id).graph().status()).isEqualTo("QUEUED");
    }

    @Test
    void aDocumentDeactivatedWhileItsGraphIsBuiltIsNotReportedAsAFailure() throws Exception {
        String id = bench.indexed("a");
        when(bench.graphs.buildDocument(document(id), 0)).thenReturn(build("build-0", "RUNNING", 5));
        bench.track(bench.first);
        when(bench.graphs.build("build-0", BASE)).thenReturn(build("build-0", "CANCELLED", 5));
        when(bench.graphs.buildDocument(document(id), 1)).thenReturn(null);

        bench.track(bench.first);

        assertNothingLeftToBuild(id);
    }

    @Test
    void aDocumentDeactivatedBeforeItsTurnIsNotReportedAsAFailureEither() throws Exception {
        String id = bench.indexed("a");
        when(bench.graphs.buildDocument(document(id), 0)).thenReturn(null);

        bench.track(bench.first);

        assertNothingLeftToBuild(id);
    }

    @Test
    void keysThatWereUsedUpBeforeAreSkippedInOneGo() throws Exception {
        String id = bench.indexed("a");
        when(bench.graphs.buildDocument(document(id), 0)).thenReturn(failed("old-0", "GRAPH_BUILD_TIMEOUT"));
        when(bench.graphs.buildDocument(document(id), 1)).thenThrow(new GraphSubmissionConflictException());
        when(bench.graphs.buildDocument(document(id), 2)).thenReturn(build("old-2", "CANCELLED", 0));
        when(bench.graphs.buildDocument(document(id), 3)).thenReturn(build("new", "QUEUED", 0));

        bench.track(bench.first);

        assertThat(bench.task(id).getGraphBuildId()).isEqualTo("new");
        assertThat(bench.task(id).getGraphAttempt()).isEqualTo(3);
        assertThat(bench.task(id).getFailureCount()).as("以前的失败不算这一次的").isZero();
    }

    @Test
    void withoutAGraphStoreTheTaskIsDoneOnceTheDocumentIsActive() throws Exception {
        String id = bench.indexed("a");
        when(bench.graphs.buildDocument(document(id), 0))
                .thenThrow(engineError(503, "GRAPH_NOT_CONFIGURED"));

        bench.track(bench.first);

        assertThat(bench.view(id).status()).isEqualTo(RagIngestionStatus.SUCCEEDED);
        assertThat(bench.view(id).graph()).isNull();
        assertThat(bench.view(id).searchable()).isTrue();
    }

    @Test
    void aTaskDismissedMeanwhileStaysDismissed() throws Exception {
        String id = bench.indexed("a");
        submissions();
        bench.track(bench.first);
        when(bench.graphs.build("build-0", BASE)).thenAnswer(call -> {
            as(TENANT, () -> bench.service(bench.first).dismiss(id));
            return build("build-0", "SUCCEEDED", COUNTED);
        });

        bench.track(bench.first);

        assertThat(bench.task(id).getStatus()).isEqualTo(RagIngestionStatus.DISMISSED);
        bench.process(bench.first);
        assertThat(bench.task(id)).isNull();
        assertThat(bench.vectors.chunks("document_status", "ACTIVE")).as("放弃的是任务，文档已经启用，留着").hasSize(25);
    }

    @Test
    void aShutdownInTheMiddleOfAskingChangesNothing() throws Exception {
        String id = bench.indexed("a");
        submissions();
        bench.track(bench.first);
        when(bench.graphs.build("build-0", BASE)).thenAnswer(call -> {
            Thread.currentThread().interrupt();
            throw ExternalServiceException.connectionFailure("RAG engine", null);
        });

        bench.track(bench.first);

        assertThat(Thread.interrupted()).as("中断标志留给线程自己收尾").isTrue();
        assertThat(bench.task(id).getStatus()).isEqualTo(RagIngestionStatus.RUNNING);
        assertThat(bench.task(id).getGraphBuildId()).isEqualTo("build-0");
    }

    @Test
    void aCrashedInstancesGraphIsFollowedByAnotherOne() throws Exception {
        String id = bench.indexed("a");
        submissions();
        bench.track(bench.first);
        when(bench.graphs.build("build-0", BASE)).thenReturn(build("build-0", "SUCCEEDED", COUNTED));
        bench.track(bench.second);
        assertThat(bench.task(id).getStatus()).as("两分钟内还归原来的实例").isEqualTo(RagIngestionStatus.RUNNING);
        bench.clock.advance(Duration.ofSeconds(121));

        bench.track(bench.second);

        assertThat(bench.task(id).getStatus()).isEqualTo(RagIngestionStatus.SUCCEEDED);
    }

    /** 每次提交都排上队，构建 ID 带着序号；返回用过的序号。 */
    private List<Integer> submissions() {
        List<Integer> keys = new ArrayList<>();
        when(bench.graphs.buildDocument(any(), anyInt())).thenAnswer(call -> {
            keys.add(call.getArgument(1));
            return build("build-" + call.getArgument(1), "QUEUED", 0);
        });
        return keys;
    }

    private String document(String id) {
        return bench.task(id).getDocumentId();
    }

    private void assertFailed(String id, String code, String reason) {
        RagIngestionTask task = bench.task(id);
        assertThat(task.getStatus()).isEqualTo(RagIngestionStatus.FAILED);
        assertThat(task.getStage()).isEqualTo(RagIngestionStage.GRAPH);
        assertThat(task.getGraphStatus()).isEqualTo("FAILED");
        assertThat(task.getWaitReason()).isNull();
        assertThat(task.getFailureCode()).isEqualTo(code);
        assertThat(task.getFailureMessage()).startsWith("图谱没有生成：" + reason).endsWith("需要图谱时点重试");
    }

    private void assertNothingLeftToBuild(String id) {
        assertThat(bench.view(id).status()).isEqualTo(RagIngestionStatus.SUCCEEDED);
        assertThat(bench.view(id).graph().status()).isEqualTo("CANCELLED");
        assertThat(bench.view(id).searchable()).as("已经停用，检索不到了").isFalse();
    }

    private static ExternalServiceException engineError(int status, String code) {
        return ExternalServiceException.httpFailure("RAG engine", status, null, code);
    }

    private static GraphBuildVO build(String id, String status, int processed) {
        return new GraphBuildVO(id, BASE, status, 1, 0, 0, 0, null, null, null, COUNTED, processed, 0, List.of());
    }

    private static GraphBuildVO failed(String id, String code) {
        return new GraphBuildVO(id, BASE, "FAILED", 1, 0, 0, 0, code, null, null, COUNTED, 5, 0, List.of());
    }
}
