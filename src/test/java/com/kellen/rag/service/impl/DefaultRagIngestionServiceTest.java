package com.kellen.rag.service.impl;

import com.kellen.rag.entity.RagIngestionTask;
import com.kellen.rag.entity.enums.RagIngestionStage;
import com.kellen.rag.entity.enums.RagIngestionStatus;
import com.kellen.rag.entity.enums.RagIngestionWaitReason;
import com.kellen.rag.entity.vo.GraphBuildVO;
import com.kellen.rag.entity.vo.GraphSkippedSourceVO;
import com.kellen.rag.entity.vo.RagIngestionTaskVO;
import com.kellen.rag.client.VectorWorkload;
import com.kellen.rag.exception.DocumentRejectedException;
import com.kellen.rag.exception.IngestionTaskConflictException;
import com.kellen.rag.exception.IngestionTaskNotFoundException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.multipart.MultipartFile;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.kellen.rag.service.impl.IngestionBench.BASE;
import static com.kellen.rag.service.impl.IngestionBench.TENANT;
import static com.kellen.rag.service.impl.IngestionBench.as;
import static com.kellen.rag.service.impl.IngestionBench.ok;
import static com.kellen.rag.service.impl.IngestionBench.refused;
import static com.kellen.rag.service.impl.IngestionBench.workbook;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 上传、重传、重试、放弃与查询。 */
class DefaultRagIngestionServiceTest {

    private final IngestionBench bench = new IngestionBench();

    @Test
    void anUploadIsStoredAndReturnsBeforeAnythingIsProcessed() {
        byte[] file = workbook("a", 25);

        RagIngestionTaskVO task = bench.upload(TENANT, null, file, null, " ");

        assertThat(task.status()).isEqualTo(RagIngestionStatus.QUEUED);
        assertThat(task.stage()).isEqualTo(RagIngestionStage.PARSE);
        assertThat(task.knowledgeBase()).as("没填就用缺省的").isEqualTo("general-knowledge");
        assertThat(task.title()).as("没填就用文件名").isEqualTo("量表");
        assertThat(task.documentCode()).startsWith("doc-");
        assertThat(task.fileSize()).isEqualTo(file.length);
        assertThat(task.documentId()).as("版本定下来之前还没有文档").isNull();
        assertThat(task.searchable()).isFalse();
        assertThat(task.retryable()).as("没失败就没有重试可点").isFalse();
        assertThat(task.graph()).isNull();
        assertThat(bench.task(task.id()).getFileContent()).isEqualTo(file);
        assertThat(bench.first.wakes).as("叫醒后台马上做").isEqualTo(1);
        assertThat(bench.embedding.batches).isEmpty();
    }

    @Test
    void whatCannotBeAcceptedIsRefusedOnTheSpotAndNotStored() {
        assertThatThrownBy(() -> bench.upload("不是表格".getBytes(), "guide", "指南")).isInstanceOf(DocumentRejectedException.class);
        assertThatThrownBy(() -> bench.upload(new byte[0], "guide", "指南")).isInstanceOf(DocumentRejectedException.class)
                .hasMessage("上传文件为空");
        assertThatThrownBy(() -> bench.upload(workbook("a", 1), "不行 的编码", "指南"))
                .isInstanceOf(DocumentRejectedException.class).hasMessageContaining("文档编码");
        assertThat(bench.table.size()).isZero();
    }

    @Test
    void anOversizedFileIsRefusedBeforeItIsReadIntoMemory() throws Exception {
        MultipartFile file = mock(MultipartFile.class);
        when(file.getSize()).thenReturn(bench.properties.getMaxFileBytes() + 1);

        assertThatThrownBy(() -> as(TENANT, () -> bench.service(bench.first).submit(file, BASE, null, null)))
                .isInstanceOf(DocumentRejectedException.class).hasMessage("上传文件超过大小限制");
        verify(file, never()).getBytes();
    }

    /** 文档 ID 由租户、知识库和文件算出，没有租户算出来的就是错的。 */
    @Test
    void anUploadWithoutATenantIsRefused() {
        MockMultipartFile file = new MockMultipartFile("file", "量表.xlsx", null, workbook("a", 1));

        assertThatThrownBy(() -> bench.service(bench.first).submit(file, BASE, null, null))
                .isInstanceOf(IllegalStateException.class).hasMessage("缺少当前租户上下文");
    }

    @Test
    void uploadingAFileThatIsAlreadyInProgressJoinsIt() throws Exception {
        byte[] file = workbook("a", 25);
        String id = bench.upload(file, "guide", "指南");
        bench.embedding.next(ok(), () -> assertThat(bench.upload(file, "guide", "指南")).isEqualTo(id));

        bench.process(bench.first);

        assertThat(bench.table.size()).isEqualTo(1);
        assertThat(bench.embedding.sizes()).as("没有打断正在做的").containsExactly(10, 10, 5);
        assertThat(bench.task(id).getStage()).isEqualTo(RagIngestionStage.GRAPH);
    }

    @Test
    void uploadingAFailedFileAgainContinuesWhereItStopped() throws Exception {
        byte[] file = workbook("a", 25);
        String id = failAfterTenChunks(file);
        Long revision = bench.task(id).getDocumentRevision();

        assertThat(bench.upload(file, "guide", "指南")).isEqualTo(id);
        assertThat(bench.view(id).status()).isEqualTo(RagIngestionStatus.QUEUED);
        assertThat(bench.view(id).stage()).as("接着做也要先解析").isEqualTo(RagIngestionStage.PARSE);
        assertThat(bench.view(id).failureCode()).isNull();
        bench.process(bench.first);

        assertThat(bench.task(id).getDocumentRevision()).isEqualTo(revision);
        assertThat(bench.embedding.sizes()).containsExactly(10, 10, 5);
    }

    @ParameterizedTest
    @CsvSource({"guide, 新标题", "other, 指南", ", 指南"})
    void aChangedTitleOrCodeStartsOverSoNoChunkKeepsTheOldOne(String code, String title) throws Exception {
        byte[] file = workbook("a", 25);
        String id = failAfterTenChunks(file);

        assertThat(bench.upload(file, code, title)).isEqualTo(id);
        bench.process(bench.first);

        String expected = code == null ? DocumentPayload.generatedCode(title) : code;
        assertThat(bench.embedding.sizes()).containsExactly(10, 10, 10, 5);
        assertThat(bench.vectors.chunks("document_id", bench.task(id).getDocumentId())).hasSize(25)
                .allSatisfy(chunk -> assertThat(chunk).containsEntry("document_title", title)
                        .containsEntry("document_code", expected).containsEntry("document_status", "ACTIVE"));
    }

    /** 没填编码时按标题生成；同一个知识库里，编码一样就算新版本，会把原来那份换下来。 */
    @Test
    void withoutACodeOnlyTheSameTitleCountsAsANewVersion() throws Exception {
        String nursing = finished(workbook("a", 5), null, "护理指南 2024");
        String nutrition = finished(workbook("b", 6), null, "营养指南 2024");
        assertThat(bench.task(nutrition).getDocumentCode()).isNotEqualTo(bench.task(nursing).getDocumentCode());
        assertThat(bench.vectors.chunks("document_status", "ACTIVE")).as("两份都在").hasSize(11);

        String newer = finished(workbook("c", 7), null, "护理指南 2024");

        assertThat(bench.task(newer).getDocumentCode()).isEqualTo(bench.task(nursing).getDocumentCode());
        assertThat(bench.task(newer).getDocumentVersion()).isEqualTo(2);
        assertThat(bench.vectors.chunks("document_status", "ACTIVE")).as("只换下同名的那份").hasSize(13);
    }

    /** 以前生成的编码只有标题里的字母、数字；那时入库的文档，新版本要接在同一个编码下。 */
    @Test
    void aNewVersionOfADocumentStoredUnderAnOldStyleCodeKeepsThatCode() throws Exception {
        finished(workbook("a", 5), "cga-2024", "CGA 护理指南 2024");
        byte[] file = workbook("b", 25);
        String id = bench.upload(file, null, "CGA 护理指南 2024");
        bench.embedding.next(ok(), () -> assertThat(bench.upload(file, null, "CGA 护理指南 2024")).isEqualTo(id));

        bench.process(bench.first);

        assertThat(bench.task(id).getDocumentCode()).isEqualTo("cga-2024");
        assertThat(bench.task(id).getDocumentVersion()).isEqualTo(2);
        assertThat(bench.embedding.sizes()).as("处理途中又传一次，没有从头来").containsExactly(5, 10, 10, 5);
        assertThat(bench.vectors.chunks("document_status", "ACTIVE")).hasSize(25)
                .allSatisfy(chunk -> assertThat(chunk).containsEntry("document_code", "cga-2024"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aFailedNewVersionUnderAnOldStyleCodeContinuesWhereItStopped(boolean uploadedAgain) throws Exception {
        finished(workbook("a", 5), "cga-2024", "CGA 护理指南 2024");
        byte[] file = workbook("b", 25);
        String id = bench.upload(file, null, "CGA 护理指南 2024");
        bench.embedding.next(ok(), refused(403, null));
        bench.process(bench.first);

        if (uploadedAgain) {
            assertThat(bench.upload(file, null, "CGA 护理指南 2024")).isEqualTo(id);
        } else {
            as(TENANT, () -> bench.service(bench.first).retry(id));
        }
        bench.process(bench.first);

        assertThat(bench.task(id).getDocumentCode()).isEqualTo("cga-2024");
        assertThat(bench.embedding.sizes()).as("写好的没有重写").containsExactly(5, 10, 10, 5);
        assertThat(bench.vectors.chunks("document_status", "ACTIVE")).as("旧版本换下来了").hasSize(25);
    }

    /** 手填的编码碰巧和旧规则生成的一样；还没开始写就清空重传，是改了编码，不是沿用。 */
    @Test
    void clearingATypedCodeBeforeAnythingIsWrittenCountsAsAChange() throws Exception {
        byte[] file = workbook("a", 5);
        String id = bench.upload(file, "cga-2024", "CGA 护理指南 2024");

        assertThat(bench.upload(file, null, "CGA 护理指南 2024")).isEqualTo(id);
        bench.process(bench.first);

        assertThat(bench.task(id).getDocumentCode()).isEqualTo(DocumentPayload.generatedCode("CGA 护理指南 2024"));
    }

    @Test
    void anOldStyleCodeHeldByAnotherTitleOrByNothingActiveIsNotTakenOver() throws Exception {
        finished(workbook("a", 5), "cga-2024", "CGA 营养指南 2024");
        String other = finished(workbook("b", 6), null, "CGA 护理指南 2024");
        assertThat(bench.task(other).getDocumentCode()).isEqualTo(DocumentPayload.generatedCode("CGA 护理指南 2024"));
        assertThat(bench.vectors.chunks("document_status", "ACTIVE")).as("两份都在").hasSize(11);

        String stopped = finished(workbook("c", 5), "cga", "CGA 量表");
        bench.vectors.setPayload(VectorWorkload.BULK, Map.of("tenant_id", TENANT, "document_id", bench.task(stopped).getDocumentId()),
                Map.of("document_status", "DELETED"));
        assertThat(bench.task(finished(workbook("d", 5), null, "CGA 量表")).getDocumentCode()).as("旧的已经停用")
                .isEqualTo(DocumentPayload.generatedCode("CGA 量表"));
    }

    /** 用户自己填的编码原样照用；做到一半已经沿用了旧编码的，改填别的再传也按新填的来。 */
    @Test
    void aCodeTheUserTypedIsNeverReplaced() throws Exception {
        finished(workbook("a", 5), "cga-2024", "CGA 护理指南 2024");
        assertThat(bench.task(finished(workbook("b", 6), "guide", "CGA 护理指南 2024")).getDocumentCode()).isEqualTo("guide");
        byte[] file = workbook("c", 25);
        String id = bench.upload(file, null, "CGA 护理指南 2024");
        bench.embedding.next(ok(), refused(403, null));
        bench.process(bench.first);
        assertThat(bench.task(id).getDocumentCode()).isEqualTo("cga-2024");

        bench.upload(file, "other", "CGA 护理指南 2024");
        bench.process(bench.first);

        assertThat(bench.task(id).getDocumentCode()).isEqualTo("other");
        assertThat(bench.vectors.chunks("document_status", "ACTIVE")).as("三个编码各是各的").hasSize(5 + 6 + 25);
    }

    @Test
    void aReuploadWhileAnotherInstanceIsWritingStaysWithThatInstance() throws Exception {
        byte[] file = workbook("a", 25);
        String id = bench.upload(file, "guide", "旧标题");
        bench.embedding.next(ok(), () -> {
            // 用户这时换了标题再传一次，请求落在另一个实例上
            bench.upload(bench.second, TENANT, BASE, file, "guide", "新标题");
            assertThat(bench.task(id).getLeaseOwner()).as("换实例的话两边会互相清掉对方的切片").isEqualTo("first");
        });

        bench.process(bench.first);
        assertThat(bench.task(id).getStatus()).as("旧的一遍停手了，没有盖掉新的提交").isEqualTo(RagIngestionStatus.QUEUED);
        assertThat(bench.process(bench.second)).isFalse();
        bench.process(bench.first);

        assertThat(bench.task(id).getStage()).isEqualTo(RagIngestionStage.GRAPH);
        assertThat(bench.vectors.chunks("document_id", bench.task(id).getDocumentId())).hasSize(25)
                .allSatisfy(chunk -> assertThat(chunk).containsEntry("document_title", "新标题"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"指南", "新标题"})
    void uploadingAgainAfterTheDocumentWasDeactivatedWritesItAgain(String title) throws Exception {
        byte[] file = workbook("a", 25);
        String id = bench.upload(file, "guide", "指南");
        bench.process(bench.first);
        // 图谱还在建，用户停用了这份文档
        bench.vectors.setPayload(VectorWorkload.BULK, Map.of("tenant_id", TENANT, "document_id", bench.task(id).getDocumentId()),
                Map.of("document_status", "DELETED"));
        bench.clock.advance(Duration.ofSeconds(1));

        assertThat(bench.upload(file, "guide", title)).isEqualTo(id);
        bench.process(bench.first);

        assertThat(bench.embedding.sizes()).containsExactly(10, 10, 5, 10, 10, 5);
        assertThat(bench.vectors.chunks("document_status", "ACTIVE")).hasSize(25);
        assertThat(bench.vectors.chunks("document_status", "DELETED")).as("停用时留下的旧切片不再留着").isEmpty();
        assertThat(bench.task(id).getReused()).isFalse();
        assertThat(bench.task(id).getDocumentVersion()).as("版本号接着停用前的往上加").isEqualTo(2);
    }

    @Test
    void whoeverLosesTheRaceGetsTheTaskThatWon() {
        byte[] file = workbook("a", 5);
        List<String> winner = new ArrayList<>();
        doAnswer(call -> {
            RagIngestionTask other = call.getArgument(0);
            bench.table.insert(other);
            winner.add(other.getId());
            throw new DuplicateKeyException("uk_rag_ingestion_task_open");
        }).when(bench.tasks).insert(any(RagIngestionTask.class));

        String id = bench.upload(file, "guide", "指南");

        assertThat(winner).containsExactly(id);
        assertThat(bench.table.size()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"指南", "新标题"})
    void aTaskDismissedJustBeforeTheReuploadLandsIsReplacedByANewOne(String title) throws Exception {
        byte[] file = workbook("a", 25);
        String failed = failAfterTenChunks(file);
        doAnswer(call -> {
            bench.table.dismiss(failed);
            return 0;
        }).when(bench.tasks).requeue(any(), any(), any());

        String id = bench.upload(file, "guide", title);

        assertThat(id).isNotEqualTo(failed);
        assertThat(bench.view(id).status()).isEqualTo(RagIngestionStatus.QUEUED);
    }

    @Test
    void theListShowsWhatIsUnfinishedAndAFingerprintFindsFinishedOnesToo() throws Exception {
        byte[] done = workbook("a", 5);
        String finished = bench.upload(done, "a", "a");
        bench.process(bench.first);
        when(bench.graphs.buildDocument(any(), anyInt())).thenReturn(succeeded(0, List.of()));
        bench.track(bench.first);
        bench.clock.advance(Duration.ofSeconds(1));
        String older = bench.upload(workbook("b", 5), "b", "b");
        bench.clock.advance(Duration.ofSeconds(1));
        String newer = bench.upload(workbook("c", 5), "c", "c");
        bench.upload("200", BASE, workbook("d", 5), "d", "d");

        assertThat(as(TENANT, () -> bench.service(bench.first).list(BASE, null))).extracting(RagIngestionTaskVO::id)
                .as("新的在前，别的租户的看不到").containsExactly(newer, older);
        assertThat(as(TENANT, () -> bench.service(bench.first).list(BASE, DocumentPayload.sha256(done))))
                .extracting(RagIngestionTaskVO::id).containsExactly(finished);
        assertThat(as("200", () -> bench.service(bench.first).list(BASE, DocumentPayload.sha256(done)))).isEmpty();
        assertThatThrownBy(() -> as(TENANT, () -> bench.service(bench.first).list(BASE, "ABC")))
                .isInstanceOf(DocumentRejectedException.class).hasMessageContaining("文件指纹");
    }

    /** 页面缺省看全部知识库。没填知识库的上传进缺省库，所以按文件找时没填也在那里找。 */
    @Test
    void withoutABaseTheListCoversAllOfThemButAFileIsLookedUpWhereItWouldBeStored() {
        byte[] file = workbook("a", 5);
        String inDefault = bench.upload(TENANT, null, file, "a", "a").id();
        bench.clock.advance(Duration.ofSeconds(1));
        String elsewhere = bench.upload(TENANT, BASE, file, "a", "a").id();

        assertThat(as(TENANT, () -> bench.service(bench.first).list(" ", null))).extracting(RagIngestionTaskVO::id)
                .containsExactly(elsewhere, inDefault);
        assertThat(as(TENANT, () -> bench.service(bench.first).list(BASE, null))).extracting(RagIngestionTaskVO::id)
                .containsExactly(elsewhere);
        assertThat(as(TENANT, () -> bench.service(bench.first).list(null, DocumentPayload.sha256(file))))
                .extracting(RagIngestionTaskVO::id).containsExactly(inDefault);
    }

    @Test
    void onlyAFailureWorthRetryingCanBeRetried() throws Exception {
        String running = bench.upload(workbook("a", 5), "a", "a");
        String rejected = bench.upload(workbook("空", 0), "b", "b");
        bench.process(bench.first);
        bench.process(bench.first);

        assertThat(bench.view(rejected).status()).isEqualTo(RagIngestionStatus.FAILED);
        assertThat(bench.view(rejected).retryable()).as("文件本身的问题，原样重试没有用").isFalse();
        assertThatThrownBy(() -> as(TENANT, () -> bench.service(bench.first).retry(rejected)))
                .isInstanceOf(IngestionTaskConflictException.class);
        assertThatThrownBy(() -> as(TENANT, () -> bench.service(bench.first).retry(running)))
                .isInstanceOf(IngestionTaskConflictException.class);
    }

    @Test
    void aDismissedTaskIsGoneFromThePageAtOnce() throws Exception {
        String id = bench.upload(workbook("a", 5), "a", "a");

        assertThat(as(TENANT, () -> bench.service(bench.first).dismiss(id))).isTrue();

        assertThat(bench.first.wakes).as("上传、放弃各叫醒一次").isEqualTo(2);
        assertThat(as(TENANT, () -> bench.service(bench.first).list(BASE, null))).isEmpty();
        assertThatThrownBy(() -> bench.view(id)).isInstanceOf(IngestionTaskNotFoundException.class);
        assertThatThrownBy(() -> as(TENANT, () -> bench.service(bench.first).dismiss(id)))
                .isInstanceOf(IngestionTaskNotFoundException.class);
        bench.process(bench.first);
        assertThat(bench.table.size()).as("什么都没写过，直接删掉这一行").isZero();
    }

    @Test
    void anotherTenantCanNeitherSeeNorTouchATask() throws Exception {
        String id = failAfterTenChunks(workbook("a", 25));

        assertThatThrownBy(() -> as("200", () -> bench.service(bench.first).get(id))).isInstanceOf(IngestionTaskNotFoundException.class);
        assertThatThrownBy(() -> as("200", () -> bench.service(bench.first).retry(id))).isInstanceOf(IngestionTaskNotFoundException.class);
        assertThatThrownBy(() -> as("200", () -> bench.service(bench.first).dismiss(id))).isInstanceOf(IngestionTaskNotFoundException.class);
        assertThat(bench.task(id).getStatus()).isEqualTo(RagIngestionStatus.FAILED);
    }

    @Test
    void aWaitingTaskSaysWhyAndUntilWhen() throws Exception {
        String id = bench.upload(workbook("a", 25), "guide", "指南");
        bench.embedding.next(ok(), refused(429, Duration.ofSeconds(60)));
        List<RagIngestionTaskVO> seen = new ArrayList<>();
        bench.first.duringWait(() -> seen.add(bench.view(id)));
        bench.process(bench.first);

        RagIngestionTaskVO waiting = seen.getFirst();
        assertThat(waiting.status()).isEqualTo(RagIngestionStatus.WAITING);
        assertThat(waiting.waitReason()).isEqualTo(RagIngestionWaitReason.RATE_LIMITED);
        assertThat(waiting.nextRunAt()).isEqualTo("2026-01-05T02:01:00Z");
        assertThat(waiting.processedCount()).isEqualTo(10);
        assertThat(waiting.totalCount()).isEqualTo(25);
        assertThat(waiting.documentId()).isNotNull();
        assertThat(bench.view(id).waitReason()).as("不等了就不再显示").isNull();
        assertThat(bench.view(id).nextRunAt()).isNull();
        assertThat(bench.view(id).searchable()).as("文档启用了，图谱还没建也能检索").isTrue();
    }

    @Test
    void aFinishedTaskNamesTheRowsTheGraphLeftOut() throws Exception {
        String id = bench.indexed("a");
        when(bench.graphs.buildDocument(any(), anyInt())).thenReturn(succeeded(1,
                List.of(new GraphSkippedSourceVO("量表.xlsx", "第12行", "GRAPH_EXTRACTION_UNGROUNDED"))));
        bench.track(bench.first);

        RagIngestionTaskVO.Graph graph = bench.view(id).graph();
        assertThat(bench.view(id).status()).isEqualTo(RagIngestionStatus.SUCCEEDED);
        assertThat(graph.skippedSourceCount()).isEqualTo(1);
        assertThat(graph.skippedSources()).containsExactly(new GraphSkippedSourceVO("量表.xlsx", "第12行", "GRAPH_EXTRACTION_UNGROUNDED"));
        assertThat(graph.nodeCount()).isEqualTo(30);
        assertThat(listed()).as("离开页面再回来，缺哪几行还看得到").containsExactly(id);

        as(TENANT, () -> bench.service(bench.first).dismiss(id));
        assertThat(listed()).as("收起了就不再列").isEmpty();
        bench.process(bench.first);
        assertThat(bench.vectors.chunks("document_status", "ACTIVE")).as("收起的只是这条记录").hasSize(25);
    }

    @Test
    void aFileUploadedAgainIsListedOnlyOnce() throws Exception {
        byte[] file = workbook("a", 25);
        when(bench.graphs.buildDocument(any(), anyInt())).thenReturn(succeeded(1, List.of()));
        bench.upload(file, "a", "a");
        bench.process(bench.first);
        bench.track(bench.first);

        String again = bench.upload(file, "a", "a");

        assertThat(listed()).containsExactly(again);
        while (bench.process(bench.first)) {
            bench.clock.advance(Duration.ofSeconds(1));
        }
        assertThat(bench.table.size()).isEqualTo(1);
        assertThat(bench.vectors.chunks("document_status", "ACTIVE")).hasSize(25);
    }

    private List<String> listed() {
        return as(TENANT, () -> bench.service(bench.first).list(BASE, null)).stream().map(RagIngestionTaskVO::id).toList();
    }

    /** 上传并启用一份文档，时钟往前走一点，免得和下一份同一时刻。 */
    private String finished(byte[] file, String code, String title) throws InterruptedException {
        String id = bench.upload(file, code, title);
        bench.process(bench.first);
        bench.clock.advance(Duration.ofSeconds(1));
        return id;
    }

    /** 写完第一批后模型接口拒绝访问。 */
    private String failAfterTenChunks(byte[] file) throws InterruptedException {
        String id = bench.upload(file, "guide", "指南");
        bench.embedding.next(ok(), refused(403, null));
        bench.process(bench.first);
        assertThat(bench.view(id).failureCode()).isEqualTo(IngestionFailedException.UPSTREAM_REJECTED);
        assertThat(bench.view(id).retryable()).isTrue();
        return id;
    }

    private static GraphBuildVO succeeded(int skipped, List<GraphSkippedSourceVO> sources) {
        return new GraphBuildVO("b", BASE, "SUCCEEDED", 1, 1, 30, 20, null, null, null, 25, 25, skipped, sources);
    }
}
