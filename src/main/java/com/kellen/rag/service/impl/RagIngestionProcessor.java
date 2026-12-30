package com.kellen.rag.service.impl;

import com.kellen.rag.config.RagVectorProperties;
import com.kellen.rag.entity.RagIngestionTask;
import com.kellen.rag.entity.enums.RagIngestionStage;
import com.kellen.rag.entity.enums.RagIngestionStatus;
import com.kellen.rag.mapper.RagIngestionTaskMapper;
import com.kellen.rag.model.VectorPoint;
import com.kellen.rag.service.impl.DocumentIndexer.ActiveDocument;
import com.kellen.rag.service.impl.IndexPlan.IndexedChunk;
import com.kellen.utils.context.TenantContextHolder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 摄取任务的文档部分：解析、分批写入、校验启用，做完转到图谱阶段交给 {@link RagIngestionGraphTracker}；也负责清理放弃的任务。
 *
 * <p>每写完一批就存一次进度，所以限流、断网、重启之后都从没写的那一片接着做。存进度时核对任务还归不归本实例，不归了就停手。
 * 线程由 {@link RagIngestionWorker} 管，这里一次只做一份。</p>
 */
@Slf4j
@Component
public class RagIngestionProcessor {

    /** 没有进展就被重新领取超过这么多次，多半是这份文件把服务拖垮了，不再自动接着做。 */
    private static final int MAX_RECOVERIES = 3;

    /** 等待重试时，多久核对一次任务还在不在。 */
    private static final Duration OWNERSHIP_CHECK = Duration.ofSeconds(10);

    private final RagIngestionTaskMapper tasks;
    private final DocumentIndexer indexer;
    private final RagVectorProperties properties;
    private final IngestionInstance instance;

    public RagIngestionProcessor(RagIngestionTaskMapper tasks, DocumentIndexer indexer, RagVectorProperties properties,
                                 IngestionInstance instance) {
        this.tasks = tasks;
        this.indexer = indexer;
        this.properties = properties;
        this.instance = instance;
    }

    /**
     * 处理一份该处理或该清理的文档。
     *
     * @return false 表示现在没有要做的
     * @throws InterruptedException 正在停机；进度已经存着，重启后接着做
     */
    boolean processNext() throws InterruptedException {
        RagIngestionTask task = tasks.nextDocument(instance.id());
        if (task == null) {
            return false;
        }
        TenantContextHolder.setTenantId(task.getTenantId());
        try {
            if (task.getStatus() == RagIngestionStatus.DISMISSED) {
                cleanUp(task);
            } else if (tasks.start(task, instance.id()) == 1) {
                process(task);
            }
        } catch (IngestionTaskLostException exception) {
            log.info("Ingestion task {} was taken over, resubmitted or dismissed, stopped here", task.getId());
        } finally {
            TenantContextHolder.clear();
        }
        return true;
    }

    private void process(RagIngestionTask task) throws InterruptedException {
        if (task.getStatus() == RagIngestionStatus.RUNNING) {
            task.setRecoveryCount(task.getRecoveryCount() + 1); // 与 start 里的计数一致
        }
        task.setStatus(RagIngestionStatus.RUNNING);
        task.setWaitReason(null);
        try {
            if (task.getRecoveryCount() > MAX_RECOVERIES) {
                throw new IngestionFailedException(IngestionFailedException.INTERRUPTED, "处理这份文件时服务连续中断了 "
                        + task.getRecoveryCount() + " 次，已停止自动重试。可以点重试接着做，还不行就看服务日志");
            }
            index(task, new IngestionBackoff(instance::nanoTime));
        } catch (IngestionFailedException failure) {
            fail(task, failure);
        }
    }

    private void index(RagIngestionTask task, IngestionBackoff backoff) throws InterruptedException {
        ActiveDocument active = attempt(task, backoff, () -> indexer.findActive(task)).orElse(null);
        boolean ours = active != null && Objects.equals(active.revision(), task.getDocumentRevision());
        if (active != null && !ours) {
            reuse(task, active);
            attempt(task, backoff, () -> indexer.supersede(task)); // 上次启用后没来得及换下旧版本的，在这里补上
        } else {
            if (!ours) {
                write(task, backoff);
            }
            // 上次启用到一半就断了的，把剩下的收尾重做一遍。
            activate(task, backoff);
        }
        task.setStage(RagIngestionStage.GRAPH);
        task.setGraphStatus("QUEUED");
        task.setGraphSourceCount(task.getTotalCount());
        save(task, Duration.ZERO);
    }

    /** 同一份文件早已启用：不重新写，任务改显示文档实际的标题、编码与版本。 */
    private static void reuse(RagIngestionTask task, ActiveDocument active) {
        task.setReused(true);
        task.setDocumentTitle(active.title());
        task.setDocumentCode(active.code());
        task.setDocumentVersion(active.version());
        task.setDocumentRevision(active.revision());
        task.setTotalCount(active.chunkCount());
        task.setProcessedCount(active.chunkCount());
    }

    private void write(RagIngestionTask task, IngestionBackoff backoff) throws InterruptedException {
        IndexPlan plan = parse(task, backoff);
        Set<String> written;
        if (task.getDocumentRevision() == null) {
            DocumentIndexer.Edition edition = attempt(task, backoff, () -> indexer.begin(task, instance.now()));
            task.setDocumentCode(edition.code());
            task.setDocumentVersion(edition.version());
            task.setDocumentRevision(edition.revision());
            written = Set.of();
        } else {
            written = attempt(task, backoff, () -> indexer.written(task, plan));
        }
        task.setStage(RagIngestionStage.EMBED);
        task.setTotalCount(plan.size());
        task.setProcessedCount(written.size());
        save(task, Duration.ZERO);
        for (List<IndexedChunk> batch : plan.missing(written, Math.clamp(properties.getEmbeddingBatchSize(), 1, 10))) {
            List<VectorPoint> points = attempt(task, backoff, () -> indexer.embed(task, plan, batch));
            requireOwned(task);
            attempt(task, backoff, () -> indexer.stage(points));
            task.setProcessedCount(task.getProcessedCount() + batch.size());
            task.setRecoveryCount(0);
            save(task, Duration.ZERO);
        }
    }

    private IndexPlan parse(RagIngestionTask task, IngestionBackoff backoff) throws InterruptedException {
        RagIngestionTask stored = tasks.content(task, instance.id());
        if (stored == null) {
            throw new IngestionTaskLostException();
        }
        return attempt(task, backoff, () -> indexer.plan(task, stored.getFileContent()));
    }

    private void activate(RagIngestionTask task, IngestionBackoff backoff) throws InterruptedException {
        task.setStage(RagIngestionStage.ACTIVATE);
        save(task, Duration.ZERO);
        if (attempt(task, backoff, () -> indexer.activate(task))) {
            return;
        }
        attempt(task, backoff, () -> indexer.discard(task)); // 写坏的清掉，下次从头写
        task.setProcessedCount(0);
        throw new IngestionFailedException(IngestionFailedException.VERIFICATION_FAILED,
                "写入后读回核对没有通过，所以没有启用。点重试会重新写一遍");
    }

    /** 做一步；对方限流或暂时不可用就等一会儿再做，等待规则见 {@link IngestionBackoff}。 */
    private <T> T attempt(RagIngestionTask task, IngestionBackoff backoff, Supplier<T> step) throws InterruptedException {
        while (true) {
            IngestionBackoff.Wait wait;
            try {
                T result = step.get();
                backoff.succeeded();
                return result;
            } catch (RuntimeException failure) {
                if (Thread.interrupted()) {
                    throw new InterruptedException(); // 停机打断的，不算对方的错
                }
                wait = backoff.after(failure);
                log.warn("Ingestion task {} waits {}s at stage {}, reason {}", task.getId(), wait.delay().toSeconds(),
                        task.getStage(), wait.reason());
            }
            waitFor(task, wait);
        }
    }

    private void attempt(RagIngestionTask task, IngestionBackoff backoff, Runnable step) throws InterruptedException {
        attempt(task, backoff, () -> {
            step.run();
            return null;
        });
    }

    private void waitFor(RagIngestionTask task, IngestionBackoff.Wait wait) throws InterruptedException {
        task.setStatus(RagIngestionStatus.WAITING);
        task.setWaitReason(wait.reason());
        save(task, wait.delay());
        long deadline = instance.nanoTime() + wait.delay().toNanos();
        for (long left = wait.delay().toNanos(); left > 0; left = deadline - instance.nanoTime()) {
            instance.await(Duration.ofNanos(Math.min(left, OWNERSHIP_CHECK.toNanos())));
            requireOwned(task); // 放弃或重新提交会叫醒这里，马上停手
        }
        task.setStatus(RagIngestionStatus.RUNNING);
        task.setWaitReason(null);
        save(task, Duration.ZERO);
    }

    private void fail(RagIngestionTask task, IngestionFailedException failure) {
        if (IngestionFailedException.FILE_REJECTED.equals(failure.code())) {
            // 异常说明里可能有工作表名、公式这些文件里的内容，日志只留类型和出处
            Throwable cause = NestedExceptionUtils.getMostSpecificCause(failure);
            log.warn("Ingestion task {} was refused at stage {}, {} at {}", task.getId(), task.getStage(),
                    cause.getClass().getName(), Arrays.stream(cause.getStackTrace()).limit(3).toList());
        } else {
            log.warn("Ingestion task {} failed at stage {}, code {}", task.getId(), task.getStage(), failure.code(),
                    failure.getCause());
        }
        task.setStatus(RagIngestionStatus.FAILED);
        task.setFailureCode(failure.code());
        task.setFailureMessage(failure.getMessage());
        save(task, Duration.ZERO);
    }

    /** 清理放弃的任务，再删这一行；没清成过一分钟再来，不挡着别的文档。 */
    private void cleanUp(RagIngestionTask task) {
        if (tasks.lease(task, instance.id()) == 0) {
            return;
        }
        try {
            indexer.abandon(task);
        } catch (RuntimeException failure) {
            log.warn("Staged chunks of dismissed ingestion task {} are not cleaned yet, error {}", task.getId(),
                    failure.getClass().getSimpleName());
            tasks.postponeCleanup(task.getId(), instance.id());
            return;
        }
        tasks.removeDismissed(task.getId(), instance.id());
    }

    private void save(RagIngestionTask task, Duration delay) {
        if (tasks.save(task, instance.id(), delay.toSeconds()) == 0) {
            throw new IngestionTaskLostException();
        }
    }

    private void requireOwned(RagIngestionTask task) {
        if (tasks.owned(task, instance.id()) == 0) {
            throw new IngestionTaskLostException();
        }
    }
}
