"""Neo4j 持久任务、租约与原子发布；只执行应用内固定 Cypher。"""

import asyncio
import json
from contextlib import asynccontextmanager, suppress
from datetime import UTC, datetime

from neo4j import AsyncGraphDatabase, Query
from neo4j.exceptions import Neo4jError

from rag_engine.errors import EngineError
from rag_engine.graph_models import GraphBuild, GraphBuildRequest
from rag_engine.graph_sources import digest, document_key, source_key

# 预热以占位参数执行、读不到租户数据也不写；高负载 NAS 上复杂查询编译可达数秒，不沿用交互查询的三秒事务预算。
PLAN_WARMUP_TIMEOUT_SECONDS = 30
# 服务端事务超时只在连接仍有回应时生效；失效连接会让 await 永远挂起（2026-11-19 心跳因此静默停摆、
# 租约过期）。每次往返另加客户端上限 = 该调用的服务端超时 + 宽限：连接正常时仍由服务端先超时。
CLIENT_GRACE_SECONDS = 1

# 图谱页的两条语句。所有端点和事实均检查同一来源作用域；来源身份必须来自本次 Java 活动快照。
# replan=skip 的理由同检索语句：统计变化后仍用已缓存的计划，首次编译由预热承担（见 graph_retrieval）。
PAGE_SCOPE = """
CYPHER replan=skip
UNWIND $allowed AS a
MATCH (d:RagGraphDocument {key:a.documentKey,tenant:$tenant,knowledgeBase:$kb})
WHERE d.activeGeneration IS NOT NULL
MATCH (c:Chunk {tenant_id:$tenant,knowledge_base:$kb,generation:d.activeGeneration,
                point_id:a.pointId,source_key:a.sourceKey})-[:MENTIONS]->(s:__Entity__)
WHERE s.tenant_id=$tenant AND s.knowledge_base=$kb AND s.generation=d.activeGeneration
  AND s.point_id=a.pointId AND s.source_key=a.sourceKey
"""
PAGE_EDGES_QUERY = (
    PAGE_SCOPE
    + """
MATCH (s)-[r]->(t:__Entity__)
WHERE r.tenant_id=$tenant AND t.tenant_id=$tenant AND r.knowledge_base=$kb AND t.knowledge_base=$kb
  AND r.generation=d.activeGeneration AND t.generation=d.activeGeneration
  AND r.point_id=a.pointId AND t.point_id=a.pointId
  AND r.source_key=a.sourceKey AND t.source_key=a.sourceKey
  AND r.predicate IS NOT NULL AND r.triplet_source_id=c.id
  AND ($search='' OR s.canonical_name CONTAINS $search OR t.canonical_name CONTAINS $search
       OR toLower(r.predicate) CONTAINS $search)
RETURN s.canonical_name AS subject,s.display_name AS subjectName,r.predicate AS predicate,
       t.canonical_name AS object,t.display_name AS objectName,c.source_json AS sourceJson,
       r.extraction_model AS model
ORDER BY subject,predicate,object,a.pointId LIMIT $limit
"""
)
PAGE_ENTITIES_QUERY = (
    PAGE_SCOPE
    + """
  AND ($search='' OR s.canonical_name CONTAINS $search)
RETURN s.canonical_name AS subject,s.display_name AS subjectName,c.source_json AS sourceJson,
       s.extraction_model AS model
ORDER BY subject,a.pointId LIMIT $limit
"""
)

# 图谱库只有几十兆，整个读一遍就都留在数据库的内存里；重启后不读，第一次打开图谱页要现读机械盘。
LOAD_GRAPH_QUERIES = (
    "MATCH (n:__Node__) RETURN count(properties(n)) AS count",
    "MATCH (:__Node__)-[r]->() RETURN count(properties(r)) AS count",
    "MATCH (d:RagGraphDocument) RETURN count(properties(d)) AS count",
)
LOAD_GRAPH_TIMEOUT_SECONDS = 60


def now_iso() -> str:
    return datetime.now(UTC).isoformat()


def build_view(row: dict) -> GraphBuild:
    values = {key: row.get(key) for key in GraphBuild.model_fields if key in row}
    if row.get("skippedSourcesJson"):
        values["skippedSources"] = json.loads(row["skippedSourcesJson"])
    return GraphBuild(**values)


def submission_fingerprint(request: GraphBuildRequest) -> str:
    """只对执行输入的规范身份计算摘要；来源顺序和提交键不改变输入语义。"""
    payload = request.model_dump(mode="json", exclude={"submissionKey"})
    payload["activeSources"] = sorted(payload["activeSources"], key=lambda item: item["pointId"])
    return digest(json.dumps(payload, ensure_ascii=False, sort_keys=True, separators=(",", ":")))


def replay_view(job: dict | None, request: GraphBuildRequest) -> GraphBuild | None:
    if job is None:
        return None
    if job.get("submissionFingerprint") != submission_fingerprint(request):
        raise EngineError("GRAPH_SUBMISSION_CONFLICT", 409)
    return build_view(job)


def publication_is_current(*, sequence: int, reconcile: bool, latest_reconcile_sequence: int) -> bool:
    """完整快照只被较新完整快照替代，不取消后入队的局部文档构建。"""
    return not reconcile or sequence == latest_reconcile_sequence


def should_retire_document(*, requested_sequence: int, reconcile_sequence: int) -> bool:
    return requested_sequence <= reconcile_sequence


def barrier_allows_submission(*, document_id, revision, tombstoned, blocked_revision, epoch, restore):
    """同版本只有精确补偿票据可以恢复；普通ACTIVE窗口不能跨删除屏障。"""
    if not tombstoned or revision > blocked_revision:
        return True
    return bool(
        restore
        and restore.get("documentId") == document_id
        and restore.get("barrierEpoch") == epoch
        and restore.get("documentRevision") == blocked_revision == revision
    )


class GraphRepository:
    def __init__(self, settings, owner: str):
        self.settings = settings
        self.owner = owner
        self.on_terminal = None
        # 启动进行到哪一步；启动失败的诊断只报这个固定名。
        self.start_stage = "schema"
        # 最近一次申请租约的发出时刻（事件循环时钟）；数据库从处理那条语句时起算，只会比它晚。
        self.leased_at = 0.0
        self.driver = AsyncGraphDatabase.driver(
            settings.neo4j_url,
            auth=(settings.neo4j_username, settings.neo4j_password.get_secret_value()),
            max_connection_pool_size=4,
            connection_timeout=3,
            connection_acquisition_timeout=3,
            max_transaction_retry_time=0,
        )

    def report_terminals(self, jobs, result):
        if getattr(self, "on_terminal", None):
            for job in jobs:
                # 可观测性回调不能使已提交的业务事务失败；身份不进入遥测。
                with suppress(Exception):
                    self.on_terminal(job["buildId"], result)

    async def execute(self, query, params, limit):
        """跑一条语句：服务端最多 limit 秒，客户端再宽限一点。

        单独开一个任务：驱动握手时收到取消会先吞下、再给当前任务补一次。补的那次要是落在调用方身上，
        上限到点就转不成 TimeoutError，心跳和看守会当成自己被取消而结束。
        不带书签：驱动缺省让语句等数据库走到上一次写入的状态。恢复沿用同一个驱动，数据库要是从
        更早的状态起来就永远等不到；单机实例提交完就能读到，用不着它。
        """
        caller = asyncio.current_task()
        cancels = caller.cancelling()
        try:
            async with asyncio.timeout(limit + CLIENT_GRACE_SECONDS):
                records, _, _ = await asyncio.create_task(
                    self.driver.execute_query(
                        Query(query, timeout=limit),
                        parameters_=params,
                        database_=self.settings.neo4j_database,
                        bookmark_manager_=None,
                    )
                )
        finally:
            # 调用方真的被取消时，驱动可能吞下它、只报连接错误；那也得停，不能当成可以重试的错误接着跑。
            if caller.cancelling() > cancels:
                raise asyncio.CancelledError
        return records

    async def rows(self, query, **params):
        records = await self.execute(query, params, self.settings.graph_query_timeout_seconds)
        return [record.data() for record in records]

    async def page_rows(self, query, **params):
        """图谱页的语句用自己的时限：来源多时一条就要一秒多，检索、提交和心跳不跟着放宽。"""
        records = await self.execute(query, params, self.settings.graph_page_timeout_seconds)
        return [record.data() for record in records]

    async def warm_plan(self, query, **params):
        await self.execute(query, params, PLAN_WARMUP_TIMEOUT_SECONDS)

    async def load_graph(self):
        """把图谱节点、关系和文档登记的属性读一遍，让数据库把它们留在内存里；只读，结果不用。"""
        for query in LOAD_GRAPH_QUERIES:
            await self.execute(query, {}, LOAD_GRAPH_TIMEOUT_SECONDS)

    @asynccontextmanager
    async def transaction(self):
        # 上限覆盖整个事务体：服务端超时同样从事务开始计；超时沿事务与会话退出，连接交还驱动处置。
        async with asyncio.timeout(self.settings.graph_query_timeout_seconds + CLIENT_GRACE_SECONDS):
            async with self.driver.session(database=self.settings.neo4j_database) as session:
                async with await session.begin_transaction(
                    timeout=self.settings.graph_query_timeout_seconds
                ) as tx:
                    yield tx
                    await tx.commit()

    async def lock(self, tx):
        result = await tx.run(
            "MATCH (r:RagGraphRuntime {key:'worker'}) SET r.lock=coalesce(r.lock,0)+1 "
            "WITH r WHERE r.owner=$owner AND r.leaseUntil>timestamp() RETURN r.key AS key",
            owner=self.owner,
        )
        if not await result.single():
            raise EngineError("GRAPH_WORKER_UNAVAILABLE", 503)

    async def start(self):
        self.start_stage = "schema"
        for label, key in [
            ("RagGraphRuntime", "key"),
            ("RagGraphKB", "key"),
            ("RagGraphDocument", "key"),
            ("RagGraphBarrier", "key"),
            ("RagGraphJob", "buildId"),
            ("RagGraphJob", "submissionScope"),
            ("__Node__", "id"),
        ]:
            await self.rows(f"CREATE CONSTRAINT IF NOT EXISTS FOR (n:{label}) REQUIRE n.{key} IS UNIQUE")
        await self.rows(
            "CREATE INDEX rag_graph_source IF NOT EXISTS FOR (n:Chunk) "
            "ON (n.tenant_id,n.knowledge_base,n.generation,n.point_id)"
        )
        await self.rows(
            "CREATE INDEX rag_graph_entity_scope IF NOT EXISTS FOR (n:__Entity__) "
            "ON (n.tenant_id,n.knowledge_base,n.generation)"
        )
        await self.rows(
            "CREATE INDEX rag_graph_entity_canonical IF NOT EXISTS FOR (n:__Entity__) "
            "ON (n.tenant_id,n.knowledge_base,n.canonical_name)"
        )
        self.start_stage = "lease"
        self.leased_at = asyncio.get_running_loop().time()
        lease = await self.rows(
            "MERGE (r:RagGraphRuntime {key:'worker'}) SET r.lock=coalesce(r.lock,0)+1 "
            "WITH r WHERE coalesce(r.leaseUntil,0)<timestamp() OR r.owner=$owner "
            "SET r.owner=$owner,r.leaseUntil=timestamp()+$lease RETURN r.key AS key",
            owner=self.owner,
            lease=self.settings.graph_lease_seconds * 1000,
        )
        if not lease:
            raise EngineError("GRAPH_WORKER_ALREADY_RUNNING", 503)
        self.start_stage = "recover"
        recovered = await self.rows(
            "MATCH (j:RagGraphJob) WHERE j.status='RUNNING' OR "
            "(j.status='QUEUED' AND (j.deadline<timestamp() OR j.sequence IS NULL)) "
            "SET j.status='FAILED',j.errorCode='GRAPH_WORKER_RESTARTED',j.updatedAt=$updated "
            "REMOVE j.requestJson,j.documentsJson RETURN j.buildId AS buildId",
            updated=now_iso(),
        )
        self.report_terminals(recovered, "failed")

    async def heartbeat(self):
        # 同 lock()：先取节点写锁再核对。客户端放弃等待的续期可能还在服务端排队，轮到它时租约已经归还，
        # 先核对、后等锁会让它复活，下一个身份就要等它到期。
        rows = await self.rows(
            "MATCH (r:RagGraphRuntime {key:'worker'}) SET r.lock=coalesce(r.lock,0)+1 "
            "WITH r WHERE r.owner=$owner AND r.leaseUntil>timestamp() "
            "SET r.leaseUntil=timestamp()+$lease RETURN r.key AS key",
            owner=self.owner,
            lease=self.settings.graph_lease_seconds * 1000,
        )
        if not rows:
            raise EngineError("GRAPH_WORKER_LEASE_LOST", 503)

    async def release_lease(self):
        """归还自己的租约，下一个身份不用等它到期；已经不是自己的就什么都不改。"""
        # 同 lock()：先取节点写锁再核对 owner。等锁期间租约可能已经换了主人，不能把别人的清掉。
        await self.rows(
            "MATCH (r:RagGraphRuntime {key:'worker'}) SET r.lock=coalesce(r.lock,0)+1 "
            "WITH r WHERE r.owner=$owner SET r.leaseUntil=0",
            owner=self.owner,
        )

    async def stop(self):
        try:
            await self.release_lease()
        finally:
            await self.driver.close()

    async def submit(self, tenant: str, request: GraphBuildRequest, build_id: str) -> GraphBuild:
        """只重试数据库明确已中止的死锁；同一总预算内复用所有提交身份。"""
        async with asyncio.timeout(self.settings.graph_query_timeout_seconds):
            for attempt in range(3):
                try:
                    return await self._submit_once(tenant, request, build_id)
                except Neo4jError as error:
                    if (
                        not request.submissionKey
                        or attempt == 2
                        or error.code != "Neo.TransientError.Transaction.DeadlockDetected"
                    ):
                        raise
                    # transaction上下文已结束并回滚；未知commit、连接错误及其它TransientError不进入重试。
                    await asyncio.sleep(0.02 * (attempt + 1))

    async def _submit_once(self, tenant: str, request: GraphBuildRequest, build_id: str) -> GraphBuild:
        documents = {}
        for source in request.activeSources:
            documents[source.documentId] = {
                "key": document_key(tenant, request.knowledgeBase, source.documentId),
                "barrier": digest(tenant, source.documentId),
                "documentId": source.documentId,
                "revision": source.documentRevision,
                "version": source.documentVersion,
            }
        async with self.transaction() as tx:
            await self.lock(tx)
            scope = (
                digest(tenant, request.knowledgeBase, request.submissionKey)
                if request.submissionKey
                else None
            )
            if scope:
                existing = await (
                    await tx.run(
                        "MATCH (j:RagGraphJob {submissionScope:$scope,tenant:$tenant,knowledgeBase:$kb}) "
                        "RETURN properties(j) AS job",
                        scope=scope,
                        tenant=tenant,
                        kb=request.knowledgeBase,
                    )
                ).single()
                replay = replay_view(existing["job"] if existing else None, request)
                if replay is not None:
                    return replay
            serial = await (
                await tx.run(
                    "MATCH (r:RagGraphRuntime {key:'worker',owner:$owner}) "
                    "SET r.sequence=coalesce(r.sequence,0)+1 RETURN r.sequence AS sequence",
                    owner=self.owner,
                )
            ).single()
            sequence = serial["sequence"]
            queued = await (
                await tx.run("MATCH (j:RagGraphJob {status:'QUEUED'}) RETURN count(j) AS count")
            ).single()
            if queued["count"] >= self.settings.graph_queue_size:
                raise EngineError("GRAPH_QUEUE_FULL", 429)
            scope_key = digest(tenant, request.knowledgeBase)
            latest_reconcile = await (
                await tx.run(
                    "MERGE (k:RagGraphKB {key:$key}) ON CREATE SET k.reconcileSequence=0 "
                    "SET k.reconcileSequence=CASE WHEN $reconcile THEN $sequence "
                    "ELSE coalesce(k.reconcileSequence,0) END RETURN k.reconcileSequence AS sequence",
                    key=scope_key,
                    reconcile=request.reconcile,
                    sequence=sequence,
                )
            ).single()
            if not request.reconcile and request.restoreFence is None:
                # 整库同步还没建完、又包含这份文档时，单独再提交会让整库的结果发布不了；等它做完再来。
                # 不在那次同步里的新文档照常收，删向量没删成的恢复也不等。
                included = await (
                    await tx.run(
                        "UNWIND $keys AS key MATCH (d:RagGraphDocument {key:key}) "
                        "MATCH (j:RagGraphJob {buildId:d.requestedBuild}) "
                        "WHERE j.sequence=$sequence AND j.status IN ['QUEUED','RUNNING'] "
                        "RETURN count(d) AS busy",
                        keys=[document["key"] for document in documents.values()],
                        sequence=latest_reconcile["sequence"],
                    )
                ).single()
                if included["busy"]:
                    raise EngineError("GRAPH_BUILD_IN_PROGRESS", 409)
            result = await tx.run(
                "UNWIND $documents AS source "
                "MERGE (d:RagGraphDocument {key:source.key}) "
                "ON CREATE SET d.revision=source.revision "
                "MERGE (b:RagGraphBarrier {key:source.barrier}) "
                "ON CREATE SET b.epoch=0,b.tombstoned=false,b.blockedRevision=0 "
                "RETURN source AS document,d.revision AS revision,properties(b) AS barrier",
                documents=list(documents.values()),
                tenant=tenant,
                kb=request.knowledgeBase,
                build=build_id,
                sequence=sequence,
            )
            stored_documents = []
            restore = request.restoreFence.model_dump() if request.restoreFence else None
            async for row in result:
                document, barrier = row["document"], row["barrier"]
                if row["revision"] > document["revision"] or not barrier_allows_submission(
                    document_id=document["documentId"],
                    revision=document["revision"],
                    tombstoned=barrier.get("tombstoned", False),
                    blocked_revision=barrier.get("blockedRevision", 0),
                    epoch=barrier.get("epoch", 0),
                    restore=restore,
                ):
                    raise EngineError("GRAPH_SOURCE_DEACTIVATED", 409)
                stored_documents.append({**document, "barrierEpoch": barrier.get("epoch", 0) + 1})
            if len(stored_documents) != len(documents):
                raise EngineError("GRAPH_SOURCE_CHANGED", 409)
            changed = await (
                await tx.run(
                    "UNWIND $documents AS source "
                    "MATCH (d:RagGraphDocument {key:source.key}),(b:RagGraphBarrier {key:source.barrier}) "
                    "WHERE b.epoch=source.barrierEpoch-1 "
                    "SET b.epoch=source.barrierEpoch,b.tombstoned=false,b.tenant=$tenant,"
                    "b.documentId=source.documentId "
                    "SET d.tenant=$tenant,d.knowledgeBase=$kb,d.documentId=source.documentId,"
                    "d.revision=source.revision,d.version=source.version,d.requestedBuild=$build,"
                    "d.requestedSequence=$sequence RETURN count(d) AS count",
                    documents=stored_documents,
                    tenant=tenant,
                    kb=request.knowledgeBase,
                    build=build_id,
                    sequence=sequence,
                )
            ).single()
            if changed["count"] != len(documents):
                raise EngineError("GRAPH_SOURCE_CHANGED", 409)
            row = await (
                await tx.run(
                    "CREATE (j:RagGraphJob {buildId:$build,tenant:$tenant,knowledgeBase:$kb,status:'QUEUED',"
                    "documentCount:$count,processedDocumentCount:0,nodeCount:0,edgeCount:0,"
                    "sourceCount:$sources,processedSourceCount:0,skippedSourceCount:0,"
                    "createdAt:$updated,updatedAt:$updated,deadline:timestamp()+$budget,sequence:$sequence,"
                    "requestJson:$request,documentsJson:$documents}) "
                    "SET j.submissionScope=$scope,j.submissionFingerprint=$fingerprint "
                    "RETURN properties(j) AS job",
                    build=build_id,
                    tenant=tenant,
                    kb=request.knowledgeBase,
                    count=len(documents),
                    sources=len(request.activeSources),
                    updated=now_iso(),
                    budget=int(self.settings.graph_build_timeout_seconds * 1000),
                    sequence=sequence,
                    request=request.model_dump_json(),
                    documents=json.dumps(stored_documents),
                    scope=scope,
                    fingerprint=submission_fingerprint(request) if scope else None,
                )
            ).single()
            return build_view(row["job"])

    async def replay_submission(self, tenant: str, request: GraphBuildRequest) -> GraphBuild | None:
        """重放不依赖当前来源仍活动；原任务的终态及授权范围保持不变。"""
        if not request.submissionKey:
            return None
        rows = await self.rows(
            "MATCH (j:RagGraphJob {submissionScope:$scope,tenant:$tenant,knowledgeBase:$kb}) "
            "RETURN properties(j) AS job",
            scope=digest(tenant, request.knowledgeBase, request.submissionKey),
            tenant=tenant,
            kb=request.knowledgeBase,
        )
        return replay_view(rows[0]["job"] if rows else None, request)

    async def submission_status(self, tenant: str, kb: str, key: str) -> GraphBuild:
        """按可信租户、知识库与不透明键查回，不读取或恢复来源内容。"""
        rows = await self.rows(
            "MATCH (j:RagGraphJob {submissionScope:$scope,tenant:$tenant,knowledgeBase:$kb}) "
            "RETURN properties(j) AS job",
            scope=digest(tenant, kb, key),
            tenant=tenant,
            kb=kb,
        )
        if not rows:
            raise EngineError("GRAPH_BUILD_NOT_FOUND", 404)
        return build_view(rows[0]["job"])

    async def claim(self) -> dict | None:
        async with self.transaction() as tx:
            await self.lock(tx)
            expired = await (
                await tx.run(
                    "MATCH (j:RagGraphJob {status:'QUEUED'}) WHERE j.deadline<=timestamp() "
                    "SET j.status='FAILED',j.errorCode='GRAPH_BUILD_TIMEOUT',j.updatedAt=$updated "
                    "REMOVE j.requestJson,j.documentsJson RETURN j.buildId AS buildId",
                    updated=now_iso(),
                )
            ).data()
            row = await (
                await tx.run(
                    "MATCH (j:RagGraphJob {status:'QUEUED'}) WITH j ORDER BY j.createdAt,j.buildId LIMIT 1 "
                    "SET j.status='RUNNING',j.owner=$owner,j.updatedAt=$updated RETURN properties(j) AS job,"
                    "(j.deadline-timestamp())/1000.0 AS remaining",
                    owner=self.owner,
                    updated=now_iso(),
                )
            ).single()
            claimed = dict(row) if row else None
        self.report_terminals(expired, "timeout")
        return claimed

    async def status(self, tenant, kb, build_id=None, *, page=False):
        """查一次构建，不给编号就查最近一次；page 表示图谱页顺带查，用图谱页的时限。"""
        read = self.page_rows if page else self.rows
        rows = await read(
            "MATCH (j:RagGraphJob {tenant:$tenant,knowledgeBase:$kb}) "
            "WHERE $build IS NULL OR j.buildId=$build "
            "RETURN properties(j) AS job ORDER BY j.createdAt DESC,j.buildId DESC LIMIT 1",
            tenant=tenant,
            kb=kb,
            build=build_id,
        )
        if not rows:
            if build_id:
                raise EngineError("GRAPH_BUILD_NOT_FOUND", 404)
            return None
        return build_view(rows[0]["job"])

    async def finish_failed(self, job, code, cancelled=False, skipped=None):
        """把自己在跑的任务标成失败或已取消；skipped 是因为跳过太多才失败时的计数和明细。"""
        await self.rows(
            "MATCH (j:RagGraphJob {buildId:$build,tenant:$tenant,knowledgeBase:$kb,owner:$owner}) "
            "WHERE j.status='RUNNING' SET j.status=$status,j.errorCode=$code,j.updatedAt=$updated,"
            # 没放行的片还没算进“处理完”，明细里却有它们；调用方不收跳过比处理完还多的结果。
            "j.processedSourceCount=CASE WHEN j.processedSourceCount<$skipped THEN $skipped "
            "ELSE j.processedSourceCount END,"
            "j.skippedSourceCount=coalesce($skipped,j.skippedSourceCount),"
            "j.skippedSourcesJson=coalesce($details,j.skippedSourcesJson) "
            "REMOVE j.requestJson,j.documentsJson",
            build=job["buildId"],
            tenant=job["tenant"],
            kb=job["knowledgeBase"],
            owner=self.owner,
            status="CANCELLED" if cancelled else "FAILED",
            code=code,
            updated=now_iso(),
            skipped=skipped["skippedSourceCount"] if skipped else None,
            details=json.dumps(skipped["skippedSources"], ensure_ascii=False) if skipped else None,
        )

    async def record_progress(self, job, processed, skipped):
        """构建期间更新处理到第几片；只写自己持有、还在 RUNNING 的任务。"""
        # 同 lock()：先取节点写锁再核对。这一笔要是排在发布后面，先核对就会拿旧计数盖掉发布写下的结果。
        await self.rows(
            "MATCH (j:RagGraphJob {buildId:$build}) SET j.lock=coalesce(j.lock,0)+1 "
            "WITH j WHERE j.tenant=$tenant AND j.knowledgeBase=$kb "
            "AND j.owner=$owner AND j.status='RUNNING' "
            "SET j.processedSourceCount=$processed,j.skippedSourceCount=$skipped,j.updatedAt=$updated",
            build=job["buildId"],
            tenant=job["tenant"],
            kb=job["knowledgeBase"],
            owner=self.owner,
            processed=processed,
            skipped=skipped,
            updated=now_iso(),
        )

    async def publish(self, job, counts):
        documents = json.loads(job["documentsJson"])
        request = GraphBuildRequest.model_validate_json(job["requestJson"])
        async with self.transaction() as tx:
            await self.lock(tx)
            valid = await (
                await tx.run(
                    "MATCH (j:RagGraphJob {buildId:$build,tenant:$tenant,knowledgeBase:$kb,"
                    "owner:$owner,status:'RUNNING'}),(k:RagGraphKB {key:$key}) "
                    "WHERE j.deadline>timestamp() AND j.sequence=$sequence "
                    "RETURN j.buildId AS id,coalesce(k.reconcileSequence,0) AS reconcileSequence",
                    build=job["buildId"],
                    tenant=job["tenant"],
                    kb=job["knowledgeBase"],
                    owner=self.owner,
                    key=digest(job["tenant"], job["knowledgeBase"]),
                    sequence=job["sequence"],
                )
            ).single()
            if not valid or not publication_is_current(
                sequence=job["sequence"],
                reconcile=request.reconcile,
                latest_reconcile_sequence=valid["reconcileSequence"],
            ):
                raise EngineError("GRAPH_PUBLICATION_SUPERSEDED", 409)
            valid = await (
                await tx.run(
                    "UNWIND $documents AS source "
                    "MATCH (d:RagGraphDocument {key:source.key,requestedBuild:$build,"
                    "revision:source.revision}),"
                    "(b:RagGraphBarrier {key:source.barrier,epoch:source.barrierEpoch,tombstoned:false}) "
                    "RETURN count(d) AS count",
                    documents=documents,
                    build=job["buildId"],
                )
            ).single()
            if valid["count"] != len(documents):
                raise EngineError("GRAPH_PUBLICATION_SUPERSEDED", 409)
            if request.reconcile:
                candidates = await (
                    await tx.run(
                        "MATCH (d:RagGraphDocument {tenant:$tenant,knowledgeBase:$kb}) "
                        "WHERE d.activeGeneration IS NOT NULL AND NOT d.key IN $keys "
                        "RETURN d.key AS key,coalesce(d.requestedSequence,0) AS sequence LIMIT 10001",
                        tenant=job["tenant"],
                        kb=job["knowledgeBase"],
                        keys=[value["key"] for value in documents],
                    )
                ).data()
                if len(candidates) > 10000:
                    raise EngineError("GRAPH_SCOPE_LIMIT", 409)
                retire = [
                    candidate["key"]
                    for candidate in candidates
                    if should_retire_document(
                        requested_sequence=candidate["sequence"],
                        reconcile_sequence=job["sequence"],
                    )
                ]
                await (
                    await tx.run(
                        "UNWIND $keys AS key MATCH (d:RagGraphDocument "
                        "{tenant:$tenant,knowledgeBase:$kb,key:key}) REMOVE d.activeGeneration",
                        tenant=job["tenant"],
                        kb=job["knowledgeBase"],
                        keys=retire,
                    )
                ).consume()
            await (
                await tx.run(
                    "UNWIND $keys AS key MATCH (d:RagGraphDocument {key:key}) SET d.activeGeneration=$build",
                    keys=[value["key"] for value in documents],
                    build=job["buildId"],
                )
            ).consume()
            await (
                await tx.run(
                    "MATCH (j:RagGraphJob {buildId:$build}) SET j.status='SUCCEEDED',j.updatedAt=$updated,"
                    "j.processedDocumentCount=$documents,j.nodeCount=$nodes,j.edgeCount=$edges,"
                    "j.sourceCount=$sources,j.processedSourceCount=$sources,"
                    "j.skippedSourceCount=$skipped,j.skippedSourcesJson=$details "
                    "REMOVE j.requestJson,j.documentsJson",
                    build=job["buildId"],
                    updated=now_iso(),
                    documents=counts["processedDocumentCount"],
                    nodes=counts["nodeCount"],
                    edges=counts["edgeCount"],
                    sources=len(request.activeSources),
                    skipped=counts.get("skippedSourceCount", 0),
                    # 节点属性放不下对象列表，明细按 JSON 文本存，读任务时再解开。
                    details=json.dumps(counts.get("skippedSources", []), ensure_ascii=False),
                )
            ).consume()

    async def deactivate(self, tenant, document_id, document_revision):
        from rag_engine.graph_cache import delete_document_cache_tx

        async with self.transaction() as tx:
            await self.lock(tx)
            barrier = await (
                await tx.run(
                    "OPTIONAL MATCH (d:RagGraphDocument {tenant:$tenant,documentId:$document}) "
                    "WITH coalesce(max(d.revision),0) AS current "
                    "WITH CASE WHEN current>$revision THEN current ELSE $revision END AS requested "
                    "MERGE (b:RagGraphBarrier {key:$key}) "
                    "SET b.blockedRevision=CASE WHEN coalesce(b.blockedRevision,0)>requested "
                    "THEN b.blockedRevision ELSE requested END,b.tombstoned=true,b.tenant=$tenant,"
                    "b.documentId=$document,b.updatedAt=$updated,b.epoch=coalesce(b.epoch,0)+1 "
                    "RETURN b.epoch AS barrierEpoch,b.blockedRevision AS documentRevision",
                    key=digest(tenant, document_id),
                    tenant=tenant,
                    document=document_id,
                    updated=now_iso(),
                    revision=document_revision,
                )
            ).single()
            await delete_document_cache_tx(tx, tenant, document_id)
            await (
                await tx.run(
                    "MATCH (d:RagGraphDocument {tenant:$tenant,documentId:$document}) "
                    "REMOVE d.activeGeneration",
                    tenant=tenant,
                    document=document_id,
                )
            ).consume()
            return {
                "deactivated": True,
                "barrierEpoch": barrier["barrierEpoch"],
                "documentRevision": barrier["documentRevision"],
            }

    async def graph_rows(self, tenant, request):
        allowed = [
            {
                "documentKey": document_key(tenant, request.knowledgeBase, source.documentId),
                "pointId": source.pointId,
                "sourceKey": source_key(source),
            }
            for source in request.activeSources
        ]
        params = {
            "tenant": tenant,
            "kb": request.knowledgeBase,
            "allowed": allowed,
            "search": request.searchText.casefold().strip(),
            "limit": self.settings.graph_max_edges + 1,
        }
        edges = await self.page_rows(PAGE_EDGES_QUERY, **params)
        entities = await self.page_rows(PAGE_ENTITIES_QUERY, **params)
        truncated = (
            len(edges) > self.settings.graph_max_edges or len(entities) > self.settings.graph_max_edges
        )
        for row in edges + entities:
            row["source"] = json.loads(row.pop("sourceJson"))
        return edges[: self.settings.graph_max_edges], entities[: self.settings.graph_max_edges], truncated

    async def cleanup(self, job):
        # 仅清理不再被任何文档激活的本任务 generation；分批以免大事务占满内存。
        for _ in range(4):
            rows = await self.rows(
                "MATCH (n:__Node__ {tenant_id:$tenant,knowledge_base:$kb}) "
                "WHERE NOT EXISTS { MATCH (d:RagGraphDocument {tenant:$tenant,knowledgeBase:$kb,"
                "activeGeneration:n.generation}) WHERE d.documentId=n.document_id } "
                "AND NOT EXISTS { MATCH (j:RagGraphJob {buildId:n.generation}) "
                "WHERE j.status IN ['QUEUED','RUNNING'] } "
                "WITH n LIMIT 512 DETACH DELETE n RETURN count(*) AS count",
                tenant=job["tenant"],
                kb=job["knowledgeBase"],
            )
            if not rows or rows[0]["count"] < 512:
                await self.rows(
                    "MATCH (j:RagGraphJob {tenant:$tenant,knowledgeBase:$kb}) "
                    "WHERE j.status IN ['SUCCEEDED','FAILED','CANCELLED'] SET j.cleaned=true",
                    tenant=job["tenant"],
                    kb=job["knowledgeBase"],
                )
                return

    async def cleanup_pending(self):
        rows = await self.rows(
            "MATCH (j:RagGraphJob) WHERE j.status IN ['SUCCEEDED','FAILED','CANCELLED'] "
            "AND coalesce(j.cleaned,false)=false RETURN j.tenant AS tenant,j.knowledgeBase AS knowledgeBase "
            "ORDER BY j.createdAt LIMIT 1"
        )
        if rows:
            await self.cleanup(rows[0])
