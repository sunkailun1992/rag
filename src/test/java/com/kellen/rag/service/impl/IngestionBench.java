package com.kellen.rag.service.impl;

import com.kellen.rag.client.EmbeddingClient;
import com.kellen.rag.client.RagEngineClient;
import com.kellen.rag.config.RagVectorProperties;
import com.kellen.rag.entity.RagIngestionTask;
import com.kellen.rag.entity.vo.RagIngestionTaskVO;
import com.kellen.rag.exception.ExternalServiceException;
import com.kellen.rag.mapper.RagIngestionTaskMapper;
import com.kellen.rag.parser.KnowledgeDocumentParser;
import com.kellen.rag.service.RagKnowledgeGraphService;
import com.kellen.utils.context.TenantContextHolder;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.mock.web.MockMultipartFile;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.function.Supplier;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;

/** 摄取用例共用的台子：上传、解析、处理、图谱跟踪都是真的；任务表和向量库在内存里，向量化与图谱引擎的结果由用例排定，时间由用例往前拨。 */
final class IngestionBench {

    static final String TENANT = "100";
    static final String BASE = "kb";

    final TestClock clock = new TestClock();
    final InMemoryIngestionTasks table = new InMemoryIngestionTasks(clock);
    final RagIngestionTaskMapper tasks = table.mapper();
    final InMemoryVectors vectors = spy(new InMemoryVectors());
    final ScriptedEmbedding embedding = new ScriptedEmbedding();
    final RagKnowledgeGraphService graphs = mock(RagKnowledgeGraphService.class);
    /** 两个并存的服务实例。 */
    final FakeInstance first = new FakeInstance("first", clock);
    final FakeInstance second = new FakeInstance("second", clock);
    final RagVectorProperties properties = new RagVectorProperties();

    private final ObjectMapper mapper = new ObjectMapper();
    private final KnowledgeDocumentParser parser = new KnowledgeDocumentParser(properties, mock(RagEngineClient.class));
    private final DocumentIndexer indexer = new DocumentIndexer(properties, parser, embedding, vectors);

    IngestionBench() {
        properties.setEmbeddingDimension(ScriptedEmbedding.DIMENSION);
    }

    DefaultRagIngestionService service(FakeInstance instance) {
        return new DefaultRagIngestionService(properties, parser, tasks, instance, mapper);
    }

    /** 让一个实例处理一份文档。 */
    boolean process(FakeInstance instance) throws InterruptedException {
        return new RagIngestionProcessor(tasks, indexer, properties, instance).processNext();
    }

    /** 让一个实例看一轮图谱。 */
    void track(FakeInstance instance) {
        new RagIngestionGraphTracker(tasks, graphs, instance, mapper).track();
    }

    /** 以某个租户的身份做一件事；真的请求里由登录信息给出租户，和后台线程各用各的，所以做完要还原。 */
    static <T> T as(String tenant, Supplier<T> action) {
        String before = TenantContextHolder.getTenantId();
        TenantContextHolder.setTenantId(tenant);
        try {
            return action.get();
        } finally {
            if (before == null) {
                TenantContextHolder.clear();
            } else {
                TenantContextHolder.setTenantId(before);
            }
        }
    }

    /** @return 任务 ID */
    String upload(byte[] file, String code, String title) {
        return upload(TENANT, BASE, file, code, title).id();
    }

    RagIngestionTaskVO upload(String tenant, String base, byte[] file, String code, String title) {
        return upload(first, tenant, base, file, code, title);
    }

    /** 请求落在指定的实例上。 */
    RagIngestionTaskVO upload(FakeInstance instance, String tenant, String base, byte[] file, String code, String title) {
        return as(tenant, () -> service(instance).submit(new MockMultipartFile("file", "量表.xlsx", null, file), base, code, title));
    }

    RagIngestionTaskVO view(String id) {
        return as(TENANT, () -> service(first).get(id));
    }

    RagIngestionTask task(String id) {
        return table.row(id);
    }

    /** 上传并处理完文档部分，只剩图谱。 */
    String indexed(String seed) throws InterruptedException {
        String id = upload(workbook(seed, 25), seed, seed);
        process(first);
        return id;
    }

    /** 一张表，表头加若干行；每次生成的字节都不一样，要传同一份文件就复用同一个数组。 */
    static byte[] workbook(String seed, int rows) {
        try (XSSFWorkbook workbook = new XSSFWorkbook(); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            var sheet = workbook.createSheet("知识记录");
            var header = sheet.createRow(0);
            header.createCell(0).setCellValue("名称");
            header.createCell(1).setCellValue("建议");
            for (int index = 1; index <= rows; index++) {
                var row = sheet.createRow(index);
                row.createCell(0).setCellValue(seed + index);
                row.createCell(1).setCellValue("第 " + index + " 条建议");
            }
            workbook.write(output);
            return output.toByteArray();
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    static Runnable ok() {
        return () -> { };
    }

    /** 模型接口回一个错误状态。 */
    static Runnable refused(int status, Duration retryAfter) {
        return () -> {
            throw ExternalServiceException.httpFailure("Qwen", status, retryAfter, null);
        };
    }

    /** 停机打断了正在等的请求。 */
    static Runnable interrupted() {
        return () -> {
            Thread.currentThread().interrupt();
            throw ExternalServiceException.connectionFailure("Qwen", new InterruptedException());
        };
    }

    /** 进程当场没了：什么收尾都没来得及做。 */
    static Runnable crash() {
        return () -> {
            throw new SimulatedCrash();
        };
    }

    static final class SimulatedCrash extends Error {
    }

    /** 向量化替身：记下成功的每一批；{@link #next} 排定接下来几次调用先做什么，抛异常就是这次失败，排完了都成功。 */
    static final class ScriptedEmbedding implements EmbeddingClient {

        static final int DIMENSION = 3;

        final List<List<String>> batches = new ArrayList<>();
        private final Deque<Runnable> script = new ArrayDeque<>();

        void next(Runnable... steps) {
            script.addAll(List.of(steps));
        }

        List<Integer> sizes() {
            return batches.stream().map(List::size).toList();
        }

        @Override
        public List<float[]> embedDocuments(List<String> texts) {
            Runnable step = script.poll();
            if (step != null) {
                step.run();
            }
            batches.add(List.copyOf(texts));
            return texts.stream().map(text -> new float[DIMENSION]).toList();
        }
    }
}
