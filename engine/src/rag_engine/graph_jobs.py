"""单并发持久任务调度；长构建在可终止进程运行，发布由父进程控制。"""

import asyncio
import contextlib
import json
import logging
import os
import re
import sys
import uuid

from opentelemetry import trace

from rag_engine import graph_repository
from rag_engine.errors import (
    GRAPH_MODEL_CODES,
    GRAPH_MODEL_REASONS,
    VALIDATION_REASONS,
    EngineError,
    GraphModelError,
)
from rag_engine.graph_models import ActiveGraphSource, GraphBuildRequest
from rag_engine.graph_query import aggregate_graph
from rag_engine.graph_repository import GraphRepository
from rag_engine.graph_retrieval import warm_retrieval_plans
from rag_engine.graph_sources import evidence_excerpt, read_active_sources
from rag_engine.graph_worker import safe_worker_diagnostic, sanitize_worker_diagnostic
from rag_engine.observability import (
    GRAPH_HEARTBEAT_RETRY,
    GRAPH_LEASE_LOST,
    Observability,
    failure_details,
    failure_result,
    stage,
)

logger = logging.getLogger("rag_engine.graph")
# 首次立即预热，此后定期复查：计划已缓存时每轮只是几次毫秒级的空结果执行；
# 重启、清缓存或新档位引起的编译在请求外完成（热点查询带 replan=skip，统计变化不再触发重编）。
PLAN_WARMUP_INTERVAL_SECONDS = 30
# 续期一时失败后的重试间隔；断开或被取消的连接已由驱动丢弃，下一次换连接。
HEARTBEAT_RETRY_SECONDS = 1


async def run_worker(payload, settings, remaining: float):
    process = None
    stage = "ENCODE_INPUT"
    try:
        config = settings.model_dump(mode="json")
        for name in ["qdrant_api_key", "qwen_api_key", "neo4j_password", "ocr_api_key"]:
            config[name] = getattr(settings, name).get_secret_value()
        raw = json.dumps({**payload, "settings": config}, ensure_ascii=False).encode()
        stage = "SPAWN"
        process = await asyncio.create_subprocess_exec(
            sys.executable,
            "-m",
            "rag_engine.graph_worker",
            stdin=asyncio.subprocess.PIPE,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.DEVNULL,
            env={**os.environ, "OPENBLAS_NUM_THREADS": "1", "OMP_NUM_THREADS": "1"},
        )
        stage = "COMMUNICATE"
        async with asyncio.timeout(remaining):
            stdout, _ = await process.communicate(raw)
        stdout_bytes = len(stdout) if type(stdout) is bytes else 0
        if process.returncode != 0 or type(stdout) is not bytes or stdout_bytes > 65536:
            returncode = process.returncode
            safe_returncode = (
                returncode if type(returncode) is int and abs(returncode) <= 2_147_483_647 else None
            )
            signal = -safe_returncode if safe_returncode is not None and -128 <= safe_returncode < 0 else 0
            logger.warning(
                "rag_graph_worker_process_failed stage=%s returncode=%s signal=%s stdout_bytes=%s",
                stage,
                safe_returncode,
                signal,
                stdout_bytes,
            )
            raise EngineError("GRAPH_BUILD_FAILED")
        stage = "DECODE_OUTPUT"
        result = json.loads(stdout)
        if not isinstance(result, dict):
            raise EngineError("GRAPH_BUILD_FAILED")
        if "error" in result:
            code = result["error"]
            extraction_codes = {
                "GRAPH_EXTRACTION_INVALID",
                "GRAPH_EXTRACTION_UNGROUNDED",
                "GRAPH_EXTRACTION_LIMIT",
            }
            allowed = (
                {"GRAPH_BUILD_FAILED"}
                | extraction_codes
                | GRAPH_MODEL_CODES
                | {
                    "GRAPH_SOURCE_CHANGED",
                    "GRAPH_CONTENT_LIMIT",
                    "GRAPH_READBACK_FAILED",
                    "GRAPH_NOT_CONFIGURED",
                }
            )
            if type(code) is not str or code not in allowed:
                raise EngineError("GRAPH_BUILD_FAILED")
            diagnostic = sanitize_worker_diagnostic(result.get("diagnostic"))
            if diagnostic is not None:
                logger.warning(
                    "rag_graph_worker_diagnostic data=%s", json.dumps(diagnostic, separators=(",", ":"))
                )
            reason = result.get("reason")
            model_reason = (
                code in GRAPH_MODEL_CODES
                and type(reason) is str
                and reason in GRAPH_MODEL_REASONS
                and GraphModelError(reason).code == code
            )
            extraction_reason = (
                code in extraction_codes
                and type(reason) is str
                and reason in VALIDATION_REASONS - GRAPH_MODEL_REASONS
            )
            if model_reason or extraction_reason:
                source_hash = result.get("sourceHash")
                event = "rag_graph_model_failed" if model_reason else "rag_graph_validation_failed"
                if type(source_hash) is str and re.fullmatch(r"[0-9a-f]{64}", source_hash):
                    logger.warning("%s code=%s reason=%s source_hash=%s", event, code, reason, source_hash)
                else:
                    logger.warning("%s code=%s reason=%s", event, code, reason)
            elif code in GRAPH_MODEL_CODES:
                logger.warning("rag_graph_model_failed code=%s", code)
            raise EngineError(code)
        stage = "VALIDATE_RESULT"
        counts = result["result"]
        if (
            not isinstance(counts, dict)
            or set(counts) != {"processedDocumentCount", "nodeCount", "edgeCount"}
            or any(type(value) is not int or value < 0 for value in counts.values())
        ):
            raise EngineError("GRAPH_BUILD_FAILED")
        return counts
    except TimeoutError as error:
        logger.warning(
            "rag_graph_parent_failed data=%s",
            json.dumps(safe_worker_diagnostic(error, stage), separators=(",", ":")),
        )
        raise EngineError("GRAPH_BUILD_TIMEOUT", 504) from error
    except EngineError:
        raise
    except Exception as error:
        logger.warning(
            "rag_graph_parent_failed data=%s",
            json.dumps(safe_worker_diagnostic(error, stage), separators=(",", ":")),
        )
        raise EngineError("GRAPH_BUILD_FAILED") from error
    finally:
        primary = sys.exception()
        if process is not None and process.returncode is None:
            cleanup_failed = False
            try:
                process.kill()
            except ProcessLookupError:
                pass
            except BaseException as error:
                cleanup_failed = True
                logger.warning(
                    "rag_graph_parent_cleanup_failed data=%s",
                    json.dumps(safe_worker_diagnostic(error, "PROCESS_CLEANUP"), separators=(",", ":")),
                )
            try:
                async with asyncio.timeout(3):
                    await process.wait()
            except BaseException as error:
                cleanup_failed = True
                logger.warning(
                    "rag_graph_parent_cleanup_failed data=%s",
                    json.dumps(safe_worker_diagnostic(error, "PROCESS_CLEANUP"), separators=(",", ":")),
                )
            if primary is None and cleanup_failed:
                raise EngineError("GRAPH_BUILD_FAILED")


class GraphManager:
    def __init__(self, settings, client, repository=None, *, observability=None):
        self.settings, self.client = settings, client
        self.owner = str(uuid.uuid4())
        self.repository = repository or GraphRepository(settings, self.owner)
        self.tasks = []
        self.plan_warmup = None
        # 本进程提交新任务后唤醒空闲 pump，不必等满空闲间隔。
        self.wakeup = asyncio.Event()
        self._started = False
        self.observability = observability or Observability(settings)
        self.submission_contexts = {}
        self.repository.on_terminal = self.report_terminal

    def report_terminal(self, build_id, result):
        submitted = self.submission_contexts.pop(build_id, None)
        with (
            self.observability.activate(),
            self.observability.operation(
                "graph_build", root=True, links=([submitted] if submitted else [])
            ) as observed,
        ):
            observed.result = result

    def is_ready(self):
        return (
            self._started
            and len(self.tasks) == 2
            and all(not task.done() and not task.cancelling() for task in self.tasks)
        )

    async def start(self):
        self._started = False
        await self.repository.start()
        self.tasks = [asyncio.create_task(self.heartbeat()), asyncio.create_task(self.pump())]
        if self.settings.graph_retrieval_enabled:
            # 尽力而为的性能保障，不计入就绪任务；预热失败时请求仍按原预算编译，超时即降级。
            self.plan_warmup = asyncio.create_task(self.warm_plans())
        self._started = True

    async def wait_unready(self):
        """等到心跳或领取任务有一个结束；两个都不会正常结束，结束就是图谱停了。"""
        await asyncio.wait(self.tasks, return_when=asyncio.FIRST_COMPLETED)

    def background(self):
        return [*self.tasks, *([self.plan_warmup] if self.plan_warmup else [])]

    def cancel_tasks(self):
        """叫停后台任务，每次启动只叫停一回：它们收尾时要杀子进程、标记任务结束，再取消一次会打断收尾。

        叫停过没有只看 _started，不从任务的状态推断：心跳可能因为别的原因结束，构建超时的那一刻
        cancelling() 也不为零，都会让人误以为已经叫停。
        """
        if self._started:
            self._started = False
            for task in self.background():
                if task is not asyncio.current_task():
                    task.cancel()

    async def stop_tasks(self):
        self.cancel_tasks()
        if tasks := self.background():
            await asyncio.wait(tasks)
        self.plan_warmup = None

    async def reset(self):
        """等旧任务收尾完，归还旧租约并换新身份；之后可以重新 start，驱动沿用。

        换身份是为了隔开旧写入：旧身份没提交完的事务过不了 lock() 的 owner 核对。
        """
        await self.stop_tasks()
        with contextlib.suppress(Exception):
            await self.repository.release_lease()
        self.owner = self.repository.owner = str(uuid.uuid4())

    async def stop(self):
        await self.stop_tasks()
        # 尽力归还租约并关闭驱动，启动没成功也可能已拿到租约；数据库不可达时不拖住应用关闭。
        with contextlib.suppress(Exception):
            await self.repository.stop()

    async def warm_plans(self):
        while True:
            try:
                await warm_retrieval_plans(self.repository)
            except Exception:
                # 不记录驱动异常正文；下一周期重试。
                logger.warning("rag_graph_plan_warmup_failed code=GRAPH_STORE_UNAVAILABLE")
            await asyncio.sleep(PLAN_WARMUP_INTERVAL_SECONDS)

    async def heartbeat(self):
        loop = asyncio.get_running_loop()
        lease = self.settings.graph_lease_seconds
        # 本地估计的租约截止从最近一次成功申请或续期的发出时刻起算；数据库 leaseUntil 才是权威。
        renewed_at = self.repository.leased_at
        try:
            while True:
                await asyncio.sleep(lease / 3)
                while True:
                    sent_at = loop.time()
                    try:
                        await self.repository.heartbeat()
                    except EngineError:
                        # 数据库确认租约已不是自己的，重试没有意义。
                        raise
                    except Exception as error:
                        # 其余都可能是一时的：连接断开、没有回应，或语句慢了被服务端先掐掉。
                        # 来不及在租约到期前完成下一次尝试就按失租处理，不越过租约继续认为自己在线。
                        limit = (
                            self.settings.graph_query_timeout_seconds + graph_repository.CLIENT_GRACE_SECONDS
                        )
                        if loop.time() + HEARTBEAT_RETRY_SECONDS + limit >= renewed_at + lease:
                            raise
                        logger.warning(GRAPH_HEARTBEAT_RETRY, extra=failure_details(error))
                        await asyncio.sleep(HEARTBEAT_RETRY_SECONDS)
                        continue
                    renewed_at = sent_at
                    break
        except asyncio.CancelledError:
            raise
        except Exception as error:
            # 租约失效立即取消构建子进程；发布事务另有 owner/lease fencing。重新申请由看守负责。
            self.cancel_tasks()
            logger.error(GRAPH_LEASE_LOST, extra=failure_details(error))

    async def idle_wait(self):
        # 每轮领取都是一次 Neo4j 写事务（worker 锁计数）；空闲间隔过短会在 NAS 机械盘上形成持续小写入。
        # 先等待再清除：等待期间到达的唤醒不会丢失，清除后紧接着的一轮领取会取到已持久化的新任务。
        with contextlib.suppress(TimeoutError):
            async with asyncio.timeout(self.settings.graph_idle_poll_seconds):
                await self.wakeup.wait()
        self.wakeup.clear()

    async def pump(self):
        # run_worker 杀子进程时会吞掉取消、照报构建自己的错误；被取消过就不再领下一个任务。
        while not asyncio.current_task().cancelling():
            try:
                claimed = await self.repository.claim()
                if claimed is None:
                    with contextlib.suppress(Exception):
                        await self.repository.cleanup_pending()
                    await self.idle_wait()
                    continue
                job = claimed["job"]
                submitted = self.submission_contexts.pop(job["buildId"], None)
                with (
                    self.observability.activate(),
                    self.observability.operation(
                        "graph_build", root=True, links=([submitted] if submitted else [])
                    ) as observed,
                ):
                    phase = "WORKER_RUN"
                    try:
                        deadline = asyncio.get_running_loop().time() + claimed["remaining"]
                        with stage("worker_run"):
                            async with asyncio.timeout_at(deadline):
                                counts = await run_worker(
                                    {
                                        "buildId": job["buildId"],
                                        "tenant": job["tenant"],
                                        "request": json.loads(job["requestJson"]),
                                    },
                                    self.settings,
                                    claimed["remaining"],
                                )
                        phase = "SOURCE_RECHECK"
                        request = GraphBuildRequest.model_validate_json(job["requestJson"])
                        with stage("source_recheck"):
                            async with asyncio.timeout_at(deadline):
                                await read_active_sources(
                                    request.activeSources,
                                    job["tenant"],
                                    request.knowledgeBase,
                                    self.settings,
                                    self.client,
                                )
                        phase = "PUBLISH"
                        with stage("publish"):
                            async with asyncio.timeout_at(deadline):
                                await self.repository.publish(job, counts)
                    except asyncio.CancelledError:
                        observed.result = "cancelled"
                        with contextlib.suppress(Exception):
                            await self.repository.finish_failed(job, "GRAPH_WORKER_STOPPED", cancelled=True)
                        raise
                    except Exception as error:
                        observed.result = failure_result(error)
                        if not isinstance(error, EngineError):
                            logger.warning(
                                "rag_graph_parent_stage_failed data=%s",
                                json.dumps(safe_worker_diagnostic(error, phase), separators=(",", ":")),
                            )
                        code = (
                            error.code
                            if isinstance(error, EngineError)
                            else (
                                "GRAPH_BUILD_TIMEOUT"
                                if isinstance(error, TimeoutError)
                                else "GRAPH_BUILD_FAILED"
                            )
                        )
                        with contextlib.suppress(Exception):
                            await self.repository.finish_failed(job, code)
                        logger.warning("rag_graph_build_failed code=%s", code)
                    with contextlib.suppress(Exception):
                        await self.repository.cleanup(job)
            except asyncio.CancelledError:
                raise
            except Exception:
                logger.warning("rag_graph_scheduler_failed code=GRAPH_STORE_UNAVAILABLE")
                await asyncio.sleep(1)

    async def submit(self, tenant, request):
        # 身份先检验，再入持久队列。等待和后台构建不能当作完成回执。
        async with asyncio.timeout(self.settings.graph_query_timeout_seconds):
            if request.submissionKey:
                replay = await self.repository.replay_submission(tenant, request)
                if replay is not None:
                    return replay
            await read_active_sources(
                request.activeSources, tenant, request.knowledgeBase, self.settings, self.client
            )
            # 来源读取期间也可能失去 worker；仍有剩余 DB lease 不代表调度 task 活跃。
            if not self.is_ready():
                raise EngineError("GRAPH_WORKER_UNAVAILABLE", 503)
            result = await self.repository.submit(tenant, request, str(uuid.uuid4()))
            if result.status == "QUEUED":
                self.wakeup.set()
            context = trace.get_current_span().get_span_context()
            if context.is_valid and result.status in {"QUEUED", "RUNNING"}:
                # 只保留本进程有界排队任务的关联；重启恢复任务没有提交link。
                if len(self.submission_contexts) < self.settings.graph_queue_size + 1:
                    self.submission_contexts.setdefault(result.buildId, context)
            return result

    async def query(self, tenant, request):
        async with asyncio.timeout(self.settings.graph_query_timeout_seconds):
            await read_active_sources(
                request.activeSources, tenant, request.knowledgeBase, self.settings, self.client
            )
            if request.nodeType not in {None, "", "ENTITY"}:
                rows, entities, truncated = [], [], False
            else:
                rows, entities, truncated = await self.repository.graph_rows(tenant, request)
            identities = {source.pointId: source for source in request.activeSources}
            returned = {}
            for row in rows + entities:
                try:
                    actual = ActiveGraphSource(
                        **{key: row["source"][key] for key in ActiveGraphSource.model_fields}
                    )
                    if actual != identities.get(actual.pointId):
                        raise ValueError()
                    returned[actual.pointId] = actual
                except (ValueError, KeyError, TypeError) as error:
                    raise EngineError("GRAPH_SOURCE_CHANGED", 409) from error
            verified = await read_active_sources(
                list(returned.values()), tenant, request.knowledgeBase, self.settings, self.client
            )
            current_sources = {value.identity.pointId: value for value in verified}
            for row in rows + entities:
                current = current_sources[row["source"]["pointId"]]
                terms = [row["subjectName"]]
                if "objectName" in row:
                    terms.append(row["objectName"])
                row["source"] = {**current.provenance, **evidence_excerpt(current.content, terms)}
            result = aggregate_graph(
                rows,
                entities,
                request.knowledgeBase,
                request.viewMode,
                request.limit,
                self.settings.graph_max_edges,
                tenant,
            )
            result["truncated"] |= truncated
            build = await self.repository.status(tenant, request.knowledgeBase)
            result["build"] = build.model_dump() if build else None
            if len(json.dumps(result, ensure_ascii=False).encode()) > 8 * 1024 * 1024:
                raise EngineError("GRAPH_RESPONSE_TOO_LARGE")
            return result
