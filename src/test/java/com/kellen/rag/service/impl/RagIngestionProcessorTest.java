package com.kellen.rag.service.impl;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.kellen.rag.client.VectorWorkload;
import com.kellen.rag.entity.RagIngestionTask;
import com.kellen.rag.entity.enums.RagIngestionStage;
import com.kellen.rag.entity.enums.RagIngestionStatus;
import com.kellen.rag.entity.enums.RagIngestionWaitReason;
import com.kellen.rag.entity.vo.GraphBuildVO;
import com.kellen.rag.exception.ExternalServiceException;
import com.kellen.rag.model.VectorPoint;
import com.kellen.rag.service.impl.IngestionBench.SimulatedCrash;
import com.kellen.utils.context.TenantContextHolder;
import org.apache.poi.xssf.usermodel.XSSFCell;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.kellen.rag.service.impl.IngestionBench.BASE;
import static com.kellen.rag.service.impl.IngestionBench.TENANT;
import static com.kellen.rag.service.impl.IngestionBench.as;
import static com.kellen.rag.service.impl.IngestionBench.crash;
import static com.kellen.rag.service.impl.IngestionBench.interrupted;
import static com.kellen.rag.service.impl.IngestionBench.ok;
import static com.kellen.rag.service.impl.IngestionBench.refused;
import static com.kellen.rag.service.impl.IngestionBench.workbook;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 摄取的文档部分：分批写入、等待、断点续做、换实例接手、放弃与清理。 */
class RagIngestionProcessorTest {

    private final IngestionBench bench = new IngestionBench();

    @AfterEach
    void theTenantNeverOutlivesATask() {
        assertThat(TenantContextHolder.getTenantId()).isNull();
    }

    @Test
    void writesInBatchesThenActivatesAndHandsOverToTheGraph() throws Exception {
        String id = bench.upload(workbook("a", 25), "guide", "指南");
        List<String> progress = new ArrayList<>();
        Runnable look = () -> {
            assertThat(TenantContextHolder.getTenantId()).as("引擎解析按租户隔离").isEqualTo(TENANT);
            progress.add(bench.task(id).getStage() + " " + bench.task(id).getProcessedCount() + "/" + bench.task(id).getTotalCount());
        };
        bench.embedding.next(look, look, look);

        assertThat(bench.process(bench.first)).isTrue();

        assertThat(progress).as("每写完一批就存一次").containsExactly("EMBED 0/25", "EMBED 10/25", "EMBED 20/25");
        RagIngestionTask task = bench.task(id);
        assertThat(task.getStatus()).isEqualTo(RagIngestionStatus.RUNNING);
        assertThat(task.getStage()).isEqualTo(RagIngestionStage.GRAPH);
        assertThat(task.getGraphStatus()).isEqualTo("QUEUED");
        assertThat(task.getGraphSourceCount()).isEqualTo(25);
        assertThat(task.getProcessedCount()).isEqualTo(25);
        assertThat(task.getDocumentVersion()).isEqualTo(1);
        assertThat(task.getReused()).isFalse();
        assertThat(task.getFileContent()).as("文件内容用完就清").isNull();
        assertThat(active()).hasSize(25).allSatisfy(chunk -> assertThat(chunk)
                .containsEntry("tenant_id", TENANT).containsEntry("knowledge_base", BASE)
                .containsEntry("document_id", task.getDocumentId()).containsEntry("document_title", "指南")
                .containsEntry("document_revision", task.getDocumentRevision()).containsEntry("document_chunk_count", 25));
        assertThat(bench.process(bench.first)).as("剩下的是图谱，文档线程没有要做的了").isFalse();
    }

    /** 模型接口一次最多收 10 条，配置写错了也不能超。 */
    @ParameterizedTest
    @CsvSource({"50, 10", "0, 1"})
    void aBatchStaysWithinWhatTheModelAccepts(int configured, int sent) throws Exception {
        bench.properties.setEmbeddingBatchSize(configured);
        bench.upload(workbook("a", 12), "guide", "指南");

        bench.process(bench.first);

        assertThat(bench.embedding.sizes().getFirst()).isEqualTo(sent);
        assertThat(active()).hasSize(12);
    }

    @Test
    void aRateLimitWaitsAsToldThenGoesOnWithTheSameBatch() throws Exception {
        String id = bench.upload(workbook("a", 25), "guide", "指南");
        bench.embedding.next(ok(), refused(429, Duration.ofSeconds(45)));
        List<RagIngestionTask> waiting = new ArrayList<>();
        bench.first.duringWait(() -> waiting.add(bench.task(id)));

        bench.process(bench.first);

        assertThat(bench.first.waits).as("一共等 45 秒，每 10 秒核一次任务还在不在").extracting(Duration::toSeconds)
                .containsExactly(10L, 10L, 10L, 10L, 5L);
        assertThat(waiting.getFirst().getStatus()).isEqualTo(RagIngestionStatus.WAITING);
        assertThat(waiting.getFirst().getWaitReason()).isEqualTo(RagIngestionWaitReason.RATE_LIMITED);
        assertThat(waiting.getFirst().getProcessedCount()).isEqualTo(10);
        assertThat(waiting.getFirst().getNextRunTime()).as("页面据此显示几点几分再试").isEqualTo(waiting.getLast().getProgressTime().plusSeconds(45));
        assertThat(bench.embedding.sizes()).as("第一批没有重新向量化").containsExactly(10, 10, 5);
        assertThat(bench.task(id).getStage()).isEqualTo(RagIngestionStage.GRAPH);
        assertThat(bench.task(id).getWaitReason()).isNull();
    }

    @Test
    void afterAShutdownAnotherInstanceContinuesFromTheFirstMissingChunk() throws Exception {
        String id = bench.upload(workbook("a", 25), "guide", "指南");
        bench.embedding.next(ok(), ok(), interrupted());
        assertThatThrownBy(() -> bench.process(bench.first)).isInstanceOf(InterruptedException.class);
        RagIngestionTask stopped = bench.task(id);
        assertThat(stopped.getProcessedCount()).isEqualTo(20);
        bench.tasks.release(bench.first.id());

        assertThat(bench.process(bench.second)).isTrue();

        assertThat(bench.embedding.sizes()).as("前两批没有重做").containsExactly(10, 10, 5);
        assertThat(bench.task(id).getDocumentRevision()).isEqualTo(stopped.getDocumentRevision());
        assertThat(bench.task(id).getDocumentVersion()).isEqualTo(1);
        assertThat(bench.task(id).getStage()).isEqualTo(RagIngestionStage.GRAPH);
        assertThat(active()).hasSize(25);
    }

    @Test
    void aCrashedInstancesTaskIsTakenOverOnceItsLeaseRunsOut() throws Exception {
        String id = bench.upload(workbook("a", 25), "guide", "指南");
        bench.embedding.next(ok(), crash());
        assertThatThrownBy(() -> bench.process(bench.first)).isInstanceOf(SimulatedCrash.class);
        assertThat(bench.process(bench.second)).as("两分钟内还算原来那个实例的").isFalse();
        bench.clock.advance(Duration.ofSeconds(121));

        assertThat(bench.process(bench.second)).isTrue();

        assertThat(bench.embedding.sizes()).containsExactly(10, 10, 5);
        assertThat(bench.task(id).getRecoveryCount()).as("有进展就重新计").isZero();
        assertThat(active()).hasSize(25);
    }

    @Test
    void aBatchWrittenRightBeforeACrashIsCountedAndNotWrittenAgain() throws Exception {
        String id = bench.upload(workbook("a", 25), "guide", "指南");
        doAnswer(call -> {
            call.callRealMethod();
            throw new SimulatedCrash();
        }).doCallRealMethod().when(bench.vectors).upsert(any(), any());
        assertThatThrownBy(() -> bench.process(bench.first)).isInstanceOf(SimulatedCrash.class);
        assertThat(bench.task(id).getProcessedCount()).as("写进去了，没来得及记").isZero();

        bench.process(bench.first);

        assertThat(bench.embedding.sizes()).containsExactly(10, 10, 5);
        assertThat(bench.task(id).getProcessedCount()).isEqualTo(25);
    }

    @Test
    void aTaskTakenOverWhileItWaitedNoLongerSaysItIsWaiting() throws Exception {
        String id = bench.upload(workbook("a", 25), "guide", "指南");
        bench.embedding.next(ok(), refused(429, Duration.ofSeconds(30)),
                () -> assertThat(bench.task(id).getWaitReason()).isNull());
        bench.first.duringWait(() -> {
            throw new SimulatedCrash();
        });
        assertThatThrownBy(() -> bench.process(bench.first)).isInstanceOf(SimulatedCrash.class);
        assertThat(bench.task(id).getWaitReason()).isEqualTo(RagIngestionWaitReason.RATE_LIMITED);
        bench.clock.advance(Duration.ofSeconds(121));

        assertThat(bench.process(bench.second)).isTrue();

        assertThat(bench.embedding.sizes()).containsExactly(10, 10, 5);
    }

    /** 归属刚到期时两个实例会同时看上同一份。 */
    @Test
    void aTaskPickedUpByAnotherInstanceFirstIsLeftAlone() throws Exception {
        String id = bench.upload(workbook("a", 25), "guide", "指南");
        bench.clock.advance(Duration.ofSeconds(121));
        doAnswer(call -> {
            RagIngestionTask seen = bench.table.nextDocument("first");
            assertThat(processQuietly(bench.second)).isTrue();
            return seen;
        }).when(bench.tasks).nextDocument("first");

        assertThat(bench.process(bench.first)).isTrue();

        assertThat(bench.task(id).getLeaseOwner()).isEqualTo("second");
        assertThat(bench.embedding.sizes()).containsExactly(10, 10, 5);
        verify(bench.vectors, times(1)).ensureCollection(any()); // 只有 second 碰过向量库
    }

    @Test
    void aFileThatKeepsKillingTheServiceIsNotTriedForever() throws Exception {
        String id = bench.upload(workbook("a", 25), "guide", "指南");
        bench.embedding.next(crash(), crash(), crash(), crash());
        for (int times = 0; times < 4; times++) {
            assertThatThrownBy(() -> bench.process(bench.first)).isInstanceOf(SimulatedCrash.class);
        }

        assertThat(bench.process(bench.first)).isTrue();

        assertFailed(id, RagIngestionStage.EMBED, IngestionFailedException.INTERRUPTED);
        assertThat(bench.task(id).getFailureMessage()).contains("连续中断了 4 次");
        assertThat(bench.process(bench.first)).isFalse();
    }

    @Test
    void anInstanceThatStalledStopsWithoutWritingOverTheNewOwner() throws Exception {
        String id = bench.upload(workbook("a", 25), "guide", "指南");
        bench.embedding.next(ok(), () -> {
            bench.clock.advance(Duration.ofSeconds(121));
            assertThat(processQuietly(bench.second)).as("卡住期间别的实例接手做完").isTrue();
        });

        bench.process(bench.first);

        assertThat(bench.task(id).getLeaseOwner()).isEqualTo(bench.second.id());
        assertThat(bench.task(id).getStage()).isEqualTo(RagIngestionStage.GRAPH);
        assertThat(active()).hasSize(25);
        verify(bench.vectors, times(3)).upsert(any(), any()); // 第一批是 first 写的，后两批是 second；first 醒来后没有再写
    }

    @Test
    void dismissingWhileWaitingStopsAtOnceAndCleansOnlyItsOwnChunks() throws Exception {
        bench.upload(workbook("旧", 5), "guide", "指南");
        bench.process(bench.first);
        String id = bench.upload(workbook("新", 25), "guide", "指南");
        bench.embedding.next(ok(), refused(429, Duration.ofSeconds(60)));
        bench.first.duringWait(() -> as(TENANT, () -> bench.service(bench.second).dismiss(id)));

        assertThat(bench.process(bench.first)).isTrue();

        assertThat(bench.first.waits).as("叫醒之后没有接着等").hasSize(1);
        assertThat(bench.task(id).getStatus()).isEqualTo(RagIngestionStatus.DISMISSED);
        assertThat(staged()).hasSize(10);
        assertThat(bench.process(bench.first)).as("再轮到它就是清理").isTrue();
        assertThat(bench.task(id)).isNull();
        assertThat(staged()).isEmpty();
        assertThat(active()).as("在用的旧版本不受影响").hasSize(5);
    }

    @Test
    void dismissingAfterTheLastBatchStillKeepsTheDocumentOut() throws Exception {
        String id = bench.upload(workbook("a", 5), "guide", "指南");
        doAnswer(call -> {
            int saved = bench.table.save(call.getArgument(0), call.getArgument(1), call.getArgument(2));
            if (saved == 1 && bench.task(id).getProcessedCount() == 5) {
                as(TENANT, () -> bench.service(bench.second).dismiss(id));
            }
            return saved;
        }).when(bench.tasks).save(any(), any(), anyLong());

        bench.process(bench.first);

        assertThat(active()).as("放弃了就不再启用").isEmpty();
        bench.process(bench.first);
        assertThat(bench.task(id)).isNull();
        assertThat(staged()).isEmpty();
    }

    @Test
    void aTaskDismissedRightAfterItWasPickedUpIsDroppedNotFailed() throws Exception {
        String id = bench.upload(workbook("a", 5), "guide", "指南");
        doAnswer(call -> {
            int started = bench.table.start(call.getArgument(0), call.getArgument(1));
            as(TENANT, () -> bench.service(bench.second).dismiss(id));
            return started;
        }).when(bench.tasks).start(any(), any());

        assertThat(bench.process(bench.first)).isTrue();

        verify(bench.tasks, never()).save(any(), any(), anyLong());
        assertThat(bench.task(id).getStatus()).isEqualTo(RagIngestionStatus.DISMISSED);
    }

    @Test
    void whatACrashedInstanceWroteForADismissedTaskIsCleanedByAnotherOne() throws Exception {
        String id = bench.upload(workbook("a", 25), "guide", "指南");
        bench.embedding.next(ok(), crash());
        assertThatThrownBy(() -> bench.process(bench.first)).isInstanceOf(SimulatedCrash.class);
        as(TENANT, () -> bench.service(bench.second).dismiss(id));
        bench.clock.advance(Duration.ofSeconds(121));

        assertThat(bench.process(bench.second)).isTrue();

        assertThat(bench.task(id)).isNull();
        assertThat(staged()).isEmpty();
    }

    @Test
    void aFailedCleanupComesBackAMinuteLaterAndDoesNotBlockOthers() throws Exception {
        String dismissed = bench.upload(workbook("a", 25), "guide", "指南");
        bench.embedding.next(ok(), interrupted());
        assertThatThrownBy(() -> bench.process(bench.first)).isInstanceOf(InterruptedException.class);
        as(TENANT, () -> bench.service(bench.first).dismiss(dismissed));
        doThrow(new IllegalStateException("synthetic")).doCallRealMethod().when(bench.vectors)
                .delete(any(), eq(Map.of("tenant_id", TENANT, "document_id", bench.task(dismissed).getDocumentId(),
                        "document_revision", bench.task(dismissed).getDocumentRevision(), "document_status", "STAGING")), any());

        assertThat(bench.process(bench.first)).isTrue();
        assertThat(bench.task(dismissed)).as("没清成就先留着").isNotNull();
        String other = bench.upload(workbook("b", 5), "other", "另一份");
        assertThat(bench.process(bench.first)).isTrue();
        assertThat(bench.task(other).getStage()).isEqualTo(RagIngestionStage.GRAPH);
        assertThat(bench.process(bench.first)).isFalse();

        bench.clock.advance(Duration.ofMinutes(1));
        assertThat(bench.process(bench.first)).isTrue();
        assertThat(bench.task(dismissed)).isNull();
        assertThat(staged()).isEmpty();
    }

    @Test
    void aFileWithNothingToIndexFailsAtParsingWithTheReason() throws Exception {
        String id = bench.upload(workbook("空", 0), "guide", "指南");

        bench.process(bench.first);

        assertFailed(id, RagIngestionStage.PARSE, IngestionFailedException.FILE_REJECTED);
        assertThat(bench.task(id).getFailureMessage()).isEqualTo("文档没有可向量化的有效内容");
        assertThat(bench.first.waits).as("文件的问题不反复试").isEmpty();
        verify(bench.vectors, times(0)).upsert(any(), any());
    }

    /** 不能收的原因里可能有工作表名，底层异常里可能有公式和单元格，都是文件里的内容：只给用户看，不进日志。 */
    @Test
    void theLogOfARefusedFileCarriesNothingFromTheFile() throws Exception {
        byte[] file;
        try (XSSFWorkbook workbook = new XSSFWorkbook(); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            XSSFCell cell = workbook.createSheet("张三").createRow(0).createCell(0);
            cell.setCellFormula("1+1");
            cell.getCTCell().getF().setStringValue("NOSUCHFUNCTION(1)");
            workbook.write(output);
            file = output.toByteArray();
        }
        String id = bench.upload(file, "guide", "指南");
        ListAppender<ILoggingEvent> logged = new ListAppender<>();
        Logger logger = (Logger) LoggerFactory.getLogger(RagIngestionProcessor.class);
        logged.start();
        logger.addAppender(logged);
        try {
            bench.process(bench.first);
        } finally {
            logger.detachAppender(logged);
        }

        assertThat(bench.task(id).getFailureMessage()).contains("张三");
        assertThat(logged.list).singleElement().satisfies(event -> {
            assertThat(event.getFormattedMessage()).as("排查要看的类型和出处还在").contains(id, "PARSE", "org.apache.poi")
                    .doesNotContain("张三", "NOSUCHFUNCTION");
            assertThat(event.getThrowableProxy()).as("整个异常会把说明一起带进日志").isNull();
        });
    }

    @Test
    void anUnexpectedErrorKeepsTheProgressAndRetryGoesOnFromThere() throws Exception {
        String id = bench.upload(workbook("a", 25), "guide", "指南");
        bench.embedding.next(ok(), () -> {
            throw new IllegalStateException("内部细节");
        });

        bench.process(bench.first);

        assertFailed(id, RagIngestionStage.EMBED, IngestionFailedException.INTERNAL_ERROR);
        assertThat(bench.task(id).getFailureMessage()).doesNotContain("内部细节");
        assertThat(bench.task(id).getFileContent()).as("还要接着做，文件内容得留着").isNotNull();
        as(TENANT, () -> bench.service(bench.first).retry(id));
        assertThat(bench.first.wakes).as("上传、重试各叫醒一次").isEqualTo(2);
        bench.process(bench.first);
        assertThat(bench.embedding.sizes()).containsExactly(10, 10, 5);
        assertThat(active()).hasSize(25);
    }

    @Test
    void sixFailuresInARowGiveUpButKeepWhatIsDone() throws Exception {
        String id = bench.upload(workbook("a", 25), "guide", "指南");
        Runnable down = refused(503, null);
        bench.embedding.next(ok(), down, down, down, down, down, down);

        bench.process(bench.first);

        assertFailed(id, RagIngestionStage.EMBED, IngestionFailedException.UPSTREAM_UNAVAILABLE);
        assertThat(bench.first.waits.stream().mapToLong(Duration::toSeconds).sum()).isEqualTo(2 + 4 + 8 + 16 + 32);
        assertThat(bench.task(id).getProcessedCount()).isEqualTo(10);
        assertThat(staged()).hasSize(10);
    }

    @Test
    void failuresWithProgressInBetweenDoNotAddUp() throws Exception {
        String id = bench.upload(workbook("a", 25), "guide", "指南");
        Runnable down = refused(503, null);
        bench.embedding.next(down, down, down, ok(), down, down, down);

        bench.process(bench.first);

        assertThat(bench.first.waits.stream().mapToLong(Duration::toSeconds).sum()).isEqualTo(2 * (2 + 4 + 8));
        assertThat(bench.task(id).getStage()).isEqualTo(RagIngestionStage.GRAPH);
    }

    @Test
    void chunksThatDoNotReadBackCorrectlyAreThrownAwayAndRewrittenOnRetry() throws Exception {
        String id = bench.upload(workbook("a", 25), "guide", "指南");
        bench.embedding.next(ok(), () -> bench.vectors.setPayload(VectorWorkload.BULK, Map.of("tenant_id", TENANT, "chunk_index", 3),
                Map.of("content", "写坏了")));

        bench.process(bench.first);

        assertFailed(id, RagIngestionStage.ACTIVATE, IngestionFailedException.VERIFICATION_FAILED);
        assertThat(bench.task(id).getProcessedCount()).as("清掉了就不再算写过").isZero();
        assertThat(active()).isEmpty();
        assertThat(staged()).isEmpty();
        as(TENANT, () -> bench.service(bench.first).retry(id));
        bench.process(bench.first);
        assertThat(bench.embedding.sizes()).as("从头写一遍").containsExactly(10, 10, 5, 10, 10, 5);
        assertThat(active()).hasSize(25).noneMatch(chunk -> "写坏了".equals(chunk.get("content")));
    }

    @Test
    void aNewVersionReplacesTheOldOneOnlyWhenItIsReady() throws Exception {
        String old = bench.upload(workbook("旧", 5), "guide", "指南");
        bench.process(bench.first);
        bench.clock.advance(Duration.ofMinutes(-5)); // 时钟往回拨过，新版本也要换得下旧版本
        String id = bench.upload(workbook("新", 15), "guide", "指南");
        bench.embedding.next(ok(), () -> assertThat(active()).as("写的过程中旧版本照常检索").hasSize(5)
                .allMatch(chunk -> chunk.get("document_id").equals(bench.task(old).getDocumentId())));

        bench.process(bench.first);

        assertThat(bench.task(id).getDocumentVersion()).isEqualTo(2);
        assertThat(active()).hasSize(15).allMatch(chunk -> chunk.get("document_id").equals(bench.task(id).getDocumentId()));
        assertThat(bench.vectors.chunks("document_status", "SUPERSEDED")).hasSize(5);
    }

    @Test
    void twoFilesWithOneCodeActivatedTogetherLeaveOnlyOneActive() throws Exception {
        String a = bench.upload(workbook("甲", 5), "guide", "指南");
        String b = bench.upload(bench.second, TENANT, BASE, workbook("乙", 5), "guide", "指南").id();
        bench.embedding.next(() -> assertThat(processQuietly(bench.second)).isTrue());

        bench.process(bench.first);

        assertThat(bench.task(a).getDocumentRevision()).isEqualTo(bench.task(b).getDocumentRevision());
        assertThat(active()).hasSize(5);
        assertThat(bench.vectors.chunks("document_status", "SUPERSEDED")).hasSize(5);
    }

    @Test
    void anActivationThatStoppedHalfwayIsFinishedWithoutRewriting() throws Exception {
        bench.upload(workbook("旧", 5), "guide", "指南");
        bench.process(bench.first);
        bench.upload(workbook("新", 15), "guide", "指南");
        doThrow(new SimulatedCrash()).doCallRealMethod().when(bench.vectors)
                .setPayload(any(), any(), eq(Map.of("document_status", "SUPERSEDED")));
        assertThatThrownBy(() -> bench.process(bench.first)).isInstanceOf(SimulatedCrash.class);
        assertThat(active()).as("新旧两版都启用着").hasSize(20);
        bench.embedding.batches.clear();
        bench.clock.advance(Duration.ofSeconds(121));

        bench.process(bench.second);

        assertThat(bench.embedding.batches).isEmpty();
        // 新旧两份各解析过一次，接手时没有再解析：重新识别的文字可能和上次不同，会动到正在检索的切片。
        verify(bench.tasks, times(2)).content(any(), any());
        assertThat(active()).hasSize(15);
        assertThat(bench.vectors.chunks("document_status", "SUPERSEDED")).hasSize(5);
    }

    @Test
    void uploadingAHalfSwitchedVersionUnderAnotherTitleFinishesTheSwitch() throws Exception {
        byte[] file = workbook("新", 15);
        String id = halfSwitched(file);

        assertThat(bench.upload(file, "guide", "新标题")).isEqualTo(id);
        bench.process(bench.first);

        assertThat(bench.task(id).getReused()).isTrue();
        assertOnlyTheNewVersionIsActive();
    }

    @Test
    void dismissingAHalfSwitchedVersionFinishesTheSwitchToo() throws Exception {
        String id = halfSwitched(workbook("新", 15));

        as(TENANT, () -> bench.service(bench.first).dismiss(id));
        bench.process(bench.first);

        assertThat(bench.task(id)).isNull();
        assertOnlyTheNewVersionIsActive();
    }

    /** 新版本启用了，换下旧版本那一步被向量库拒了：两版都在被检索。 */
    private String halfSwitched(byte[] file) throws Exception {
        bench.upload(workbook("旧", 5), "guide", "指南");
        bench.process(bench.first);
        doThrow(ExternalServiceException.httpFailure("Qdrant", 403)).doCallRealMethod().when(bench.vectors)
                .setPayload(any(), any(), eq(Map.of("document_status", "SUPERSEDED")));
        String id = bench.upload(file, "guide", "指南");
        bench.process(bench.first);
        assertFailed(id, RagIngestionStage.ACTIVATE, IngestionFailedException.UPSTREAM_REJECTED);
        assertThat(active()).hasSize(5 + 15);
        return id;
    }

    private void assertOnlyTheNewVersionIsActive() {
        assertThat(active()).hasSize(15).allSatisfy(chunk -> assertThat(chunk).containsEntry("document_version", 2));
        assertThat(bench.vectors.chunks("document_status", "SUPERSEDED")).hasSize(5);
    }

    @Test
    void aFileThatIsAlreadyActiveIsNotWrittenAgain() throws Exception {
        byte[] file = workbook("a", 25);
        String first = bench.upload(file, "guide", "指南");
        bench.process(bench.first);
        when(bench.graphs.buildDocument(any(), anyInt())).thenReturn(new GraphBuildVO("b", BASE, "SUCCEEDED", 1, 1, 3, 2,
                null, null, null, 25, 25, 0, List.of()));
        bench.track(bench.first);
        assertThat(bench.task(first).getStatus()).isEqualTo(RagIngestionStatus.SUCCEEDED);
        bench.embedding.batches.clear();

        String again = bench.upload(file, "another", "另一个标题");
        bench.process(bench.first);

        assertThat(again).isNotEqualTo(first);
        RagIngestionTask task = bench.task(again);
        assertThat(task.getReused()).isTrue();
        assertThat(task).as("显示文档实际的样子，不是这次填的").extracting(RagIngestionTask::getDocumentTitle,
                        RagIngestionTask::getDocumentCode, RagIngestionTask::getDocumentVersion, RagIngestionTask::getDocumentRevision,
                        RagIngestionTask::getProcessedCount, RagIngestionTask::getTotalCount)
                .containsExactly("指南", "guide", 1, bench.task(first).getDocumentRevision(), 25, 25);
        assertThat(task.getStage()).isEqualTo(RagIngestionStage.GRAPH);
        assertThat(bench.embedding.batches).isEmpty();
        assertThat(active()).hasSize(25);
    }

    @Test
    void chunksLeftByAnEarlierAttemptAreRemovedBeforeWriting() throws Exception {
        String id = bench.upload(workbook("a", 5), "guide", "指南");
        stage("没人要的", bench.task(id).getDocumentId(), 1L);
        bench.embedding.next(() -> assertThat(staged()).as("这次要是放弃了，别处不会再清它们").isEmpty());

        bench.process(bench.first);

        assertThat(active()).hasSize(5);
    }

    @Test
    void chunksThatNoLongerComeOutOfParsingAreRemovedWhenContinuing() throws Exception {
        String id = bench.upload(workbook("a", 25), "guide", "指南");
        bench.embedding.next(ok(), interrupted());
        assertThatThrownBy(() -> bench.process(bench.first)).isInstanceOf(InterruptedException.class);
        stage("上次识别出来的字", bench.task(id).getDocumentId(), bench.task(id).getDocumentRevision());

        bench.process(bench.first);

        assertThat(bench.embedding.sizes()).containsExactly(10, 10, 5);
        assertThat(bench.task(id).getStage()).as("多出来的那片删掉了，校验才对得上").isEqualTo(RagIngestionStage.GRAPH);
        assertThat(bench.task(id).getProcessedCount()).isEqualTo(25);
        assertThat(active()).hasSize(25);
    }

    /** 重新识别后条数变了：文字没变的那些片也要重写，序号和总数才对得上。 */
    @Test
    void chunksNumberedByAnEarlierParseAreWrittenAgain() throws Exception {
        String id = bench.upload(workbook("a", 25), "guide", "指南");
        bench.embedding.next(ok(), interrupted());
        assertThatThrownBy(() -> bench.process(bench.first)).isInstanceOf(InterruptedException.class);
        bench.vectors.setPayload(VectorWorkload.BULK, Map.of("tenant_id", TENANT, "chunk_index", 3), Map.of("document_chunk_count", 26));
        bench.vectors.setPayload(VectorWorkload.BULK, Map.of("tenant_id", TENANT, "chunk_index", 4), Map.of("chunk_index", 40));

        bench.process(bench.first);

        assertThat(bench.embedding.sizes()).as("写好的 10 片里有 2 片要重写").containsExactly(10, 10, 7);
        assertThat(bench.task(id).getProcessedCount()).isEqualTo(25);
        assertThat(active()).hasSize(25).allSatisfy(chunk -> assertThat(chunk).containsEntry("document_chunk_count", 25))
                .extracting(chunk -> chunk.get("chunk_index")).contains(4).doesNotContain(40);
    }

    @Test
    void documentsWithDifferentCodesLeaveEachOtherAlone() throws Exception {
        String a = bench.indexed("a");
        String b = bench.indexed("b");

        assertThat(List.of(a, b)).extracting(id -> bench.task(id).getDocumentVersion()).containsOnly(1);
        assertThat(active()).hasSize(50);
    }

    @Test
    void theSameFileInAnotherBaseOrTenantIsAnotherDocument() throws Exception {
        byte[] file = workbook("a", 5);
        String here = bench.upload(TENANT, BASE, file, "guide", "指南").id();
        String otherBase = bench.upload(TENANT, "kb2", file, "guide", "指南").id();
        String otherTenant = bench.upload("200", BASE, file, "guide", "指南").id();
        for (int times = 0; times < 3; times++) {
            assertThat(bench.process(bench.first)).isTrue();
        }

        assertThat(List.of(here, otherBase, otherTenant)).extracting(id -> bench.task(id).getDocumentId()).doesNotHaveDuplicates();
        assertThat(List.of(here, otherBase, otherTenant)).extracting(id -> bench.task(id).getDocumentVersion())
                .as("版本各算各的").containsOnly(1);
        assertThat(active()).as("谁也没把谁换下来").hasSize(15);
        assertThat(bench.vectors.chunks("tenant_id", "200")).hasSize(5);
    }

    private void assertFailed(String id, RagIngestionStage stage, String code) {
        RagIngestionTask task = bench.task(id);
        assertThat(task.getStatus()).isEqualTo(RagIngestionStatus.FAILED);
        assertThat(task.getStage()).isEqualTo(stage);
        assertThat(task.getFailureCode()).isEqualTo(code);
        assertThat(task.getFinishedTime()).isNotNull();
    }

    private void stage(String chunkId, String documentId, long revision) {
        bench.vectors.ensureCollection(VectorWorkload.BULK);
        bench.vectors.upsert(VectorWorkload.BULK, List.of(new VectorPoint(chunkId, new float[3], Map.of("tenant_id", TENANT,
                "document_id", documentId, "document_revision", revision, "document_status", "STAGING",
                "chunk_id", chunkId))));
    }

    private boolean processQuietly(FakeInstance instance) {
        try {
            return bench.process(instance);
        } catch (InterruptedException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private List<Map<String, Object>> active() {
        return bench.vectors.chunks("document_status", "ACTIVE");
    }

    private List<Map<String, Object>> staged() {
        return bench.vectors.chunks("document_status", "STAGING");
    }
}
