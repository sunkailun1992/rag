package com.kellen.rag.service.impl;

import com.kellen.rag.config.RagVectorProperties;
import com.kellen.rag.entity.RagIngestionTask;
import com.kellen.rag.entity.enums.RagIngestionStage;
import com.kellen.rag.entity.enums.RagIngestionStatus;
import com.kellen.rag.entity.vo.GraphSkippedSourceVO;
import com.kellen.rag.entity.vo.RagIngestionTaskVO;
import com.kellen.rag.exception.DocumentRejectedException;
import com.kellen.rag.exception.IngestionTaskConflictException;
import com.kellen.rag.exception.IngestionTaskNotFoundException;
import com.kellen.rag.mapper.RagIngestionTaskMapper;
import com.kellen.rag.parser.KnowledgeDocumentParser;
import com.kellen.rag.parser.KnowledgeDocumentParser.AcceptedFile;
import com.kellen.rag.service.RagIngestionService;
import com.kellen.utils.context.TenantContextHolder;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * 上传与任务查询。真正的处理在 {@link RagIngestionProcessor} 与 {@link RagIngestionGraphTracker}，这里只读写任务表再叫醒它们。
 */
@Service
public class DefaultRagIngestionService implements RagIngestionService {

    /** 同时有人传同一份文件、或后台正好改了状态，重读再试几次。 */
    private static final int MAX_ROUNDS = 5;

    private final RagVectorProperties properties;
    private final KnowledgeDocumentParser parser;
    private final RagIngestionTaskMapper tasks;
    private final IngestionInstance instance;
    private final ObjectMapper mapper;

    public DefaultRagIngestionService(RagVectorProperties properties, KnowledgeDocumentParser parser,
                                      RagIngestionTaskMapper tasks, IngestionInstance instance, ObjectMapper mapper) {
        this.properties = properties;
        this.parser = parser;
        this.tasks = tasks;
        this.instance = instance;
        this.mapper = mapper;
    }

    @Override
    public RagIngestionTaskVO submit(MultipartFile file, String knowledgeBase, String documentCode, String title) {
        String base = base(knowledgeBase);
        parser.checkSize(file.getSize());
        byte[] content = read(file);
        AcceptedFile accepted = parser.check(file.getOriginalFilename(), title, content);
        RagIngestionTask task = new RagIngestionTask();
        task.setKnowledgeBase(base);
        task.setSourceName(accepted.sourceName());
        task.setDocumentTitle(accepted.title());
        task.setDocumentCode(DocumentPayload.safeCode(documentCode, DocumentPayload.generatedCode(accepted.title()), "文档编码"));
        task.setFileSha256(DocumentPayload.sha256(content));
        task.setFileSize((long) content.length);
        task.setFileContent(content);
        task.setDocumentId(DocumentPayload.documentId(requireTenant(), base, task.getFileSha256()));
        task.setLeaseOwner(instance.id());
        for (int round = 0; round < MAX_ROUNDS; round++) {
            String id = accept(task);
            if (id != null) {
                instance.wake();
                return get(id);
            }
        }
        throw new IngestionTaskConflictException();
    }

    /** @return 收下这份文件的任务 ID；读到之后又变了就返回空，要重读 */
    private String accept(RagIngestionTask upload) {
        RagIngestionTask latest = tasks.latest(upload.getKnowledgeBase(), upload.getFileSha256());
        if (latest == null || latest.getStatus() == RagIngestionStatus.SUCCEEDED) {
            try {
                upload.setId(null);
                tasks.insert(upload);
            } catch (DuplicateKeyException exception) {
                return null;
            }
            if (latest != null && latest.getGraphSkippedCount() > 0) {
                tasks.dismiss(latest.getId()); // 上次缺行的那条还列着，由新的这条接替
            }
            return upload.getId();
        }
        boolean writing = latest.getStage() != RagIngestionStage.GRAPH
                && latest.getDocumentTitle().equals(upload.getDocumentTitle()) && sameCode(latest, upload);
        if (writing && latest.getStatus() != RagIngestionStatus.FAILED) {
            return latest.getId();
        }
        if (writing) {
            return resume(latest) ? latest.getId() : null;
        }
        // 标题写在每条切片里，编码决定版本，改了就得从头写。已经启用的也从头走一遍：还启用着就直接接上图谱，停用了就重新写入。
        upload.setId(latest.getId());
        upload.setVersion(latest.getVersion());
        upload.setStage(RagIngestionStage.PARSE);
        upload.setReused(false);
        upload.setProcessedCount(0);
        upload.setTotalCount(0);
        upload.setGraphSourceCount(0);
        return tasks.requeue(upload, instance.id(), upload.getFileContent()) == 1 ? latest.getId() : null;
    }

    /** 标题相同的两次上传是不是同一个编码；没填编码的，定下版次时可能已经沿用了旧编码（见 {@link DocumentIndexer#begin}）。 */
    private static boolean sameCode(RagIngestionTask latest, RagIngestionTask upload) {
        String title = upload.getDocumentTitle();
        return latest.getDocumentCode().equals(upload.getDocumentCode())
                || latest.getDocumentRevision() != null
                && upload.getDocumentCode().equals(DocumentPayload.generatedCode(title))
                && latest.getDocumentCode().equals(DocumentPayload.legacyCode(title));
    }

    @Override
    public List<RagIngestionTaskVO> list(String knowledgeBase, String fileSha256) {
        if (!StringUtils.hasText(fileSha256)) {
            String base = StringUtils.hasText(knowledgeBase) ? base(knowledgeBase) : null;
            return tasks.unfinished(base).stream().map(this::toVO).toList();
        }
        if (!fileSha256.matches("[0-9a-f]{64}")) {
            throw new DocumentRejectedException("文件指纹应当是 64 位小写十六进制的 SHA-256");
        }
        RagIngestionTask latest = tasks.latest(base(knowledgeBase), fileSha256);
        return latest == null ? List.of() : List.of(toVO(latest));
    }

    @Override
    public RagIngestionTaskVO get(String id) {
        return toVO(find(id));
    }

    @Override
    public RagIngestionTaskVO retry(String id) {
        RagIngestionTask task = find(id);
        if (task.getStatus() != RagIngestionStatus.FAILED || !IngestionFailedException.retryable(task.getFailureCode())
                || !resume(task)) {
            throw new IngestionTaskConflictException();
        }
        instance.wake();
        return get(id);
    }

    @Override
    public boolean dismiss(String id) {
        if (tasks.dismiss(id) == 0) {
            throw new IngestionTaskNotFoundException();
        }
        instance.wake(); // 正在等重试的马上停手，没启用的切片马上清
        return true;
    }

    /** 从断点接着做：进度、版次都留着，图谱阶段的只重做图谱。 */
    private boolean resume(RagIngestionTask failed) {
        if (failed.getStage() == RagIngestionStage.GRAPH) {
            failed.setGraphStatus("QUEUED");
        } else {
            failed.setStage(RagIngestionStage.PARSE);
        }
        return tasks.requeue(failed, instance.id(), null) == 1;
    }

    private RagIngestionTask find(String id) {
        RagIngestionTask task = tasks.find(id);
        if (task == null) {
            throw new IngestionTaskNotFoundException();
        }
        return task;
    }

    private RagIngestionTaskVO toVO(RagIngestionTask task) {
        boolean waiting = task.getStatus() == RagIngestionStatus.WAITING;
        boolean failed = task.getStatus() == RagIngestionStatus.FAILED;
        boolean parsed = task.getDocumentVersion() != null;
        return new RagIngestionTaskVO(task.getId(), task.getKnowledgeBase(), task.getSourceName(), task.getFileSize(),
                task.getFileSha256(), task.getDocumentTitle(), task.getDocumentCode(), parsed ? task.getDocumentId() : null,
                task.getDocumentVersion(), task.getStatus(), task.getStage(),
                task.getStage() == RagIngestionStage.GRAPH && !"CANCELLED".equals(task.getGraphStatus()), task.getReused(),
                task.getProcessedCount(), task.getTotalCount(), task.getWaitReason(),
                waiting ? instant(task.getNextRunTime()) : null, task.getFailureCode(), task.getFailureMessage(),
                failed && IngestionFailedException.retryable(task.getFailureCode()),
                instant(task.getSubmittedTime()), instant(task.getProgressTime()), graph(task));
    }

    private RagIngestionTaskVO.Graph graph(RagIngestionTask task) {
        if (task.getGraphStatus() == null) {
            return null;
        }
        List<GraphSkippedSourceVO> skipped = task.getGraphSkippedSources() == null ? List.of()
                : List.of(mapper.readValue(task.getGraphSkippedSources(), GraphSkippedSourceVO[].class));
        return new RagIngestionTaskVO.Graph(task.getGraphStatus(), task.getGraphSourceCount(), task.getGraphProcessedCount(),
                task.getGraphNodeCount(), task.getGraphEdgeCount(), task.getGraphSkippedCount(), skipped);
    }

    private static String instant(OffsetDateTime time) {
        return time.toInstant().toString();
    }

    private String base(String knowledgeBase) {
        return DocumentPayload.safeCode(knowledgeBase, properties.getDefaultKnowledgeBase(), "知识库编码");
    }

    private static byte[] read(MultipartFile file) {
        try {
            return file.getBytes();
        } catch (IOException exception) {
            throw new UncheckedIOException("读取上传文件失败", exception);
        }
    }

    private static String requireTenant() {
        String tenant = TenantContextHolder.getTenantId();
        if (!StringUtils.hasText(tenant)) {
            throw new IllegalStateException("缺少当前租户上下文");
        }
        return tenant;
    }
}
