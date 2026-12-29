package com.kellen.rag.mapper;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import com.baomidou.mybatisplus.spring.MybatisSqlSessionFactoryBean;
import com.kellen.config.mybatis.MyBatisPlusConfig;
import com.kellen.config.mybatis.MyMetaObjectHandler;
import com.kellen.config.mybatis.MybatisPlusSecurityProperties;
import com.kellen.datapermission.DataPermissionProperties;
import com.kellen.rag.entity.RagIngestionTask;
import com.kellen.rag.entity.enums.RagIngestionStage;
import com.kellen.rag.entity.enums.RagIngestionStatus;
import com.kellen.rag.entity.enums.RagIngestionWaitReason;
import com.kellen.security.config.TenantProperties;
import com.kellen.test.containers.PostgresqlSchemaFixture;
import com.kellen.test.containers.SharedPostgres;
import com.kellen.test.containers.SharedPostgres.PostgresConnection;
import com.kellen.utils.context.TenantContextHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.util.List;
import java.util.Properties;

import static com.kellen.rag.entity.enums.RagIngestionStatus.DISMISSED;
import static com.kellen.rag.entity.enums.RagIngestionStatus.FAILED;
import static com.kellen.rag.entity.enums.RagIngestionStatus.QUEUED;
import static com.kellen.rag.entity.enums.RagIngestionStatus.RUNNING;
import static com.kellen.rag.entity.enums.RagIngestionStatus.SUCCEEDED;
import static com.kellen.rag.entity.enums.RagIngestionStatus.WAITING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 任务表的语句在真实 PostgreSQL 和真实的租户插件上跑一遍：缺省值、唯一约束、归属与版本条件、租户隔离、清理期限。
 * 处理流程的用例用的是内存版任务表，它的行为以这里为准。
 */
@Testcontainers(disabledWithoutDocker = true)
class RagIngestionTaskMapperIT extends PostgresqlSchemaFixture {

    private static final String TENANT = "100";

    private RagIngestionTaskMapper tasks;

    @BeforeEach
    void wireMapper() throws Exception {
        assertThat(migrate(null).success).isTrue();
        Properties connection = new Properties();
        connection.setProperty("currentSchema", schema + ",public");
        PostgresConnection postgres = SharedPostgres.shared();
        DriverManagerDataSource dataSource = new DriverManagerDataSource(postgres.jdbcUrl(), postgres.username(), postgres.password());
        dataSource.setConnectionProperties(connection);
        TenantProperties tenant = new TenantProperties();
        tenant.setEnabled(true);
        tenant.setIgnoreWithoutTenant(false);
        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        GlobalConfig global = new GlobalConfig().setDbConfig(new GlobalConfig.DbConfig()).setMetaObjectHandler(new MyMetaObjectHandler(tenant));
        GlobalConfigUtils.setGlobalConfig(configuration, global);
        configuration.addMapper(RagIngestionTaskMapper.class);
        MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setConfiguration(configuration);
        factory.setGlobalConfig(global);
        DataPermissionProperties dataPermission = new DataPermissionProperties();
        dataPermission.setEnabled(true); // 与共享配置一致：没列规则的表不加条件，但每条语句都会先被解析再拼回去
        factory.setPlugins(new MyBatisPlusConfig(tenant, dataPermission, new MybatisPlusSecurityProperties()).mybatisPlusInterceptor());
        tasks = new SqlSessionTemplate(factory.getObject()).getMapper(RagIngestionTaskMapper.class);
    }

    @AfterEach
    void clearTenant() {
        TenantContextHolder.clear();
    }

    @Test
    void aNewTaskIsQueuedForItsInstanceAndNeverCarriesTheFile() {
        RagIngestionTask task = insert(TENANT, "kb", "a", "me");

        assertThat(List.of(task.getKnowledgeBase(), task.getSourceName(), task.getDocumentTitle(), task.getDocumentCode(),
                task.getFileSha256(), task.getDocumentId(), task.getLeaseOwner()))
                .containsExactly("kb", "量表.xlsx", "指南", "guide", "a".repeat(64), "doc-a", "me");
        assertThat(task.getFileSize()).isEqualTo(3L);
        assertThat(task.getStatus()).isEqualTo(QUEUED);
        assertThat(task.getStage()).isEqualTo(RagIngestionStage.PARSE);
        assertThat(task.getVersion()).isEqualTo(1);
        assertThat(task.getTenantId()).isEqualTo(TENANT);
        assertThat(task.getReused()).isFalse();
        assertThat(task.getProcessedCount()).isZero();
        assertThat(task.getGraphAttempt()).isZero();
        assertThat(task.getGraphUncertainCount()).isZero();
        assertThat(Duration.between(task.getSubmittedTime(), task.getLeaseUntil())).isEqualTo(Duration.ofMinutes(2));
        assertThat(task.getFileContent()).isNull();
        assertThat(tasks.content(task, "me").getFileContent()).containsExactly(1, 2, 3);
        assertThat(tasks.content(task, "other")).isNull();
    }

    @Test
    void aFileHasOneOpenTaskPerTenantAndBase() throws Exception {
        RagIngestionTask task = insert(TENANT, "kb", "a", "me");
        RagIngestionTask elsewhere = insert(TENANT, "kb2", "a", "me");
        insert("200", "kb", "a", "me");
        for (RagIngestionStatus unsettled : List.of(QUEUED, RUNNING, WAITING, FAILED)) {
            setStatus(task, unsettled);
            assertThatThrownBy(() -> insert(TENANT, "kb", "a", "me")).as("%s", unsettled).isInstanceOf(DuplicateKeyException.class);
            assertThat(ids(tasks.unfinished("kb"))).as("%s", unsettled).containsExactly(task.getId());
        }
        setStatus(task, DISMISSED);
        RagIngestionTask second = insert(TENANT, "kb", "a", "me");
        setStatus(second, SUCCEEDED);
        RagIngestionTask third = insert(TENANT, "kb", "a", "me");

        assertThat(ids(tasks.unfinished("kb"))).containsExactly(third.getId());
        assertThat(ids(tasks.unfinished(null))).as("不限知识库，新的在前").containsExactly(third.getId(), elsewhere.getId());
        assertThat(tasks.find(task.getId())).as("放弃的看不到").isNull();
        assertThat(tasks.latest("kb", "a".repeat(64)).getId()).as("最近的一条").isEqualTo(third.getId());
        assertThat(tasks.latest("kb2", "a".repeat(64)).getId()).isEqualTo(elsewhere.getId());
        assertThat(tasks.latest("kb", "b".repeat(64))).isNull();
        setStatus(third, DISMISSED);
        assertThat(tasks.latest("kb", "a".repeat(64)).getId()).as("放弃的不算，做完的算").isEqualTo(second.getId());
    }

    @Test
    void aFinishedTaskStaysListedWhileItsGraphMissesRows() {
        RagIngestionTask task = graphStage(insert(TENANT, "kb", "a", "me"), "me");
        task.setStatus(SUCCEEDED);
        task.setGraphSkippedCount(2);
        tasks.save(task, "me", 0);

        assertThat(ids(tasks.unfinished("kb"))).containsExactly(task.getId());
        assertThat(tasks.unfinished("kb2")).as("多出来的这个条件不能把别的知识库带进来").isEmpty();
        TenantContextHolder.setTenantId("200");
        assertThat(tasks.unfinished(null)).as("也不能把别的租户带进来").isEmpty();
        TenantContextHolder.setTenantId(TENANT);
        assertThat(tasks.dismiss(task.getId())).isEqualTo(1);
        assertThat(tasks.unfinished("kb")).as("收起了").isEmpty();
    }

    @Test
    void pageStatementsStayInsideTheTenantAndBackgroundOnesNeedNone() {
        RagIngestionTask task = insert(TENANT, "kb", "a", "me");

        TenantContextHolder.setTenantId("200");
        assertThat(tasks.find(task.getId())).isNull();
        assertThat(tasks.latest("kb", task.getFileSha256())).isNull();
        assertThat(tasks.unfinished("kb")).isEmpty();
        assertThat(tasks.requeue(task, "me", null)).isZero();
        assertThat(tasks.dismiss(task.getId())).isZero();

        TenantContextHolder.clear();
        assertThatThrownBy(() -> tasks.find(task.getId())).as("没有租户就不能查").hasRootCauseInstanceOf(IllegalStateException.class);
        assertThat(tasks.nextDocument("me").getId()).isEqualTo(task.getId());
        assertThat(tasks.start(task, "me")).isEqualTo(1);
        assertThat(tasks.lease(task, "me")).isEqualTo(1);
        assertThat(tasks.renew("me")).isEqualTo(1);
        assertThat(tasks.owned(task, "me")).isEqualTo(1);
        assertThat(tasks.content(task, "me")).isNotNull();
        assertThat(tasks.save(task, "me", 0)).isEqualTo(1);
        assertThat(tasks.nextGraph("me")).isNull();
        assertThat(tasks.buildingGraphs("me")).isEmpty();
        assertThat(tasks.postponeCleanup(task.getId(), "me")).isZero();
        assertThat(tasks.removeDismissed(task.getId(), "me")).isZero();
        assertThat(tasks.release("me")).isEqualTo(1);
        assertThat(tasks.dismissStaleFailures()).isZero();
        assertThat(tasks.purgeFinished()).isZero();
    }

    /** 了结了的不再改；失败的只能由用户重新提交；放弃的只等清理。 */
    @ParameterizedTest
    @EnumSource(RagIngestionStatus.class)
    void eachStatementTouchesOnlyTheStatesItIsMeantFor(RagIngestionStatus status) throws Exception {
        RagIngestionTask task = insert(TENANT, "kb", "a", "me");
        int open = List.of(QUEUED, RUNNING, WAITING).contains(status) ? 1 : 0;
        int dismissed = status == DISMISSED ? 1 : 0;

        setStatus(task, status);
        assertThat(tasks.nextDocument("me") == null).as("领取").isEqualTo(open + dismissed == 0);
        assertThat(tasks.owned(task, "me")).as("核对归属").isEqualTo(open);
        assertThat(tasks.content(task, "me") == null).as("读文件").isEqualTo(open == 0);
        assertThat(tasks.lease(task, "me")).as("取得归属").isEqualTo(open + dismissed);
        assertThat(tasks.renew("me")).as("续归属").isEqualTo(open + dismissed);
        assertThat(tasks.release("me")).as("交还").isEqualTo(open + dismissed);
        setStatus(task, status);
        assertThat(tasks.start(task, "me")).as("开始处理").isEqualTo(open);
        setStatus(task, status);
        assertThat(tasks.save(task, "me", 0)).as("存进度").isEqualTo(open);
        setStatus(task, status);
        assertThat(tasks.postponeCleanup(task.getId(), "me")).as("推迟清理").isEqualTo(dismissed);
        assertThat(tasks.requeue(task, "me", null)).as("重新提交").isEqualTo(status == FAILED ? 1 : open);
        setStatus(task, status);
        assertThat(tasks.removeDismissed(task.getId(), "me")).as("清掉").isEqualTo(dismissed);
    }

    /** 同一个实例手里有两份、版本也一样时，只动点名的那一份。 */
    @Test
    void statementsTouchOnlyTheTaskTheyName() throws Exception {
        RagIngestionTask named = insert(TENANT, "kb", "a", "me");
        RagIngestionTask other = insert(TENANT, "kb", "b", "me");

        assertThat(tasks.start(named, "me")).isEqualTo(1);
        assertThat(tasks.lease(named, "me")).isEqualTo(1);
        assertThat(tasks.owned(named, "me")).isEqualTo(1);
        assertThat(tasks.content(named, "me").getId()).isEqualTo(named.getId());
        assertThat(tasks.save(named, "me", 0)).isEqualTo(1);
        assertThat(tasks.requeue(named, "me", null)).isEqualTo(1);
        assertThat(tasks.dismiss(named.getId())).isEqualTo(1);
        setStatus(other, DISMISSED);
        assertThat(tasks.postponeCleanup(named.getId(), "me")).isEqualTo(1);
        assertThat(tasks.removeDismissed(named.getId(), "me")).isEqualTo(1);

        assertThat(strings("SELECT id FROM rag_ingestion_task")).containsExactly(other.getId());
    }

    @Test
    void anotherInstanceTakesOverOnlyAfterTheLeaseRunsOut() throws Exception {
        RagIngestionTask task = insert(TENANT, "kb", "a", "me");
        assertThat(tasks.nextDocument("other")).isNull();
        assertThat(tasks.start(task, "other")).isZero();
        assertThat(tasks.lease(task, "other")).isZero();
        assertThat(tasks.start(task, "me")).isEqualTo(1);
        assertThat(reload(task).getRecoveryCount()).as("正常领取不算中断").isZero();

        expireLease(task);
        assertThat(tasks.nextDocument("other").getId()).isEqualTo(task.getId());
        assertThat(tasks.start(task, "other")).isEqualTo(1);

        assertThat(reload(task).getLeaseOwner()).isEqualTo("other");
        assertThat(leasedAfresh(task)).isTrue();
        assertThat(reload(task).getRecoveryCount()).isEqualTo(1);
        assertThat(tasks.owned(task, "me")).isZero();
        assertThat(tasks.save(task, "me", 0)).isZero();
        assertThat(tasks.nextDocument("me")).isNull();

        expireLease(task);
        assertThat(tasks.lease(task, "me")).isEqualTo(1);
        assertThat(reload(task).getLeaseOwner()).isEqualTo("me");
        assertThat(leasedAfresh(task)).isTrue();
        assertThat(reload(task).getRecoveryCount()).as("只取归属，不算开始处理").isEqualTo(1);
    }

    @Test
    void whatHasBeenDueLongestGoesFirst() throws Exception {
        RagIngestionTask later = insert(TENANT, "kb", "a", "me");
        RagIngestionTask longest = insert(TENANT, "kb", "b", "me");
        String waited = "UPDATE rag_ingestion_task SET next_run_time = CURRENT_TIMESTAMP - INTERVAL '1 minute' WHERE id = '"
                + longest.getId() + "'";
        execute(waited);
        assertThat(tasks.nextDocument("me").getId()).isEqualTo(longest.getId());

        graphStage(later, "me");
        graphStage(longest, "me");
        execute(waited);
        assertThat(tasks.nextGraph("me").getId()).isEqualTo(longest.getId());
    }

    @Test
    void savingKeepsTheFileUntilTheGraphStageAndStampsTheTimes() {
        RagIngestionTask task = insert(TENANT, "kb", "a", "me");
        task.setStatus(WAITING);
        task.setStage(RagIngestionStage.EMBED);
        task.setWaitReason(RagIngestionWaitReason.RATE_LIMITED);
        assertThat(tasks.save(task, "me", 45)).isEqualTo(1);

        RagIngestionTask saved = reload(task);
        assertThat(saved.getWaitReason()).isEqualTo(RagIngestionWaitReason.RATE_LIMITED);
        assertThat(Duration.between(saved.getProgressTime(), saved.getNextRunTime())).isEqualTo(Duration.ofSeconds(45));
        assertThat(saved.getFinishedTime()).isNull();
        assertThat(saved.getGraphStartedTime()).isNull();
        assertThat(tasks.content(task, "me").getFileContent()).isNotNull();
        assertThat(tasks.nextDocument("me")).as("没到点").isNull();
        assertThat(tasks.start(task, "me")).isEqualTo(1);
        assertThat(reload(task).getWaitReason()).as("开始做了就不再写在等什么").isNull();

        task.setStatus(RUNNING);
        task.setStage(RagIngestionStage.GRAPH);
        task.setWaitReason(null);
        tasks.save(task, "me", 0);
        RagIngestionTask graph = reload(task);
        assertThat(graph.getWaitReason()).isNull();
        assertThat(graph.getGraphStartedTime()).isNotNull();
        assertThat(tasks.content(task, "me").getFileContent()).as("用不着了").isNull();

        task.setStatus(SUCCEEDED);
        tasks.save(task, "me", 0);
        assertThat(reload(task).getFinishedTime()).isNotNull();
        assertThat(reload(task).getGraphStartedTime()).as("自动重建的 24 小时从第一次进图谱阶段算").isEqualTo(graph.getGraphStartedTime());
    }

    @Test
    void savingWritesEveryColumnTheWorkerChanges() {
        RagIngestionTask task = insert(TENANT, "kb", "a", "me");
        task.setStatus(WAITING);
        task.setStage(RagIngestionStage.GRAPH);
        task.setDocumentTitle("新标题");
        task.setDocumentCode("new");
        task.setDocumentVersion(2);
        task.setDocumentRevision(7L);
        task.setReused(true);
        task.setProcessedCount(10);
        task.setTotalCount(25);
        task.setWaitReason(RagIngestionWaitReason.GRAPH_RETRY);
        task.setFailureCode("CODE");
        task.setFailureMessage("原因");
        task.setFailureCount(3);
        task.setRecoveryCount(4);
        task.setGraphAttempt(5);
        task.setGraphUncertainCount(13);
        task.setGraphBuildId("build");
        task.setGraphStatus("RUNNING");
        task.setGraphSourceCount(6);
        task.setGraphProcessedCount(8);
        task.setGraphNodeCount(9);
        task.setGraphEdgeCount(11);
        task.setGraphSkippedCount(12);
        task.setGraphSkippedSources("[]");

        assertThat(tasks.save(task, "me", 0)).isEqualTo(1);

        assertThat(reload(task)).usingRecursiveComparison().ignoringFields("nextRunTime", "progressTime", "graphStartedTime",
                "updateTime").as("updateTime 由框架填在手里的对象上，查询不带").isEqualTo(task);
    }

    @Test
    void aReuploadInvalidatesWhatTheWorkerHoldsButLeavesTheTaskWithIt() {
        RagIngestionTask held = insert(TENANT, "kb", "a", "me");
        held.setStatus(WAITING);
        held.setStage(RagIngestionStage.EMBED);
        held.setWaitReason(RagIngestionWaitReason.RATE_LIMITED);
        held.setDocumentVersion(2);
        held.setDocumentRevision(7L);
        held.setReused(true);
        held.setProcessedCount(10);
        held.setTotalCount(25);
        held.setRecoveryCount(1);
        tasks.save(held, "me", 45);
        RagIngestionTask upload = reload(held);
        upload.setStage(RagIngestionStage.PARSE);
        upload.setSourceName("新文件.xlsx");
        upload.setDocumentTitle("新标题");
        upload.setDocumentCode("new");
        upload.setDocumentVersion(null);
        upload.setDocumentRevision(null);
        upload.setReused(false);
        upload.setProcessedCount(0);
        upload.setTotalCount(0);

        assertThat(tasks.requeue(upload, "other", new byte[]{4})).isEqualTo(1);

        RagIngestionTask queued = reload(held);
        assertThat(queued).as("归属留给正在写的实例，其余照新提交的").usingRecursiveComparison().ignoringFields("version", "status",
                "waitReason", "recoveryCount", "nextRunTime", "submittedTime", "progressTime", "updateTime").isEqualTo(upload);
        assertThat(queued.getLeaseOwner()).isEqualTo("me");
        assertThat(queued.getVersion()).isEqualTo(2);
        assertThat(queued.getStatus()).isEqualTo(QUEUED);
        assertThat(queued.getWaitReason()).isNull();
        assertThat(queued.getRecoveryCount()).isZero();
        assertThat(queued.getSubmittedTime()).isAfter(upload.getSubmittedTime());
        assertThat(queued.getProgressTime()).isAfter(upload.getProgressTime());
        assertThat(tasks.nextDocument("me").getId()).as("不用等到原来那个时间").isEqualTo(held.getId());
        assertThat(tasks.content(queued, "me").getFileContent()).containsExactly(4);

        assertThat(tasks.save(held, "me", 0)).as("旧的一遍不能盖掉新的提交").isZero();
        assertThat(tasks.owned(held, "me")).isZero();
        assertThat(tasks.content(held, "me")).isNull();
        assertThat(tasks.start(held, "me")).isZero();
        assertThat(tasks.lease(held, "me")).isZero();
        assertThat(tasks.requeue(upload, "other", null)).as("同一个版本只能提交一次").isZero();
    }

    @Test
    void aRetryKeepsTheFileAndGoesToTheInstanceThatTookTheRequest() {
        RagIngestionTask task = insert(TENANT, "kb", "a", "me");
        task.setStatus(FAILED);
        task.setStage(RagIngestionStage.EMBED);
        task.setFailureCode("RATE_LIMITED");
        task.setFailureMessage("模型接口连续 30 分钟限流");
        task.setFailureCount(3);
        task.setGraphAttempt(4);
        task.setGraphUncertainCount(2);
        tasks.save(task, "me", 0);
        RagIngestionTask failed = reload(task);
        assertThat(failed.getFinishedTime()).isNotNull();
        failed.setStage(RagIngestionStage.PARSE);

        assertThat(tasks.requeue(failed, "other", null)).isEqualTo(1);

        RagIngestionTask queued = reload(task);
        assertThat(queued.getLeaseOwner()).isEqualTo("other");
        assertThat(queued.getStage()).isEqualTo(RagIngestionStage.PARSE);
        assertThat(queued.getFailureCode()).isNull();
        assertThat(queued.getFailureMessage()).isNull();
        assertThat(queued.getFailureCount()).isZero();
        assertThat(queued.getFinishedTime()).isNull();
        assertThat(queued.getGraphAttempt()).as("用过的提交键不能再用").isEqualTo(4);
        assertThat(queued.getGraphUncertainCount()).isZero();
        assertThat(tasks.content(queued, "other").getFileContent()).as("沿用存着的文件").containsExactly(1, 2, 3);
    }

    @Test
    void aReuploadOfATaskWhoseInstanceIsGoneMovesToTheOneThatTookTheRequest() throws Exception {
        RagIngestionTask task = insert(TENANT, "kb", "a", "gone");
        expireLease(task);

        assertThat(tasks.requeue(task, "me", null)).isEqualTo(1);

        assertThat(reload(task).getLeaseOwner()).isEqualTo("me");
        assertThat(leasedAfresh(task)).isTrue();
    }

    @Test
    void aRetriedGraphStartsItsClockAndCountsAgain() {
        RagIngestionTask task = graphStage(insert(TENANT, "kb", "a", "me"), "me");
        task.setStatus(FAILED);
        task.setGraphBuildId("build");
        task.setGraphStatus("FAILED");
        task.setGraphSourceCount(25);
        task.setGraphProcessedCount(20);
        task.setGraphNodeCount(30);
        task.setGraphEdgeCount(40);
        task.setGraphSkippedCount(2);
        task.setGraphSkippedSources("[]");
        tasks.save(task, "me", 0);
        RagIngestionTask failed = reload(task);
        failed.setGraphStatus("QUEUED");
        failed.setGraphSourceCount(24);

        assertThat(tasks.requeue(failed, "me", null)).isEqualTo(1);

        RagIngestionTask queued = reload(task);
        assertThat(queued.getGraphBuildId()).isNull();
        assertThat(queued.getGraphStatus()).isEqualTo("QUEUED");
        assertThat(queued.getGraphSourceCount()).isEqualTo(24);
        assertThat(List.of(queued.getGraphProcessedCount(), queued.getGraphNodeCount(), queued.getGraphEdgeCount(),
                queued.getGraphSkippedCount())).containsOnly(0);
        assertThat(queued.getGraphSkippedSources()).isNull();
        assertThat(queued.getGraphStartedTime()).as("自动重建的 24 小时重新算").isNull();
        assertThat(tasks.nextGraph("me").getId()).isEqualTo(task.getId());
    }

    @Test
    void onlyOneGraphIsHandedToTheEngineAtATime() {
        RagIngestionTask first = insert(TENANT, "kb", "a", "me");
        assertThat(tasks.nextGraph("me")).as("文档还没启用").isNull();
        graphStage(first, "me");
        RagIngestionTask second = graphStage(insert("200", "kb", "b", "other"), "other");
        assertThat(tasks.nextGraph("me").getId()).isEqualTo(first.getId());
        assertThat(tasks.nextGraph("other").getId()).as("归谁谁交").isEqualTo(second.getId());
        assertThat(tasks.buildingGraphs("me")).isEmpty();

        first.setGraphBuildId("build-1");
        tasks.save(first, "me", 45);
        assertThat(tasks.buildingGraphs("me")).as("没到点").isEmpty();
        tasks.save(first, "me", 0);

        assertThat(tasks.nextGraph("other")).as("别的实例、别的租户在建也得等").isNull();
        assertThat(ids(tasks.buildingGraphs("me"))).containsExactly(first.getId());
        assertThat(tasks.buildingGraphs("other")).as("归谁谁看").isEmpty();
        first.setStatus(SUCCEEDED);
        tasks.save(first, "me", 0);
        assertThat(tasks.buildingGraphs("me")).isEmpty();
        assertThat(tasks.nextGraph("other").getId()).isEqualTo(second.getId());
        assertThat(tasks.nextDocument("other")).as("图谱阶段不归文档线程").isNull();
    }

    @Test
    void aShutdownGivesTheTasksBackWithoutCountingAnInterruption() {
        RagIngestionTask document = insert(TENANT, "kb", "a", "me");
        tasks.start(document, "me");
        RagIngestionTask graph = graphStage(insert(TENANT, "kb", "b", "me"), "me");
        RagIngestionTask others = insert(TENANT, "kb", "c", "other");
        RagIngestionTask waiting = insert(TENANT, "kb", "d", "me");
        waiting.setStatus(WAITING);
        tasks.save(waiting, "me", 45);

        assertThat(tasks.release("me")).isEqualTo(3);

        assertThat(reload(document).getStatus()).isEqualTo(QUEUED);
        assertThat(reload(graph).getStatus()).isEqualTo(RUNNING);
        assertThat(reload(waiting).getStatus()).as("没到点的照样等").isEqualTo(WAITING);
        assertThat(reload(others).getLeaseUntil()).isEqualTo(others.getLeaseUntil());
        assertThat(tasks.nextDocument("next").getId()).isEqualTo(document.getId());
        tasks.start(document, "next");
        assertThat(reload(document).getRecoveryCount()).isZero();
    }

    @Test
    void renewingExtendsOnlyTheInstancesOwnTasks() throws Exception {
        RagIngestionTask mine = insert(TENANT, "kb", "a", "me");
        RagIngestionTask others = insert(TENANT, "kb", "b", "other");
        execute("UPDATE rag_ingestion_task SET lease_until = CURRENT_TIMESTAMP + INTERVAL '10 seconds'");

        assertThat(tasks.renew("me")).isEqualTo(1);

        assertThat(leasedAfresh(mine)).isTrue();
        assertThat(leasedAfresh(others)).isFalse();
    }

    @Test
    void aDismissedTaskIsCleanedByItsInstanceThenRemoved() throws Exception {
        RagIngestionTask task = insert(TENANT, "kb", "a", "me");
        task.setStatus(WAITING);
        tasks.save(task, "me", 45);
        assertThat(tasks.dismiss(task.getId())).isEqualTo(1);
        assertThat(tasks.dismiss(task.getId())).as("已经放弃了").isZero();
        assertThat(tasks.owned(task, "me")).as("正在处理的一问就知道").isZero();

        RagIngestionTask cleanup = tasks.nextDocument("me");
        assertThat(cleanup.getStage()).as("不用等到原来那个时间").isEqualTo(RagIngestionStage.CLEANUP);
        assertThat(tasks.start(cleanup, "me")).as("不能当成要处理的领走").isZero();
        assertThat(tasks.lease(cleanup, "me")).isEqualTo(1);
        assertThat(tasks.postponeCleanup(cleanup.getId(), "other")).isZero();
        assertThat(tasks.postponeCleanup(cleanup.getId(), "me")).isEqualTo(1);
        assertThat(tasks.nextDocument("me")).as("一分钟后再来").isNull();
        assertThat(tasks.removeDismissed(cleanup.getId(), "other")).isZero();
        assertThat(tasks.removeDismissed(cleanup.getId(), "me")).isEqualTo(1);
        assertThat(number("SELECT count(*) FROM rag_ingestion_task")).isZero();
    }

    @Test
    void oldFailuresAndFinishedTasksDoNotPileUp() throws Exception {
        RagIngestionTask failed = finished("a", FAILED);
        RagIngestionTask done = finished("b", SUCCEEDED);
        age("6 days");
        assertThat(tasks.dismissStaleFailures()).isZero();

        age("8 days");
        execute("UPDATE rag_ingestion_task SET next_run_time = CURRENT_TIMESTAMP + INTERVAL '1 day'");
        assertThat(tasks.dismissStaleFailures()).isEqualTo(1);
        assertThat(tasks.nextDocument("me").getId()).as("马上去清理").isEqualTo(failed.getId());
        assertThat(tasks.nextDocument("me").getStage()).isEqualTo(RagIngestionStage.CLEANUP);

        age("29 days");
        assertThat(tasks.purgeFinished()).isZero();
        age("31 days");
        assertThat(tasks.purgeFinished()).isEqualTo(1);
        assertThat(strings("SELECT id FROM rag_ingestion_task")).doesNotContain(done.getId()).contains(failed.getId());
    }

    private void age(String interval) throws Exception {
        execute("UPDATE rag_ingestion_task SET finished_time = CURRENT_TIMESTAMP - INTERVAL '" + interval + "'");
    }

    private RagIngestionTask finished(String sha, RagIngestionStatus status) {
        RagIngestionTask task = insert(TENANT, "kb", sha, "me");
        task.setStatus(status);
        tasks.save(task, "me", 0);
        return task;
    }

    private RagIngestionTask graphStage(RagIngestionTask task, String owner) {
        task.setStatus(RUNNING);
        task.setStage(RagIngestionStage.GRAPH);
        assertThat(tasks.save(task, owner, 0)).isEqualTo(1);
        return task;
    }

    private RagIngestionTask insert(String tenant, String base, String sha, String owner) {
        TenantContextHolder.setTenantId(tenant);
        RagIngestionTask task = new RagIngestionTask();
        task.setKnowledgeBase(base);
        task.setSourceName("量表.xlsx");
        task.setDocumentTitle("指南");
        task.setDocumentCode("guide");
        task.setFileSha256(sha.repeat(64));
        task.setFileSize(3L);
        task.setFileContent(new byte[]{1, 2, 3});
        task.setDocumentId("doc-" + sha);
        task.setLeaseOwner(owner);
        assertThat(tasks.insert(task)).isEqualTo(1);
        return tasks.find(task.getId());
    }

    private RagIngestionTask reload(RagIngestionTask task) {
        TenantContextHolder.setTenantId(task.getTenantId());
        return tasks.find(task.getId());
    }

    private static List<String> ids(List<RagIngestionTask> found) {
        return found.stream().map(RagIngestionTask::getId).toList();
    }

    private void setStatus(RagIngestionTask task, RagIngestionStatus status) throws Exception {
        execute("UPDATE rag_ingestion_task SET status = '" + status + "' WHERE id = '" + task.getId() + "'");
    }

    /** 两分钟是刚算起的：还剩一分半以上。 */
    private boolean leasedAfresh(RagIngestionTask task) throws Exception {
        return number("SELECT count(*) FROM rag_ingestion_task WHERE lease_until > CURRENT_TIMESTAMP + INTERVAL '90 seconds' AND id = '"
                + task.getId() + "'") == 1;
    }

    private void expireLease(RagIngestionTask task) throws Exception {
        execute("UPDATE rag_ingestion_task SET lease_until = CURRENT_TIMESTAMP - INTERVAL '1 second' WHERE id = '" + task.getId() + "'");
    }
}
