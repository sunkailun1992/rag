package com.kellen.rag.service.impl;

import com.kellen.rag.entity.RagIngestionTask;
import com.kellen.rag.entity.enums.RagIngestionStage;
import com.kellen.rag.entity.enums.RagIngestionStatus;
import com.kellen.rag.mapper.RagIngestionTaskMapper;
import com.kellen.utils.context.TenantContextHolder;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.PropertyAccessorFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Stream;

import static com.kellen.rag.entity.enums.RagIngestionStatus.DISMISSED;
import static com.kellen.rag.entity.enums.RagIngestionStatus.FAILED;
import static com.kellen.rag.entity.enums.RagIngestionStatus.QUEUED;
import static com.kellen.rag.entity.enums.RagIngestionStatus.RUNNING;
import static com.kellen.rag.entity.enums.RagIngestionStatus.SUCCEEDED;
import static com.kellen.rag.entity.enums.RagIngestionStatus.WAITING;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.mock;

/**
 * 内存里的任务表。每个方法照 {@link RagIngestionTaskMapper} 同名 SQL 的条件与写法做，时刻取假时钟；SQL 本身由 RagIngestionTaskMapperIT 在真库上验。
 */
public class InMemoryIngestionTasks {

    static final Duration LEASE = Duration.ofMinutes(2);

    /** 表里不许为空的列。 */
    private static final List<String> REQUIRED = List.of("tenantId", "knowledgeBase", "sourceName", "documentTitle", "documentCode",
            "fileSha256", "fileSize", "documentId", "reused", "status", "stage", "processedCount", "totalCount", "failureCount",
            "recoveryCount", "leaseOwner", "leaseUntil", "nextRunTime", "submittedTime", "progressTime", "graphAttempt",
            "graphUncertainCount",
            "graphSourceCount", "graphProcessedCount", "graphNodeCount", "graphEdgeCount", "graphSkippedCount");

    private final Map<String, RagIngestionTask> rows = new LinkedHashMap<>();
    private final TestClock clock;
    private int lastId;

    InMemoryIngestionTasks(TestClock clock) {
        this.clock = clock;
    }

    RagIngestionTaskMapper mapper() {
        return mock(RagIngestionTaskMapper.class, delegatesTo(this));
    }

    /** 用例核对用：整行，含文件内容；没有这一行时为空。 */
    RagIngestionTask row(String id) {
        RagIngestionTask row = rows.get(id);
        return row == null ? null : copy(row);
    }

    int size() {
        return rows.size();
    }

    // ---- 页面用 ----

    public int insert(Object entity) {
        RagIngestionTask upload = (RagIngestionTask) entity;
        if (stream(this::mine).anyMatch(row -> row.getKnowledgeBase().equals(upload.getKnowledgeBase())
                && row.getFileSha256().equals(upload.getFileSha256()) && unsettled(row))) {
            throw new DuplicateKeyException("uk_rag_ingestion_task_open");
        }
        if (upload.getId() == null) {
            upload.setId("task-" + ++lastId);
        }
        if (rows.containsKey(upload.getId())) {
            throw new DuplicateKeyException("rag_ingestion_task_pkey");
        }
        RagIngestionTask row = copy(upload);
        row.setTenantId(tenant());
        row.setVersion(1);
        row.setReused(false);
        row.setStatus(QUEUED);
        row.setStage(RagIngestionStage.PARSE);
        row.setProcessedCount(0);
        row.setTotalCount(0);
        row.setFailureCount(0);
        row.setRecoveryCount(0);
        row.setLeaseUntil(now().plus(LEASE));
        row.setNextRunTime(now());
        row.setSubmittedTime(now());
        row.setProgressTime(now());
        row.setGraphAttempt(0);
        row.setGraphUncertainCount(0);
        clearGraphCounts(row);
        row.setGraphSourceCount(0);
        store(row);
        return 1;
    }

    public List<RagIngestionTask> unfinished(String knowledgeBase) {
        return stream(this::mine).filter(row -> (unsettled(row) || row.getStatus() == SUCCEEDED && row.getGraphSkippedCount() > 0)
                        && (knowledgeBase == null || row.getKnowledgeBase().equals(knowledgeBase)))
                .sorted(newestFirst()).limit(200).map(InMemoryIngestionTasks::read).toList();
    }

    public RagIngestionTask latest(String knowledgeBase, String fileSha256) {
        return stream(this::mine).filter(row -> row.getKnowledgeBase().equals(knowledgeBase)
                        && row.getFileSha256().equals(fileSha256) && row.getStatus() != DISMISSED)
                .min(newestFirst()).map(InMemoryIngestionTasks::read).orElse(null);
    }

    public RagIngestionTask find(String id) {
        return stream(this::mine).filter(row -> row.getId().equals(id) && row.getStatus() != DISMISSED)
                .findFirst().map(InMemoryIngestionTasks::read).orElse(null);
    }

    public int requeue(RagIngestionTask task, String owner, byte[] content) {
        return update(task, row -> mine(row) && unsettled(row), row -> {
            boolean held = open(row) && !row.getLeaseUntil().isBefore(now());
            row.setVersion(row.getVersion() + 1);
            row.setStatus(QUEUED);
            row.setStage(task.getStage());
            row.setSourceName(task.getSourceName());
            row.setDocumentTitle(task.getDocumentTitle());
            row.setDocumentCode(task.getDocumentCode());
            row.setDocumentVersion(task.getDocumentVersion());
            row.setDocumentRevision(task.getDocumentRevision());
            row.setReused(task.getReused());
            row.setProcessedCount(task.getProcessedCount());
            row.setTotalCount(task.getTotalCount());
            row.setFileContent(content == null ? row.getFileContent() : content);
            row.setWaitReason(null);
            row.setFailureCode(null);
            row.setFailureMessage(null);
            row.setFailureCount(0);
            row.setRecoveryCount(0);
            row.setGraphUncertainCount(0);
            if (!held) {
                takeLease(row, owner);
            }
            row.setNextRunTime(now());
            row.setSubmittedTime(now());
            row.setProgressTime(now());
            row.setFinishedTime(null);
            row.setGraphBuildId(null);
            row.setGraphStatus(task.getGraphStatus());
            row.setGraphSourceCount(task.getGraphSourceCount());
            clearGraphCounts(row);
            row.setGraphStartedTime(null);
        });
    }

    public int dismiss(String id) {
        return update(id, row -> mine(row) && row.getStatus() != DISMISSED, row -> {
            row.setStatus(DISMISSED);
            row.setStage(RagIngestionStage.CLEANUP);
            row.setNextRunTime(now());
        });
    }

    // ---- 后台用 ----

    public RagIngestionTask nextDocument(String owner) {
        return stream(row -> row.getStage() != RagIngestionStage.GRAPH && (open(row) || row.getStatus() == DISMISSED)
                && due(row) && available(row, owner)).min(dueFirst()).map(InMemoryIngestionTasks::read).orElse(null);
    }

    public int start(RagIngestionTask task, String owner) {
        return update(task, row -> open(row) && available(row, owner), row -> {
            takeLease(row, owner);
            row.setRecoveryCount(row.getRecoveryCount() + (row.getStatus() == RUNNING ? 1 : 0));
            row.setStatus(RUNNING);
            row.setWaitReason(null);
        });
    }

    public int lease(RagIngestionTask task, String owner) {
        return update(task, row -> (open(row) || row.getStatus() == DISMISSED) && available(row, owner),
                row -> takeLease(row, owner));
    }

    public int owned(RagIngestionTask task, String owner) {
        return update(task, row -> held(row, owner), row -> { });
    }

    public RagIngestionTask content(RagIngestionTask task, String owner) {
        if (owned(task, owner) == 0) {
            return null;
        }
        RagIngestionTask content = new RagIngestionTask();
        content.setId(task.getId());
        content.setFileContent(rows.get(task.getId()).getFileContent());
        return content;
    }

    public int save(RagIngestionTask task, String owner, long delaySeconds) {
        return update(task, row -> held(row, owner), row -> {
            row.setStatus(task.getStatus());
            row.setStage(task.getStage());
            row.setDocumentTitle(task.getDocumentTitle());
            row.setDocumentCode(task.getDocumentCode());
            row.setDocumentVersion(task.getDocumentVersion());
            row.setDocumentRevision(task.getDocumentRevision());
            row.setReused(task.getReused());
            row.setProcessedCount(task.getProcessedCount());
            row.setTotalCount(task.getTotalCount());
            row.setWaitReason(task.getWaitReason());
            row.setFailureCode(task.getFailureCode());
            row.setFailureMessage(task.getFailureMessage());
            row.setFailureCount(task.getFailureCount());
            row.setRecoveryCount(task.getRecoveryCount());
            row.setGraphAttempt(task.getGraphAttempt());
            row.setGraphUncertainCount(task.getGraphUncertainCount());
            row.setGraphBuildId(task.getGraphBuildId());
            row.setGraphStatus(task.getGraphStatus());
            row.setGraphSourceCount(task.getGraphSourceCount());
            row.setGraphProcessedCount(task.getGraphProcessedCount());
            row.setGraphNodeCount(task.getGraphNodeCount());
            row.setGraphEdgeCount(task.getGraphEdgeCount());
            row.setGraphSkippedCount(task.getGraphSkippedCount());
            row.setGraphSkippedSources(task.getGraphSkippedSources());
            boolean graph = task.getStage() == RagIngestionStage.GRAPH;
            row.setGraphStartedTime(!graph ? null : row.getGraphStartedTime() == null ? now() : row.getGraphStartedTime());
            row.setFileContent(graph ? null : row.getFileContent());
            row.setNextRunTime(now().plusSeconds(delaySeconds));
            row.setProgressTime(now());
            row.setFinishedTime(task.getStatus() == SUCCEEDED || task.getStatus() == FAILED ? now() : null);
        });
    }

    public List<RagIngestionTask> buildingGraphs(String owner) {
        return stream(row -> dueGraph(row, owner) && row.getGraphBuildId() != null).sorted(dueFirst()).limit(20)
                .map(InMemoryIngestionTasks::read).toList();
    }

    public RagIngestionTask nextGraph(String owner) {
        if (stream(row -> open(row) && row.getGraphBuildId() != null).findAny().isPresent()) {
            return null;
        }
        return stream(row -> dueGraph(row, owner)).min(dueFirst()).map(InMemoryIngestionTasks::read).orElse(null);
    }

    public int postponeCleanup(String id, String owner) {
        return update(id, row -> row.getLeaseOwner().equals(owner) && row.getStatus() == DISMISSED,
                row -> row.setNextRunTime(now().plusMinutes(1)));
    }

    public int removeDismissed(String id, String owner) {
        RagIngestionTask row = rows.get(id);
        if (row == null || !row.getLeaseOwner().equals(owner) || row.getStatus() != DISMISSED) {
            return 0;
        }
        rows.remove(id);
        return 1;
    }

    public int release(String owner) {
        int released = 0;
        for (RagIngestionTask row : rows.values()) {
            if (row.getLeaseOwner().equals(owner) && (open(row) || row.getStatus() == DISMISSED)) {
                row.setLeaseUntil(now().minusSeconds(1));
                if (row.getStatus() == RUNNING && row.getStage() != RagIngestionStage.GRAPH) {
                    row.setStatus(QUEUED);
                }
                released++;
            }
        }
        return released;
    }

    // ---- 条件 ----

    private OffsetDateTime now() {
        return clock.now().atOffset(ZoneOffset.UTC);
    }

    private boolean mine(RagIngestionTask row) {
        return row.getTenantId().equals(tenant());
    }

    /** 真的租户插件没有租户时直接报错，不会查出所有租户的。 */
    private static String tenant() {
        String tenant = TenantContextHolder.getTenantId();
        if (tenant == null) {
            throw new IllegalStateException("tenant context required for tenant-filtered SQL");
        }
        return tenant;
    }

    private static boolean open(RagIngestionTask row) {
        RagIngestionStatus status = row.getStatus();
        return status == QUEUED || status == RUNNING || status == WAITING;
    }

    private static boolean unsettled(RagIngestionTask row) {
        return open(row) || row.getStatus() == FAILED;
    }

    private boolean available(RagIngestionTask row, String owner) {
        return row.getLeaseOwner().equals(owner) || row.getLeaseUntil().isBefore(now());
    }

    private boolean due(RagIngestionTask row) {
        return !row.getNextRunTime().isAfter(now());
    }

    private boolean dueGraph(RagIngestionTask row, String owner) {
        return row.getStage() == RagIngestionStage.GRAPH && open(row) && due(row) && available(row, owner);
    }

    private static boolean held(RagIngestionTask row, String owner) {
        return row.getLeaseOwner().equals(owner) && open(row);
    }

    private static Comparator<RagIngestionTask> newestFirst() {
        return Comparator.comparing(RagIngestionTask::getSubmittedTime).thenComparing(RagIngestionTask::getId).reversed();
    }

    private static Comparator<RagIngestionTask> dueFirst() {
        return Comparator.comparing(RagIngestionTask::getNextRunTime).thenComparing(RagIngestionTask::getId);
    }

    // ---- 读写 ----

    private Stream<RagIngestionTask> stream(Predicate<RagIngestionTask> condition) {
        return rows.values().stream().filter(condition);
    }

    private int update(RagIngestionTask task, Predicate<RagIngestionTask> condition, Consumer<RagIngestionTask> change) {
        return update(task.getId(), row -> row.getVersion().equals(task.getVersion()) && condition.test(row), change);
    }

    private int update(String id, Predicate<RagIngestionTask> condition, Consumer<RagIngestionTask> change) {
        RagIngestionTask row = rows.get(id);
        if (row == null || !condition.test(row)) {
            return 0;
        }
        RagIngestionTask changed = copy(row);
        change.accept(changed);
        store(changed);
        return 1;
    }

    private void store(RagIngestionTask row) {
        var columns = PropertyAccessorFactory.forBeanPropertyAccess(row);
        for (String column : REQUIRED) {
            if (columns.getPropertyValue(column) == null) {
                throw new DataIntegrityViolationException("null value in column " + column);
            }
        }
        rows.put(row.getId(), row);
    }

    private void takeLease(RagIngestionTask row, String owner) {
        row.setLeaseOwner(owner);
        row.setLeaseUntil(now().plus(LEASE));
    }

    private static void clearGraphCounts(RagIngestionTask row) {
        row.setGraphProcessedCount(0);
        row.setGraphNodeCount(0);
        row.setGraphEdgeCount(0);
        row.setGraphSkippedCount(0);
        row.setGraphSkippedSources(null);
    }

    /** 查询一律不带文件内容。 */
    private static RagIngestionTask read(RagIngestionTask row) {
        RagIngestionTask task = copy(row);
        task.setFileContent(null);
        return task;
    }

    private static RagIngestionTask copy(RagIngestionTask source) {
        RagIngestionTask copy = new RagIngestionTask();
        BeanUtils.copyProperties(source, copy);
        return copy;
    }
}
