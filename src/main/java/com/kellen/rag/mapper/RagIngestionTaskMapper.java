package com.kellen.rag.mapper;

import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.kellen.rag.entity.RagIngestionTask;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * 文档摄取任务的读写。
 *
 * <p>页面用的几条由租户插件加租户条件；后台用的跨租户，按任务 ID 加归属实例限定。用户重新提交一次，{@code version} 就加一；后台每次写都带
 * “还归本实例、版本没变、还没了结”的条件，影响 0 行就是任务已被接手、重新提交或放弃，调用方必须停手，不能拿手里的旧状态盖回去。
 * 时刻一律取数据库时钟。</p>
 */
public interface RagIngestionTaskMapper extends BaseMapper<RagIngestionTask> {

    /** 除文件内容以外、处理与展示要用的列。 */
    String COLUMNS = "id, tenant_id, version, knowledge_base, source_name, document_title, document_code, file_sha256,"
            + " file_size, document_id, document_version, document_revision, reused, status, stage, processed_count,"
            + " total_count, wait_reason, failure_code, failure_message, failure_count, recovery_count, lease_owner,"
            + " lease_until, next_run_time, submitted_time, progress_time, finished_time, graph_attempt,"
            + " graph_uncertain_count, graph_build_id, graph_status, graph_source_count, graph_processed_count,"
            + " graph_node_count, graph_edge_count, graph_skipped_count, graph_skipped_sources, graph_started_time";

    String SELECT = "SELECT " + COLUMNS + " FROM rag_ingestion_task ";

    /** 还没了结的状态。 */
    String OPEN = "status IN ('QUEUED', 'RUNNING', 'WAITING')";

    /** 归本实例，或上一个实例已经两分钟没续。 */
    String AVAILABLE = "(lease_owner = #{owner} OR lease_until < CURRENT_TIMESTAMP)";

    String TAKE_LEASE = "lease_owner = #{owner}, lease_until = CURRENT_TIMESTAMP + INTERVAL '2 minutes'";

    /** 有实例正拿着。 */
    String HELD = OPEN + " AND lease_until >= CURRENT_TIMESTAMP";

    /** 到点了、该由本实例看的图谱。 */
    String DUE_GRAPH = "WHERE stage = 'GRAPH' AND " + OPEN + " AND next_run_time <= CURRENT_TIMESTAMP AND " + AVAILABLE;

    // ---- 页面用 ----

    /**
     * 还要列给用户看的任务，新的在前：处理中的、失败的，以及做完了但图谱缺行、还没收起的。
     *
     * @param knowledgeBase 为空时不限知识库
     */
    @Select(SELECT + "WHERE knowledge_base = COALESCE(#{knowledgeBase,jdbcType=VARCHAR}, knowledge_base)"
            + " AND (status IN ('QUEUED', 'RUNNING', 'WAITING', 'FAILED') OR status = 'SUCCEEDED' AND graph_skipped_count > 0)"
            + " ORDER BY submitted_time DESC, id DESC LIMIT 200")
    List<RagIngestionTask> unfinished(@Param("knowledgeBase") String knowledgeBase);

    /** 同一份文件最近的一条，含已完成的。 */
    @Select(SELECT + "WHERE knowledge_base = #{knowledgeBase} AND file_sha256 = #{fileSha256} AND status <> 'DISMISSED'"
            + " ORDER BY submitted_time DESC, id DESC LIMIT 1")
    RagIngestionTask latest(@Param("knowledgeBase") String knowledgeBase, @Param("fileSha256") String fileSha256);

    @Select(SELECT + "WHERE id = #{id} AND status <> 'DISMISSED'")
    RagIngestionTask find(@Param("id") String id);

    /**
     * 重新排队；进度、版次、标题与图谱状态按传入的值，图谱重新计时。
     *
     * <p>有实例正拿着的，还归它：它会发现版本变了，停手后从头领取。换别的实例做，两边会互相清掉对方写的切片。</p>
     *
     * @param task    要改成的样子，{@code version} 是读到时的版本
     * @param owner   本实例；没有实例拿着时归它
     * @param content 重新上传的文件内容；只是重试时为空，沿用存着的
     * @return 0 表示任务在这期间变了，要重新读
     */
    @Update("UPDATE rag_ingestion_task SET version = version + 1, status = 'QUEUED', stage = #{task.stage},"
            + " source_name = #{task.sourceName}, document_title = #{task.documentTitle}, document_code = #{task.documentCode},"
            + " document_version = #{task.documentVersion}, document_revision = #{task.documentRevision},"
            + " reused = #{task.reused}, processed_count = #{task.processedCount}, total_count = #{task.totalCount},"
            + " file_content = COALESCE(#{content,jdbcType=BINARY}, file_content), wait_reason = NULL,"
            + " failure_code = NULL, failure_message = NULL, failure_count = 0, recovery_count = 0,"
            + " graph_uncertain_count = 0,"
            + " lease_owner = CASE WHEN " + HELD + " THEN lease_owner ELSE #{owner} END,"
            + " lease_until = CASE WHEN " + HELD + " THEN lease_until ELSE CURRENT_TIMESTAMP + INTERVAL '2 minutes' END,"
            + " next_run_time = CURRENT_TIMESTAMP, submitted_time = CURRENT_TIMESTAMP, progress_time = CURRENT_TIMESTAMP,"
            + " finished_time = NULL, graph_build_id = NULL, graph_status = #{task.graphStatus},"
            + " graph_source_count = #{task.graphSourceCount}, graph_processed_count = 0, graph_node_count = 0,"
            + " graph_edge_count = 0, graph_skipped_count = 0, graph_skipped_sources = NULL, graph_started_time = NULL,"
            + " update_time = CURRENT_TIMESTAMP WHERE id = #{task.id} AND version = #{task.version}"
            + " AND status IN ('QUEUED', 'RUNNING', 'WAITING', 'FAILED')")
    int requeue(@Param("task") RagIngestionTask task, @Param("owner") String owner, @Param("content") byte[] content);

    /** 放弃：页面立刻看不到，暂存切片由后台清掉后删行。 */
    @Update("UPDATE rag_ingestion_task SET status = 'DISMISSED', stage = 'CLEANUP', next_run_time = CURRENT_TIMESTAMP,"
            + " update_time = CURRENT_TIMESTAMP WHERE id = #{id} AND status <> 'DISMISSED'")
    int dismiss(@Param("id") String id);

    // ---- 后台用 ----

    /** 下一份该处理或该清理的文档。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select(SELECT + "WHERE stage <> 'GRAPH' AND status IN ('QUEUED', 'RUNNING', 'WAITING', 'DISMISSED')"
            + " AND next_run_time <= CURRENT_TIMESTAMP AND " + AVAILABLE + " ORDER BY next_run_time, id LIMIT 1")
    RagIngestionTask nextDocument(@Param("owner") String owner);

    /** 领走一份文档。上次停在“处理中”说明没有正常收尾，记一次中断。 */
    @InterceptorIgnore(tenantLine = "true")
    @Update("UPDATE rag_ingestion_task SET " + TAKE_LEASE + ", recovery_count = recovery_count"
            + " + CASE WHEN status = 'RUNNING' THEN 1 ELSE 0 END, status = 'RUNNING', wait_reason = NULL,"
            + " update_time = CURRENT_TIMESTAMP WHERE id = #{task.id} AND version = #{task.version} AND " + OPEN
            + " AND " + AVAILABLE)
    int start(@Param("task") RagIngestionTask task, @Param("owner") String owner);

    /** 只取得归属，不改状态；清理与图谱阶段用。 */
    @InterceptorIgnore(tenantLine = "true")
    @Update("UPDATE rag_ingestion_task SET " + TAKE_LEASE + " WHERE id = #{task.id} AND version = #{task.version}"
            + " AND status IN ('QUEUED', 'RUNNING', 'WAITING', 'DISMISSED') AND " + AVAILABLE)
    int lease(@Param("task") RagIngestionTask task, @Param("owner") String owner);

    /** 任务是不是还归本实例、没被重新提交或放弃。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select("SELECT COUNT(*) FROM rag_ingestion_task WHERE id = #{task.id} AND version = #{task.version}"
            + " AND lease_owner = #{owner} AND " + OPEN)
    int owned(@Param("task") RagIngestionTask task, @Param("owner") String owner);

    /** 只取文件内容（MyBatis 不支持直接返回字节数组，借实体带回）；任务不归本实例了就查不到。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select("SELECT id, file_content FROM rag_ingestion_task WHERE id = #{task.id} AND version = #{task.version}"
            + " AND lease_owner = #{owner} AND " + OPEN)
    RagIngestionTask content(@Param("task") RagIngestionTask task, @Param("owner") String owner);

    /**
     * 保存处理状态；只有归属实例写，所以整份覆盖。走到图谱阶段文件内容就用不着了，一并清空。
     *
     * @param task         当前状态
     * @param owner        本实例
     * @param delaySeconds 多少秒之后再处理，0 表示马上
     * @return 0 表示任务已被接手、重新提交或放弃
     */
    @InterceptorIgnore(tenantLine = "true")
    @Update("UPDATE rag_ingestion_task SET status = #{task.status}, stage = #{task.stage},"
            + " document_title = #{task.documentTitle}, document_code = #{task.documentCode},"
            + " document_version = #{task.documentVersion}, document_revision = #{task.documentRevision}, reused = #{task.reused},"
            + " processed_count = #{task.processedCount}, total_count = #{task.totalCount}, wait_reason = #{task.waitReason},"
            + " failure_code = #{task.failureCode}, failure_message = #{task.failureMessage}, failure_count = #{task.failureCount},"
            + " recovery_count = #{task.recoveryCount}, graph_attempt = #{task.graphAttempt},"
            + " graph_uncertain_count = #{task.graphUncertainCount},"
            + " graph_build_id = #{task.graphBuildId}, graph_status = #{task.graphStatus},"
            + " graph_source_count = #{task.graphSourceCount}, graph_processed_count = #{task.graphProcessedCount},"
            + " graph_node_count = #{task.graphNodeCount}, graph_edge_count = #{task.graphEdgeCount},"
            + " graph_skipped_count = #{task.graphSkippedCount}, graph_skipped_sources = #{task.graphSkippedSources},"
            + " graph_started_time = CASE WHEN #{task.stage} = 'GRAPH' THEN COALESCE(graph_started_time, CURRENT_TIMESTAMP) ELSE NULL END,"
            + " file_content = CASE WHEN #{task.stage} = 'GRAPH' THEN NULL ELSE file_content END,"
            + " next_run_time = CURRENT_TIMESTAMP + #{delaySeconds} * INTERVAL '1 second', progress_time = CURRENT_TIMESTAMP,"
            + " finished_time = CASE WHEN #{task.status} IN ('SUCCEEDED', 'FAILED') THEN CURRENT_TIMESTAMP ELSE NULL END,"
            + " update_time = CURRENT_TIMESTAMP WHERE id = #{task.id} AND version = #{task.version}"
            + " AND lease_owner = #{owner} AND " + OPEN)
    int save(@Param("task") RagIngestionTask task, @Param("owner") String owner, @Param("delaySeconds") long delaySeconds);

    /** 已经交给引擎、该看进度的图谱。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select(SELECT + DUE_GRAPH + " AND graph_build_id IS NOT NULL ORDER BY next_run_time, id LIMIT 20")
    List<RagIngestionTask> buildingGraphs(@Param("owner") String owner);

    /** 下一份该交给引擎的图谱；引擎手里还有没建完的就先不给。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select(SELECT + DUE_GRAPH + " AND NOT EXISTS (SELECT 1 FROM rag_ingestion_task building"
            + " WHERE building.graph_build_id IS NOT NULL AND building.status IN ('QUEUED', 'RUNNING', 'WAITING'))"
            + " ORDER BY next_run_time, id LIMIT 1")
    RagIngestionTask nextGraph(@Param("owner") String owner);

    /** 清理没做成，过一会儿再来。 */
    @InterceptorIgnore(tenantLine = "true")
    @Update("UPDATE rag_ingestion_task SET next_run_time = CURRENT_TIMESTAMP + INTERVAL '1 minute'"
            + " WHERE id = #{id} AND lease_owner = #{owner} AND status = 'DISMISSED'")
    int postponeCleanup(@Param("id") String id, @Param("owner") String owner);

    @InterceptorIgnore(tenantLine = "true")
    @Delete("DELETE FROM rag_ingestion_task WHERE id = #{id} AND lease_owner = #{owner} AND status = 'DISMISSED'")
    int removeDismissed(@Param("id") String id, @Param("owner") String owner);

    /** 续上本实例手里的全部任务。 */
    @InterceptorIgnore(tenantLine = "true")
    @Update("UPDATE rag_ingestion_task SET lease_until = CURRENT_TIMESTAMP + INTERVAL '2 minutes'"
            + " WHERE lease_owner = #{owner} AND status IN ('QUEUED', 'RUNNING', 'WAITING', 'DISMISSED')")
    int renew(@Param("owner") String owner);

    /** 停机时交还：别的实例或重启后的自己马上能接着做，不算中断。图谱阶段的状态原样留着。 */
    @InterceptorIgnore(tenantLine = "true")
    @Update("UPDATE rag_ingestion_task SET lease_until = CURRENT_TIMESTAMP - INTERVAL '1 second',"
            + " status = CASE WHEN status = 'RUNNING' AND stage <> 'GRAPH' THEN 'QUEUED' ELSE status END"
            + " WHERE lease_owner = #{owner} AND status IN ('QUEUED', 'RUNNING', 'WAITING', 'DISMISSED')")
    int release(@Param("owner") String owner);

    /** 失败满 7 天没人管的，按放弃处理。 */
    @InterceptorIgnore(tenantLine = "true")
    @Update("UPDATE rag_ingestion_task SET status = 'DISMISSED', stage = 'CLEANUP', next_run_time = CURRENT_TIMESTAMP,"
            + " update_time = CURRENT_TIMESTAMP WHERE status = 'FAILED' AND finished_time < CURRENT_TIMESTAMP - INTERVAL '7 days'")
    int dismissStaleFailures();

    /** 完成满 30 天的记录不再留。 */
    @InterceptorIgnore(tenantLine = "true")
    @Delete("DELETE FROM rag_ingestion_task WHERE status = 'SUCCEEDED' AND finished_time < CURRENT_TIMESTAMP - INTERVAL '30 days'")
    int purgeFinished();
}
