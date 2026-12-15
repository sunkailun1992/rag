"""图谱启动失败后的进程内退避重试：真实 lifespan 与 ASGI 请求，数据库为合成边界。"""

import asyncio
import json
import re
import secrets

import httpx
import pytest
from conftest import auth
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
        self.owners = []
        # 第二次启动先停在这里，断言才能稳定落在“重试期间”。
        self.second_start = asyncio.Event()
        self.release = asyncio.Event()
        self.fail_heartbeat = asyncio.Event()

    async def start(self):
        self.starts += 1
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
        return repository

    monkeypatch.setattr(graph_jobs, "GraphRepository", create)
    monkeypatch.setattr(graph_start, "START_BACKOFF_SECONDS", backoff)
    return create_app(settings, transport=httpx.MockTransport(lambda _request: httpx.Response(200, json={})))


def graph_failures(caplog):
    return [
        json.loads(record.getMessage())["diagnostic"]
        for record in caplog.records
        if "rag_graph_failed" in record.getMessage()
    ]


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
            async with asyncio.timeout(3):
                while (await client.get("/health")).status_code != 200:
                    await asyncio.sleep(0.01)
            response = await client.post("/v1/graphs/builds", headers=auth(graph_settings), json=BUILD)
            assert response.status_code == 200 and response.json()["status"] == "QUEUED"
    assert repository.starts == 6
    # 同一个 owner 贯穿重试：上次已拿到的租约能直接续上。
    assert len(repository.owners) == 1

    failures = graph_failures(caplog)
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
    assert len(graph_failures(caplog)) == 1


@pytest.mark.asyncio
async def test_lease_loss_after_a_successful_start_is_not_retried(graph_settings, monkeypatch):
    graph_settings.graph_lease_seconds = 0.03
    repository = Repository()
    app = graph_app(graph_settings, repository, monkeypatch)
    # 只有受控重启才重新走启动租约（0.3.0 起的 fail-stop 约定），退避重试不介入。
    async with app.router.lifespan_context(app):
        async with httpx.AsyncClient(transport=httpx.ASGITransport(app), base_url="http://test") as client:
            assert (await client.get("/health")).status_code == 200
            repository.fail_heartbeat.set()
            async with asyncio.timeout(3):
                while (await client.get("/health")).status_code != 503:
                    await asyncio.sleep(0.01)
            await asyncio.sleep(0.1)
            assert (await client.get("/health")).status_code == 503
    assert repository.starts == 1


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
