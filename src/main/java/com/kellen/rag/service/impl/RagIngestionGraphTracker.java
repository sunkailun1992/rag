package com.kellen.rag.service.impl;

import com.kellen.rag.entity.RagIngestionTask;
import com.kellen.rag.entity.enums.RagIngestionStatus;
import com.kellen.rag.entity.enums.RagIngestionWaitReason;
import com.kellen.rag.entity.vo.GraphBuildVO;
import com.kellen.rag.exception.ExternalServiceException;
import com.kellen.rag.exception.GraphSubmissionConflictException;
import com.kellen.rag.mapper.RagIngestionTaskMapper;
import com.kellen.rag.service.RagKnowledgeGraphService;
import com.kellen.utils.context.TenantContextHolder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.Set;
import java.util.function.Consumer;

/**
 * 摄取任务的图谱部分。图谱由引擎去建，这里定时看进度，没建成的隔一会儿重新提交。
 *
 * <p>文档到了这一步已经能检索，图谱建不成也不影响它。引擎抽过的切片有缓存，重新提交只补没抽成的。引擎一次只建一份，排在它队列里的
 * 也在耗构建总时限，所以一份建完才交下一份。每个提交键只用一次：没收到响应就拿同一个键再交，不会重复建；建失败了才换下一个键。</p>
 */
@Slf4j
@Component
public class RagIngestionGraphTracker {

    /** 自动重试最多到进入图谱阶段后这么久。 */
    private static final Duration PATIENCE = Duration.ofHours(24);

    /** 引擎连不上或正忙时，隔这么久再问。 */
    private static final Duration ASK_AGAIN = Duration.ofSeconds(30);

    private static final int FIRST_RETRY_SECONDS = 30;
    private static final int LONGEST_RETRY_SECONDS = 600;

    /** 说不准是不是暂时的失败，最多自动建几次。 */
    private static final int MAX_UNCERTAIN_BUILDS = 3;

    /** 一轮里最多跳过几个用过的提交键；还没找到没用过的，下一轮接着找。 */
    private static final int MAX_USED_KEYS = 20;

    /** 引擎、模型或图库暂时不行，或者让给了整库同步，过一会儿多半就好。 */
    private static final Set<String> TEMPORARY = Set.of("GRAPH_MODEL_TIMEOUT", "GRAPH_MODEL_NETWORK",
            "GRAPH_MODEL_RATE_LIMITED", "GRAPH_MODEL_UNAVAILABLE", "GRAPH_BUILD_TIMEOUT", "GRAPH_SOURCE_CHANGED",
            "GRAPH_QUEUE_FULL", "GRAPH_REQUEST_TIMEOUT", "GRAPH_STORE_UNAVAILABLE", "GRAPH_WORKER_RESTARTED",
            "GRAPH_WORKER_UNAVAILABLE", "GRAPH_WORKER_LEASE_LOST", "GRAPH_WORKER_STOPPED", "GRAPH_WORKER_ALREADY_RUNNING",
            "GRAPH_BUILD_IN_PROGRESS", "GRAPH_PUBLICATION_SUPERSEDED");

    /** 排队满了，或者整库同步正在建这份文档，等它空出来。 */
    private static final Set<String> BUSY = Set.of("GRAPH_QUEUE_FULL", "GRAPH_BUILD_IN_PROGRESS");

    /** 内容抽不出来：太多行不合格。 */
    private static final Set<String> EXTRACTION = Set.of("GRAPH_EXTRACTION_INVALID", "GRAPH_EXTRACTION_UNGROUNDED",
            "GRAPH_EXTRACTION_LIMIT");

    /** 超过图谱一次能处理的量。 */
    private static final Set<String> TOO_LARGE = Set.of("GRAPH_CONTENT_LIMIT", "GRAPH_SCOPE_LIMIT",
            "GRAPH_REQUEST_TOO_LARGE", "GRAPH_RESPONSE_TOO_LARGE");

    /** 模型不接受请求，要人去看配置或密钥。 */
    private static final Set<String> MODEL_REJECTED = Set.of("GRAPH_MODEL_AUTH_FAILED", "GRAPH_MODEL_REQUEST_REJECTED",
            "GRAPH_MODEL_RESPONSE_TOO_LARGE");

    private final RagIngestionTaskMapper tasks;
    private final RagKnowledgeGraphService graphs;
    private final IngestionInstance instance;
    private final ObjectMapper mapper;

    public RagIngestionGraphTracker(RagIngestionTaskMapper tasks, RagKnowledgeGraphService graphs,
                                    IngestionInstance instance, ObjectMapper mapper) {
        this.tasks = tasks;
        this.graphs = graphs;
        this.instance = instance;
        this.mapper = mapper;
    }

    /** 看一轮：先问在建的到哪了，引擎手里没有了再交下一份。 */
    void track() {
        for (RagIngestionTask task : tasks.buildingGraphs(instance.id())) {
            step(task, this::poll);
        }
        RagIngestionTask next = tasks.nextGraph(instance.id());
        if (next != null) {
            step(next, this::submit);
        }
    }

    private void step(RagIngestionTask task, Consumer<RagIngestionTask> action) {
        if (tasks.lease(task, instance.id()) == 0) {
            return;
        }
        TenantContextHolder.setTenantId(task.getTenantId());
        try {
            action.accept(task);
        } finally {
            TenantContextHolder.clear();
        }
    }

    private void poll(RagIngestionTask task) {
        GraphBuildVO build;
        try {
            build = graphs.build(task.getGraphBuildId(), task.getKnowledgeBase());
        } catch (RuntimeException failure) {
            unanswered(task, failure);
            return;
        }
        apply(task, build);
    }

    private void submit(RagIngestionTask task) {
        GraphBuildVO build;
        try {
            build = submitWithFreshKey(task);
        } catch (RuntimeException failure) {
            unanswered(task, failure);
            return;
        }
        if (build == null) {
            // 处理期间文档被停用或被新版本换下，没有内容可建。
            task.setGraphStatus("CANCELLED");
            succeed(task);
            return;
        }
        apply(task, build);
    }

    /** 用过的键，引擎原样还回上次的结果；上次没建成的就换下一个键，直到真的排上队。 */
    private GraphBuildVO submitWithFreshKey(RagIngestionTask task) {
        for (int used = 0; used < MAX_USED_KEYS; used++) {
            try {
                GraphBuildVO build = graphs.buildDocument(task.getDocumentId(), task.getGraphAttempt());
                if (build == null || !Set.of("FAILED", "CANCELLED").contains(build.status())) {
                    return build;
                }
            } catch (GraphSubmissionConflictException conflict) {
                log.info("Graph submission key {} of ingestion task {} belongs to other sources", task.getGraphAttempt(),
                        task.getId());
            }
            task.setGraphAttempt(task.getGraphAttempt() + 1);
        }
        throw new IllegalStateException("连续 " + MAX_USED_KEYS + " 个图谱提交键都已用过");
    }

    private void apply(RagIngestionTask task, GraphBuildVO build) {
        task.setGraphBuildId(build.buildId());
        task.setGraphStatus(build.status());
        task.setGraphNodeCount(build.nodeCount());
        task.setGraphEdgeCount(build.edgeCount());
        if (build.sourceCount() > 0) {
            task.setGraphSourceCount(build.sourceCount());
            task.setGraphProcessedCount(build.processedSourceCount());
            task.setGraphSkippedCount(build.skippedSourceCount());
            task.setGraphSkippedSources(mapper.writeValueAsString(build.skippedSources()));
        }
        switch (build.status()) {
            case "SUCCEEDED" -> {
                task.setGraphProcessedCount(task.getGraphSourceCount()); // 引擎升级前建好的没带切片数
                succeed(task);
            }
            case "FAILED" -> buildFailed(task, build.errorCode() == null ? "GRAPH_BUILD_FAILED" : build.errorCode());
            case "CANCELLED" -> {
                // 引擎停机、文档停用都会取消。马上再交一次就分得清：文档停用了的没有内容可建，到此为止。
                useNextKey(task);
                task.setGraphStatus("QUEUED"); // CANCELLED 只留给确实不用建的，查任务时据此说文档检索不到了
                working(task);
            }
            default -> working(task);
        }
    }

    /** 没问到结果：引擎不可用、正忙，或者明确拒收。只有拒收才算这一次没建成。 */
    private void unanswered(RagIngestionTask task, RuntimeException failure) {
        if (Thread.currentThread().isInterrupted()) {
            return; // 停机打断的，状态原样留着，重启后接着看
        }
        ExternalServiceException external = failure instanceof ExternalServiceException known ? known : null;
        Integer status = external == null ? null : external.getStatusCode();
        String code = external == null ? null : external.getErrorCode();
        if ("GRAPH_NOT_CONFIGURED".equals(code)) {
            task.setGraphStatus(null); // 这套环境没有配图谱，到启用文档为止就算完成
            succeed(task);
            return;
        }
        boolean forgotten = "GRAPH_BUILD_NOT_FOUND".equals(code);
        if (!forgotten && refused(status, code)) {
            buildFailed(task, code);
            return;
        }
        RagIngestionWaitReason reason = code != null && BUSY.contains(code) ? RagIngestionWaitReason.GRAPH_BUSY
                : RagIngestionWaitReason.UPSTREAM_UNAVAILABLE;
        if (task.getWaitReason() != reason) { // 每 30 秒问一次，同一段等待只记一条
            log.warn("Graph step of ingestion task {} got no result, HTTP {}, code {}", task.getId(), status, code,
                    external == null ? failure : null);
        }
        if (forgotten) {
            task.setGraphBuildId(null); // 图库里没有这次构建了，重新提交
        }
        if (expired(task)) {
            fail(task, IngestionFailedException.UPSTREAM_UNAVAILABLE, "图谱服务 24 小时里一直没有正常响应");
        } else {
            waitFor(task, reason, ASK_AGAIN);
        }
    }

    /** 引擎看过这份内容、明确不收，再问也一样。没权限、超时、限流和它自己出错都不算。 */
    private static boolean refused(Integer status, String code) {
        if (code == null || TEMPORARY.contains(code)) {
            return false;
        }
        return hopeless(code)
                || status != null && status >= 400 && status < 500 && !Set.of(401, 403, 408, 429).contains(status);
    }

    /** 同样的内容再建也不会成。 */
    private static boolean hopeless(String code) {
        return EXTRACTION.contains(code) || TOO_LARGE.contains(code) || MODEL_REJECTED.contains(code);
    }

    private void buildFailed(RagIngestionTask task, String code) {
        useNextKey(task);
        task.setFailureCount(task.getFailureCount() + 1);
        boolean temporary = TEMPORARY.contains(code);
        if (!temporary) {
            task.setGraphUncertainCount(task.getGraphUncertainCount() + 1); // 暂时的失败再多，也不占说不准的那三次
        }
        if (expired(task) || hopeless(code) || task.getGraphUncertainCount() >= MAX_UNCERTAIN_BUILDS) {
            fail(task, code, reason(code, temporary));
            return;
        }
        long seconds = Math.min(LONGEST_RETRY_SECONDS,
                (long) FIRST_RETRY_SECONDS << Math.min(task.getFailureCount() - 1, 10));
        log.warn("Graph build of ingestion task {} failed, code {}, resubmitting in {}s", task.getId(), code, seconds);
        waitFor(task, RagIngestionWaitReason.GRAPH_RETRY, Duration.ofSeconds(seconds));
    }

    private static String reason(String code, boolean temporary) {
        if (EXTRACTION.contains(code)) {
            return "抽不出合格关系的行太多";
        }
        if (TOO_LARGE.contains(code)) {
            return "内容超过图谱一次能处理的量";
        }
        if (MODEL_REJECTED.contains(code)) {
            return "抽取用的模型不接受请求，请检查它的密钥与配置";
        }
        return temporary ? "24 小时里一直没有建成（" + code + "）" : "构建出错（" + code + "）";
    }

    private static void useNextKey(RagIngestionTask task) {
        task.setGraphBuildId(null);
        task.setGraphAttempt(task.getGraphAttempt() + 1);
    }

    private boolean expired(RagIngestionTask task) {
        return task.getGraphStartedTime() != null
                && Duration.between(task.getGraphStartedTime().toInstant(), instance.now()).compareTo(PATIENCE) > 0;
    }

    private void working(RagIngestionTask task) {
        task.setStatus(RagIngestionStatus.RUNNING);
        task.setWaitReason(null);
        save(task, Duration.ZERO);
    }

    private void waitFor(RagIngestionTask task, RagIngestionWaitReason reason, Duration delay) {
        task.setStatus(RagIngestionStatus.WAITING);
        task.setWaitReason(reason);
        save(task, delay);
    }

    private void succeed(RagIngestionTask task) {
        task.setStatus(RagIngestionStatus.SUCCEEDED);
        task.setWaitReason(null);
        save(task, Duration.ZERO);
    }

    private void fail(RagIngestionTask task, String code, String reason) {
        log.warn("Graph of ingestion task {} is not built, code {}", task.getId(), code);
        task.setStatus(RagIngestionStatus.FAILED);
        task.setWaitReason(null);
        task.setGraphStatus("FAILED");
        task.setFailureCode(code);
        task.setFailureMessage("图谱没有生成：" + reason + "。文档照常可以检索，需要图谱时点重试");
        save(task, Duration.ZERO);
    }

    /** 每一步只在最后存一次；存不进去说明任务已被接手、重新提交或放弃，这一步就作废。 */
    private void save(RagIngestionTask task, Duration delay) {
        if (tasks.save(task, instance.id(), delay.toSeconds()) == 0) {
            log.info("Ingestion task {} was taken over, resubmitted or dismissed, this step is dropped", task.getId());
        }
    }
}
