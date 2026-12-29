-- 文档摄取任务：上传先存成一行就返回，后台分批写向量、建图谱，断了从断点接着做。
-- 时刻一律取数据库时钟，各实例的钟不一致也不影响任务归谁做。
-- 排序规则与其他服务一致，只给人看的文字列用；标识、状态、摘要由程序比对，按原样区分大小写。
CREATE COLLATION IF NOT EXISTS fleet_general_ci (provider = icu, locale = 'und-u-ks-level1', deterministic = false);

CREATE TABLE IF NOT EXISTS rag_ingestion_task (
    id varchar(64) NOT NULL,
    knowledge_base varchar(64) NOT NULL,
    source_name varchar(255) COLLATE fleet_general_ci NOT NULL,
    document_title varchar(255) COLLATE fleet_general_ci NOT NULL,
    document_code varchar(64) NOT NULL,
    file_sha256 varchar(64) NOT NULL,
    file_size bigint NOT NULL,
    file_content bytea,
    document_id varchar(64) NOT NULL,
    document_version integer,
    document_revision bigint,
    reused boolean NOT NULL DEFAULT false,
    status varchar(16) NOT NULL DEFAULT 'QUEUED',
    stage varchar(16) NOT NULL DEFAULT 'PARSE',
    processed_count integer NOT NULL DEFAULT 0,
    total_count integer NOT NULL DEFAULT 0,
    wait_reason varchar(32),
    failure_code varchar(80),
    failure_message varchar(500) COLLATE fleet_general_ci,
    failure_count integer NOT NULL DEFAULT 0,
    recovery_count integer NOT NULL DEFAULT 0,
    lease_owner varchar(64) NOT NULL,
    lease_until timestamp with time zone NOT NULL DEFAULT (CURRENT_TIMESTAMP + INTERVAL '2 minutes'),
    next_run_time timestamp with time zone NOT NULL DEFAULT CURRENT_TIMESTAMP,
    submitted_time timestamp with time zone NOT NULL DEFAULT CURRENT_TIMESTAMP,
    progress_time timestamp with time zone NOT NULL DEFAULT CURRENT_TIMESTAMP,
    finished_time timestamp with time zone,
    graph_attempt integer NOT NULL DEFAULT 0,
    graph_uncertain_count integer NOT NULL DEFAULT 0,
    graph_build_id varchar(64),
    graph_status varchar(16),
    graph_source_count integer NOT NULL DEFAULT 0,
    graph_processed_count integer NOT NULL DEFAULT 0,
    graph_node_count integer NOT NULL DEFAULT 0,
    graph_edge_count integer NOT NULL DEFAULT 0,
    graph_skipped_count integer NOT NULL DEFAULT 0,
    graph_skipped_sources text COLLATE fleet_general_ci,
    graph_started_time timestamp with time zone,
    code varchar(255) COLLATE fleet_general_ci,
    description varchar(255) COLLATE fleet_general_ci,
    create_time timestamp(0) without time zone DEFAULT CURRENT_TIMESTAMP,
    create_by varchar(64) COLLATE fleet_general_ci,
    update_time timestamp(0) without time zone DEFAULT CURRENT_TIMESTAMP,
    update_by varchar(64) COLLATE fleet_general_ci,
    is_deleted boolean DEFAULT false,
    label varchar(255) COLLATE fleet_general_ci,
    sort integer DEFAULT 0,
    version integer DEFAULT 1,
    tenant_id varchar(64) NOT NULL,
    create_dept varchar(64) COLLATE fleet_general_ci,
    PRIMARY KEY (id)
);

-- 同一租户、同一知识库里，同一份文件同时只能有一条没了结的任务；失败的也算，再传一次就是接着做那一条。
CREATE UNIQUE INDEX IF NOT EXISTS uk_rag_ingestion_task_open
    ON rag_ingestion_task (tenant_id, knowledge_base, file_sha256)
    WHERE status IN ('QUEUED', 'RUNNING', 'WAITING', 'FAILED');
CREATE INDEX IF NOT EXISTS ix_rag_ingestion_task_list
    ON rag_ingestion_task (tenant_id, knowledge_base, submitted_time);
CREATE INDEX IF NOT EXISTS ix_rag_ingestion_task_due
    ON rag_ingestion_task (next_run_time)
    WHERE status IN ('QUEUED', 'RUNNING', 'WAITING', 'DISMISSED');

COMMENT ON TABLE rag_ingestion_task IS '文档摄取任务';
COMMENT ON COLUMN rag_ingestion_task.id IS '主键ID';
COMMENT ON COLUMN rag_ingestion_task.knowledge_base IS '知识库编码';
COMMENT ON COLUMN rag_ingestion_task.source_name IS '上传时的文件名';
COMMENT ON COLUMN rag_ingestion_task.document_title IS '文档标题，没填时取文件名';
COMMENT ON COLUMN rag_ingestion_task.document_code IS '文档编码，没填时由标题生成';
COMMENT ON COLUMN rag_ingestion_task.file_sha256 IS '文件内容的 SHA-256';
COMMENT ON COLUMN rag_ingestion_task.file_size IS '文件大小，字节';
COMMENT ON COLUMN rag_ingestion_task.file_content IS '文件内容；向量启用后清空，失败的随任务最多留 7 天';
COMMENT ON COLUMN rag_ingestion_task.document_id IS '文档ID，由租户、知识库与文件摘要算出';
COMMENT ON COLUMN rag_ingestion_task.document_version IS '文档版本，第一次处理时定下';
COMMENT ON COLUMN rag_ingestion_task.document_revision IS '文档版次，第一次处理时定下；接着做、清理都只认这个版次的切片';
COMMENT ON COLUMN rag_ingestion_task.reused IS '同一份文件早已启用，没有重新写入';
COMMENT ON COLUMN rag_ingestion_task.status IS '状态：QUEUED 排队、RUNNING 处理中、WAITING 等待重试、SUCCEEDED 完成、FAILED 失败、DISMISSED 已放弃待清理';
COMMENT ON COLUMN rag_ingestion_task.stage IS '阶段：PARSE 解析、EMBED 写入向量、ACTIVATE 校验并启用、GRAPH 生成图谱、CLEANUP 清理';
COMMENT ON COLUMN rag_ingestion_task.processed_count IS '已写入的切片数';
COMMENT ON COLUMN rag_ingestion_task.total_count IS '切片总数，解析完之前为 0';
COMMENT ON COLUMN rag_ingestion_task.wait_reason IS '等待原因：RATE_LIMITED 限流、UPSTREAM_UNAVAILABLE 对方暂时不可用、GRAPH_BUSY 图谱服务正忙、GRAPH_RETRY 图谱重建';
COMMENT ON COLUMN rag_ingestion_task.failure_code IS '失败代码';
COMMENT ON COLUMN rag_ingestion_task.failure_message IS '失败原因，可直接给用户看';
COMMENT ON COLUMN rag_ingestion_task.failure_count IS '图谱连续失败次数，决定下次隔多久';
COMMENT ON COLUMN rag_ingestion_task.recovery_count IS '没有进展就被重新领取的次数，防止坏文件反复拖垮服务';
COMMENT ON COLUMN rag_ingestion_task.lease_owner IS '正在处理的实例，每次启动换新号';
COMMENT ON COLUMN rag_ingestion_task.lease_until IS '归属到期时刻；到期没续，别的实例可以接手';
COMMENT ON COLUMN rag_ingestion_task.next_run_time IS '最早什么时候处理';
COMMENT ON COLUMN rag_ingestion_task.submitted_time IS '最近一次提交时刻';
COMMENT ON COLUMN rag_ingestion_task.progress_time IS '最近一次状态或进度变化';
COMMENT ON COLUMN rag_ingestion_task.finished_time IS '完成或失败的时刻';
COMMENT ON COLUMN rag_ingestion_task.graph_attempt IS '图谱第几次提交，换键重建时加一';
COMMENT ON COLUMN rag_ingestion_task.graph_uncertain_count IS '说不准是不是暂时的图谱失败有几次，满 3 次不再自动重建';
COMMENT ON COLUMN rag_ingestion_task.graph_build_id IS '引擎里的构建ID，等待重新提交时为空';
COMMENT ON COLUMN rag_ingestion_task.graph_status IS '图谱构建状态';
COMMENT ON COLUMN rag_ingestion_task.graph_source_count IS '图谱要抽取的切片数';
COMMENT ON COLUMN rag_ingestion_task.graph_processed_count IS '图谱已处理的切片数，含跳过的';
COMMENT ON COLUMN rag_ingestion_task.graph_node_count IS '图谱节点数';
COMMENT ON COLUMN rag_ingestion_task.graph_edge_count IS '图谱关系数';
COMMENT ON COLUMN rag_ingestion_task.graph_skipped_count IS '抽不出合格关系而跳过的切片数';
COMMENT ON COLUMN rag_ingestion_task.graph_skipped_sources IS '跳过的切片明细，JSON 数组，最多 20 条';
COMMENT ON COLUMN rag_ingestion_task.graph_started_time IS '进入图谱阶段的时刻，自动重建最多到此后 24 小时';
COMMENT ON COLUMN rag_ingestion_task.code IS '编码';
COMMENT ON COLUMN rag_ingestion_task.description IS '说明';
COMMENT ON COLUMN rag_ingestion_task.create_time IS '创建时间';
COMMENT ON COLUMN rag_ingestion_task.create_by IS '创建人';
COMMENT ON COLUMN rag_ingestion_task.update_time IS '更新时间';
COMMENT ON COLUMN rag_ingestion_task.update_by IS '更新人';
COMMENT ON COLUMN rag_ingestion_task.is_deleted IS '删除状态（false：未删除，true：删除）';
COMMENT ON COLUMN rag_ingestion_task.label IS '标签';
COMMENT ON COLUMN rag_ingestion_task.sort IS '排序';
COMMENT ON COLUMN rag_ingestion_task.version IS '乐观锁版本号';
COMMENT ON COLUMN rag_ingestion_task.tenant_id IS '租户ID';
COMMENT ON COLUMN rag_ingestion_task.create_dept IS '创建部门';
