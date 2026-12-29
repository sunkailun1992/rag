"""图谱启动失败与运行中失租后的进程内恢复：真实 lifespan 与 ASGI 请求，数据库为合成边界。"""

import asyncio
import json
import re
import secrets

import httpx
import pytest
from conftest import WorkerInput, auth
from neo4j.exceptions import Neo4jError, ServiceUnavailable
from pydantic import SecretStr

from rag_engine import graph_jobs, graph_start
from rag_engine.app import create_app
from rag_engine.errors import EngineError
from rag_engine.graph_models import GraphBuild
from rag_engine.graph_repository import GraphRepository

PRIVATE = "SYNTHETIC_PRIVATE_START_FAILURE"
TIMED_OUT = "Neo.ClientError.Transaction.TransactionTimedOutClientConfiguration"
UNAUTHORIZED = "Neo.ClientError.Security.Unauthorized"
BUILD = {"knowledgeBase": "general", "activeSources": []}


def server_error(code):
    return Neo4jError._hydrate_neo4j(code=code, message=PRIVATE)


class Repository:
    """按顺序给出每次启动的结果：(阶段, 异常) 为失败，None 为成功。"""

    def __init__(self, *outcomes, stop_error=None):
        self.outcomes = list(outcomes)
        self.stop_error = stop_error
        self.start_stage = "schema"
        self.starts = self.stops = 0
        self.owner, self.owners = None, []
        # 第二次启动先停在这里，断言才能稳定落在“重试期间”。
        self.second_start = asyncio.Event()
        self.release = asyncio.Event()
        self.fail_heartbeat = asyncio.Event()

    async def start(self):
        self.starts += 1
        self.leased_at = asyncio.get_running_loop().time()
        if self.starts == 2:
            self.second_start.set()
            await self.release.wait()
        outcome = self.outcomes.pop(0) if self.outcomes else None
        if outcome:
            self.start_stage, error = outcome
            raise error

    async def stop(self):
        self.stops += 1
        if self.stop_error:
            raise self.stop_error

    async def heartbeat(self):
        await self.fail_heartbeat.wait()
        self.fail_heartbeat.clear()
        raise ServiceUnavailable(PRIVATE)

    async def claim(self):
        await asyncio.Event().wait()

    async def submit(self, _tenant, request, build_id):
        return GraphBuild(
            buildId=build_id,
            knowledgeBase=request.knowledgeBase,
            status="QUEUED",
            documentCount=0,
            processedDocumentCount=0,
            nodeCount=0,
            edgeCount=0,
        )


class LeasedRepository(Repository):
    """在租约下跑建图任务的合成数据库：按发生顺序记下启动、收尾与归还租约。"""

    def __init__(self, *outcomes, builds=0, remaining=60, **options):
        super().__init__(*outcomes, **options)
        # 还在排队的任务数，以及每个任务剩下的构建时间（秒）。
        self.builds, self.remaining = builds, remaining
        self.events = []
        # 图谱开着就一直有预热在跑，和建图没有先后关系，单独记。
        self.warmups = []

    async def start(self):
        self.events.append(("start", self.owner))
        await super().start()

    async def claim(self):
        if not self.builds:
            await asyncio.Event().wait()
        self.builds -= 1
        return {
            "job": {"buildId": "synthetic-build", "tenant": "synthetic", "requestJson": "{}"},
            "remaining": self.remaining,
        }

    async def finish_failed(self, _job, code, **_options):
        # 真实实现是一次数据库往返：被打断就记不上。
        await asyncio.sleep(0.01)
        self.events.append(("finish", code))

    async def release_lease(self):
        self.events.append(("release", self.owner))

    async def warm_plan(self, _query, **_params):
        self.warmups.append("started")
        try:
            await asyncio.Event().wait()
        finally:
            self.warmups.append("stopped")


@pytest.fixture
def graph_settings(settings):
    settings.graph_enabled = True
    settings.neo4j_url = "bolt://graph.example.test:7687"
    settings.neo4j_password = SecretStr(secrets.token_urlsafe(16))
    settings.qdrant_warmup_seconds = 0
    return settings


def graph_app(settings, repository, monkeypatch, *, backoff=0.01):
    def create(_settings, owner):
        repository.owners.append(owner)
        repository.owner = owner
        return repository

    monkeypatch.setattr(graph_jobs, "GraphRepository", create)
    monkeypatch.setattr(graph_start, "START_BACKOFF_SECONDS", backoff)
    return create_app(settings, transport=httpx.MockTransport(lambda _request: httpx.Response(200, json={})))


def diagnostics(caplog, event):
    return [
        json.loads(record.getMessage())["diagnostic"]
        for record in caplog.records
        if event in record.getMessage()
    ]


async def wait_for_health(client, status):
    async with asyncio.timeout(3):
        while (await client.get("/health")).status_code != status:
            await asyncio.sleep(0.01)


@pytest.mark.asyncio
async def test_failed_start_is_retried_until_the_graph_is_ready(graph_settings, monkeypatch, caplog):
    repository = Repository(
        ("schema", ServiceUnavailable(PRIVATE)),
        ("lease", server_error(TIMED_OUT)),
        ("lease", EngineError("GRAPH_WORKER_ALREADY_RUNNING", 503)),
        ("lease", server_error(UNAUTHORIZED)),
        ("recover", ValueError(PRIVATE)),
    )
    app = graph_app(graph_settings, repository, monkeypatch)
    async with app.router.lifespan_context(app):
        async with asyncio.timeout(3):
            await repository.second_start.wait()
        async with httpx.AsyncClient(transport=httpx.ASGITransport(app), base_url="http://test") as client:
            # 重试期间：就绪探针不放行，需要图谱的请求明确报“图谱暂不可用”；检索拿不到图谱，照常降级。
            assert (await client.get("/health")).status_code == 503
            response = await client.post("/v1/graphs/builds", headers=auth(graph_settings), json=BUILD)
            assert response.status_code == 503
            assert response.json() == {"error": {"code": "GRAPH_WORKER_UNAVAILABLE"}}
            assert app.state.graph is None

            repository.release.set()
            await wait_for_health(client, 200)
            response = await client.post("/v1/graphs/builds", headers=auth(graph_settings), json=BUILD)
            assert response.status_code == 200 and response.json()["status"] == "QUEUED"
    assert repository.starts == 6
    # 同一个 owner 贯穿重试：上次已拿到的租约能直接续上。
    assert len(repository.owners) == 1

    failures = diagnostics(caplog, "rag_graph_failed")
    expected = [
        ("GRAPH_STORE_UNAVAILABLE", "schema", "ServiceUnavailable", "-"),
        ("GRAPH_STORE_UNAVAILABLE", "lease", "ClientError", TIMED_OUT),
        ("GRAPH_WORKER_ALREADY_RUNNING", "lease", "EngineError", "-"),
        ("GRAPH_STORE_UNAVAILABLE", "lease", "ClientError", UNAUTHORIZED),
        ("GRAPH_STORE_UNAVAILABLE", "recover", "UnexpectedError", "-"),
    ]
    assert len(failures) == len(expected)
    for line, (code, stage, kind, neo4j_code) in zip(failures, expected, strict=True):
        assert re.fullmatch(
            rf"rag_graph_failed code={code} stage={stage} class={kind} "
            rf"neo4j_code={re.escape(neo4j_code)} retry_in_ms=\d+",
            line,
        )
    assert PRIVATE not in caplog.text


@pytest.mark.asyncio
async def test_shutdown_ends_a_pending_retry(graph_settings, monkeypatch, caplog):
    # 关闭时数据库可能仍不可达，释放租约也会失败。
    unavailable = ServiceUnavailable(PRIVATE)
    repository = Repository(("schema", unavailable), stop_error=unavailable)
    app = graph_app(graph_settings, repository, monkeypatch, backoff=30)
    async with app.router.lifespan_context(app):
        assert repository.starts == 1
    # 不再重试；即使启动没成功也尝试释放可能已拿到的租约并关闭驱动，失败不影响应用关闭。
    assert (repository.starts, repository.stops) == (1, 1)
    assert asyncio.all_tasks() == {asyncio.current_task()}
    assert len(diagnostics(caplog, "rag_graph_failed")) == 1


@pytest.mark.asyncio
async def test_lost_lease_is_reacquired_in_process_with_a_new_owner(graph_settings, monkeypatch, caplog):
    graph_settings.graph_lease_seconds = 0.03
    repository = LeasedRepository(None, ("schema", ServiceUnavailable(PRIVATE)))
    app = graph_app(graph_settings, repository, monkeypatch)
    async with app.router.lifespan_context(app):
        manager = app.state.graph
        async with httpx.AsyncClient(transport=httpx.ASGITransport(app), base_url="http://test") as client:
            assert (await client.get("/health")).status_code == 200
            repository.fail_heartbeat.set()
            async with asyncio.timeout(3):
                await repository.second_start.wait()
            # 重新申请期间：就绪探针与图谱接口都不放行；检索的图扩展只读，继续用同一个管理者和驱动。
            assert (await client.get("/health")).status_code == 503
            response = await client.post("/v1/graphs/builds", headers=auth(graph_settings), json=BUILD)
            assert response.status_code == 503
            assert response.json() == {"error": {"code": "GRAPH_WORKER_UNAVAILABLE"}}
            assert app.state.graph is manager

            repository.release.set()
            await wait_for_health(client, 200)
            response = await client.post("/v1/graphs/builds", headers=auth(graph_settings), json=BUILD)
            assert response.status_code == 200 and response.json()["status"] == "QUEUED"
    # 先归还旧租约，再用同一个新身份重试到成功：旧身份残留的写入过不了事务里的 owner 核对。
    old, new = repository.owners[0], manager.owner
    assert new != old
    assert repository.events == [("start", old), ("release", old), ("start", new), ("start", new)]
    recovered = diagnostics(caplog, "rag_graph_worker_recovered")
    assert len(recovered) == 1
    assert re.fullmatch(r"rag_graph_worker_recovered down_ms=\d+ attempts=2", recovered[0])
    assert PRIVATE not in caplog.text


@pytest.mark.asyncio
async def test_recovery_lets_the_running_build_close_before_reacquiring(graph_settings, monkeypatch):
    graph_settings.graph_lease_seconds = 0.03
    repository = LeasedRepository(builds=1)
    building = asyncio.Event()

    async def run_worker(*_arguments):
        building.set()
        try:
            await asyncio.Event().wait()
        finally:
            # 真实实现在这里杀掉子进程并等它退出；被第二次取消打断就记不上。
            await asyncio.sleep(0.01)
            repository.events.append(("worker", "stopped"))

    monkeypatch.setattr(graph_jobs, "run_worker", run_worker)
    app = graph_app(graph_settings, repository, monkeypatch)
    async with app.router.lifespan_context(app):
        async with asyncio.timeout(3):
            await building.wait()
            repository.fail_heartbeat.set()
            await repository.second_start.wait()
        old = repository.owners[0]
        assert repository.events == [
            ("start", old),
            ("worker", "stopped"),
            ("finish", "GRAPH_WORKER_STOPPED"),
            ("release", old),
            ("start", app.state.graph.owner),
        ]


@pytest.mark.asyncio
async def test_build_loop_that_stops_on_its_own_is_restarted(graph_settings, monkeypatch):
    repository = LeasedRepository()
    repository.release.set()
    app = graph_app(graph_settings, repository, monkeypatch)
    async with app.router.lifespan_context(app):
        async with httpx.AsyncClient(transport=httpx.ASGITransport(app), base_url="http://test") as client:
            _heartbeat, pump = app.state.graph.tasks
            pump.cancel()
            async with asyncio.timeout(3):
                await repository.second_start.wait()
            await wait_for_health(client, 200)
    assert repository.starts == 2


@pytest.mark.asyncio
async def test_build_loop_is_stopped_even_if_the_heartbeat_ended_without_stopping_it(graph_settings):
    # 心跳判丢时会叫停领取循环；它要是因为别的原因结束，就得由恢复来叫停，不然恢复和关应用都会一直等。
    manager = graph_jobs.GraphManager(graph_settings, None, LeasedRepository())
    await manager.start()
    heartbeat, pump = manager.tasks
    heartbeat.cancel()
    await manager.wait_unready()
    resetting = asyncio.create_task(manager.reset())
    await asyncio.wait({resetting}, timeout=1)
    assert resetting.done() and pump.done()


@pytest.mark.asyncio
async def test_recovery_keeps_a_single_plan_warmup(graph_settings, monkeypatch):
    graph_settings.graph_lease_seconds = 0.03
    graph_settings.graph_retrieval_enabled = True
    repository = LeasedRepository()
    repository.release.set()
    app = graph_app(graph_settings, repository, monkeypatch)
    async with app.router.lifespan_context(app):
        async with asyncio.timeout(3):
            while repository.warmups.count("started") < 1:
                await asyncio.sleep(0.01)
            repository.fail_heartbeat.set()
            while repository.warmups.count("started") < 2:
                await asyncio.sleep(0.01)
        assert repository.warmups.count("stopped") == 1


@pytest.mark.asyncio
async def test_recovery_ends_a_build_loop_that_swallowed_its_cancellation(graph_settings, monkeypatch):
    graph_settings.graph_lease_seconds = 0.03
    repository = LeasedRepository(builds=1)
    building = asyncio.Event()

    async def run_worker(*_arguments):
        building.set()
        try:
            await asyncio.Event().wait()
        except asyncio.CancelledError:
            # 真实实现正在杀子进程时会吞掉取消、照报构建自己的错误；领取循环不能因此接着跑。
            raise EngineError("GRAPH_BUILD_TIMEOUT", 504) from None

    monkeypatch.setattr(graph_jobs, "run_worker", run_worker)
    app = graph_app(graph_settings, repository, monkeypatch)
    async with app.router.lifespan_context(app):
        async with asyncio.timeout(3):
            await building.wait()
            repository.fail_heartbeat.set()
            await repository.second_start.wait()
        old = repository.owners[0]
        assert repository.events == [
            ("start", old),
            ("finish", "GRAPH_BUILD_TIMEOUT"),
            ("release", old),
            ("start", app.state.graph.owner),
        ]


class StuckProcess:
    """从不自己结束的构建子进程；被杀以后等到 exited 才算退出，好让断言落在“正在杀它”的那一刻。"""

    returncode = None

    def __init__(self):
        self.killed, self.exited = asyncio.Event(), asyncio.Event()
        # 没有数据也没有结尾的标准输出：读第一行就一直等着。
        self.stdin, self.stdout = WorkerInput(), asyncio.StreamReader()

    def kill(self):
        self.killed.set()

    async def wait(self):
        await self.exited.wait()
        self.returncode = -9


@pytest.mark.asyncio
async def test_shutdown_while_a_timed_out_build_is_killed_claims_no_more_work(graph_settings, monkeypatch):
    process = StuckProcess()

    async def spawn(*_arguments, **_options):
        return process

    monkeypatch.setattr(graph_jobs.asyncio, "create_subprocess_exec", spawn)
    repository = LeasedRepository(builds=2, remaining=0.05)
    manager = graph_jobs.GraphManager(graph_settings, None, repository)
    await manager.start()
    async with asyncio.timeout(3):
        await process.killed.wait()
    stopping = asyncio.create_task(manager.stop())
    # 关闭先走到“等任务结束”，子进程这时才退出。
    await asyncio.sleep(0)
    process.exited.set()
    await asyncio.wait({stopping}, timeout=1)
    # 排队的下一个任务没有被领走：领走就会开始付费的模型调用。
    assert repository.builds == 1
    assert stopping.done()


@pytest.mark.asyncio
async def test_shutdown_during_recovery_leaves_nothing_running(graph_settings, monkeypatch):
    graph_settings.graph_lease_seconds = 0.03
    # 关闭时数据库仍不可达，归还租约也会失败。
    repository = LeasedRepository(stop_error=ServiceUnavailable(PRIVATE))
    app = graph_app(graph_settings, repository, monkeypatch)
    async with app.router.lifespan_context(app):
        repository.fail_heartbeat.set()
        async with asyncio.timeout(3):
            await repository.second_start.wait()
    assert (repository.starts, repository.stops) == (2, 1)
    assert asyncio.all_tasks() == {asyncio.current_task()}


@pytest.mark.asyncio
@pytest.mark.parametrize(
    ("failing_call", "stage"), [(1, "schema"), (10, "schema"), (11, "lease"), (12, "recover")]
)
async def test_repository_names_the_start_step_that_failed(graph_settings, monkeypatch, failing_call, stage):
    repository = GraphRepository(graph_settings, "synthetic-owner")
    calls = 0

    async def rows(_query, **_params):
        nonlocal calls
        calls += 1
        if calls == failing_call:
            raise ServiceUnavailable(PRIVATE)
        return [{"key": "worker"}]

    monkeypatch.setattr(repository, "rows", rows)
    try:
        with pytest.raises(ServiceUnavailable):
            await repository.start()
    finally:
        await repository.driver.close()
    assert repository.start_stage == stage


@pytest.mark.asyncio
async def test_repository_notes_when_it_requested_the_lease(graph_settings, monkeypatch):
    repository = GraphRepository(graph_settings, "synthetic-owner")
    loop, sent = asyncio.get_running_loop(), []

    async def rows(_query, **_params):
        sent.append(loop.time())
        await asyncio.sleep(0.001)
        return [{"key": "worker"}]

    monkeypatch.setattr(repository, "rows", rows)
    try:
        await repository.start()
    finally:
        await repository.driver.close()
    # 数据库从租约语句（第 11 条）起算；之后还有一条恢复语句，不能等它做完才起算。
    last_schema, lease = sent[9:11]
    assert last_schema < repository.leased_at <= lease


def test_backoff_doubles_up_to_a_minute_with_full_jitter(monkeypatch):
    bounds = []

    def uniform(low, high):
        bounds.append((low, high))
        return high

    monkeypatch.setattr(graph_start.random, "uniform", uniform)
    assert [graph_start.start_backoff_seconds(attempt) for attempt in (1, 2, 3, 6, 7, 5000)] == [
        1,
        2,
        4,
        32,
        60,
        60,
    ]
    assert {low for low, _high in bounds} == {0}
