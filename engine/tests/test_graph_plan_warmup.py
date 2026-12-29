"""图扩展与图谱页的查询计划在请求外预热：占位参数实际执行一次（匹配不到任何数据），编译与首次执行都不占
请求的时限；热点查询带 replan=skip，图数据统计变化不在请求里重编。检索的语句每轮复查；图谱页的语句只在启动后和
数据库断过之后各预热一次，图谱数据也在那时读进数据库的内存。失败只记录固定诊断并下轮重试。"""

import asyncio
import json
import logging
import re

import pytest
from conftest import eventually, settle
from neo4j.exceptions import ServiceUnavailable
from test_graph import source

from rag_engine import graph_jobs, graph_repository
from rag_engine.graph_jobs import GraphManager
from rag_engine.graph_models import GraphQueryRequest
from rag_engine.graph_repository import (
    LOAD_GRAPH_QUERIES,
    PAGE_EDGES_QUERY,
    PAGE_ENTITIES_QUERY,
    PLAN_WARMUP_TIMEOUT_SECONDS,
    GraphRepository,
)
from rag_engine.graph_retrieval import (
    NEIGHBOR_QUERY,
    PUBLICATION_QUERY,
    page_warmup_statements,
    plan_warmup_statements,
    warm_page_plans,
    warm_retrieval_plans,
)

PRIVATE = "SYNTHETIC_PRIVATE_PLAN_FAILURE"
RETRIEVAL, PAGE = plan_warmup_statements(), page_warmup_statements()


class Repository:
    """合成数据库：记下预热过的语句和读图谱数据的次数；两件事都可以先失败几次。"""

    def __init__(self, *, plan_failures=0, load_failures=0):
        self.plan_failures, self.load_failures = plan_failures, load_failures
        self.calls, self.loads = [], 0
        self.fail_heartbeat = asyncio.Event()

    def rounds(self, statements):
        """这一组语句从头到尾预热过几遍。"""
        return self.calls.count(statements[-1])

    async def start(self):
        # 离到期还早：续期失败只该重试，不看这台机器跑得快慢。
        self.leased_at = asyncio.get_running_loop().time() + 3600

    async def stop(self):
        pass

    async def heartbeat(self):
        await self.fail_heartbeat.wait()
        self.fail_heartbeat.clear()
        raise ServiceUnavailable(PRIVATE)

    async def claim(self):
        await asyncio.Event().wait()

    async def warm_plan(self, query, **params):
        if self.plan_failures:
            self.plan_failures -= 1
            raise ServiceUnavailable(PRIVATE)
        self.calls.append((query, params))

    async def load_graph(self):
        self.loads += 1
        if self.load_failures:
            self.load_failures -= 1
            raise ServiceUnavailable(PRIVATE)


def test_hot_graph_queries_keep_cached_plans_when_graph_statistics_change():
    # 上传/删除文档会改变图统计；Neo4j 判定计划过期后在下一次查询里重编，NAS 实测 330–390 ms，
    # 落在请求里就超出 0.4 秒局部预算。replan=skip 继续用已缓存计划，只有缓存缺失时编译，由预热承担。
    for query in (NEIGHBOR_QUERY, PUBLICATION_QUERY, PAGE_EDGES_QUERY, PAGE_ENTITIES_QUERY):
        assert query.lstrip().startswith("CYPHER replan=skip\n")
        assert query.count("CYPHER") == 1


def _bucket(size: int) -> int:
    # Neo4j 5.26 计划缓存的大小档位（2026-11-20 NAS 实测）：列表按元素个数、
    # 顶层字符串按长度，均为 1、2–10、11–100。更大的两档按同样的十倍规律推算，没有实测过。
    return next(limit for limit in (1, 10, 100, 1000, 10000) if size <= limit)


def assert_placeholder_scope(statements):
    # 占位范围含真实租户/知识库不允许的字符，永远匹配不到任何租户数据。
    for _, params in statements:
        assert 1 <= len(params["tenant"]) <= 64 and 1 <= len(params["kb"]) <= 64
        assert not re.fullmatch(r"[A-Za-z0-9_-]{1,64}", params["tenant"])
        assert not re.fullmatch(r"[A-Za-z0-9_-]{1,64}", params["kb"])


def test_warmup_covers_every_tenant_kb_and_list_size_bucket_combination():
    # tenant 与 kb 都是 1–64 位，真实 kb 如 general（7 位）落在 2–10 档；只用 11 位占位范围预热时，
    # 真实请求一个计划也命不中，首次仍在 0.4 秒预算内现场编译。
    statements = plan_warmup_statements()
    every = {(t, k, s) for t in (1, 10, 100) for k in (1, 10, 100) for s in (1, 10, 100)}
    neighbor = {
        (_bucket(len(p["tenant"])), _bucket(len(p["kb"])), _bucket(len(p["seeds"])))
        for q, p in statements
        if q == NEIGHBOR_QUERY
    }
    publication = {
        (_bucket(len(p["tenant"])), _bucket(len(p["kb"])), _bucket(len(p["sources"])))
        for q, p in statements
        if q == PUBLICATION_QUERY
    }
    assert neighbor == every and publication == every
    assert len(statements) == 2 * len(every)
    assert_placeholder_scope(statements)


def test_page_warmup_covers_every_scope_and_source_count_bucket_of_both_statements():
    # 图谱页一次带上全部活动来源，最多 10000 项，比检索多两档。
    statements = page_warmup_statements()
    sizes = (1, 10, 100, 1000, 10000)
    every = {(t, k, s) for t in (1, 10, 100) for k in (1, 10, 100) for s in sizes}
    for page_query in (PAGE_EDGES_QUERY, PAGE_ENTITIES_QUERY):
        covered = {
            (_bucket(len(p["tenant"])), _bucket(len(p["kb"])), _bucket(len(p["allowed"])))
            for q, p in statements
            if q == page_query
        }
        assert covered == every
    assert len(statements) == 2 * len(every)
    assert_placeholder_scope(statements)


def test_warmup_runs_each_retrieval_query_for_every_list_size_bucket():
    statements = plan_warmup_statements()
    # 只 EXPLAIN 时首次真实执行仍要约 40 ms 编译执行部分；预热按请求原文实际执行。
    neighbor = [params for query, params in statements if query == NEIGHBOR_QUERY]
    publication = [params for query, params in statements if query == PUBLICATION_QUERY]
    assert len(statements) == len(neighbor) + len(publication)
    # 请求 seeds/excluded ≤100、sources ≤20。
    assert {len(params["seeds"]) for params in neighbor} == {1, 10, 100}
    assert all(len(params["excluded"]) == len(params["seeds"]) for params in neighbor)
    assert all(params["limit"] == 20 for params in neighbor)
    assert {len(params["sources"]) for params in publication} == {1, 10, 20}
    for params in neighbor:
        assert all(
            set(seed) == {"documentKey", "documentId", "pointId", "sourceKey"} for seed in params["seeds"]
        )
        assert all(isinstance(value, str) for seed in params["seeds"] for value in seed.values())
        assert all(isinstance(value, str) for value in params["excluded"])
    for params in publication:
        assert all(
            set(source) == {"documentKey", "documentId", "pointId", "sourceKey", "generation"}
            for source in params["sources"]
        )
        assert all(isinstance(value, str) for source in params["sources"] for value in source.values())
    assert all(
        isinstance(params["tenant"], str) and isinstance(params["kb"], str) for _, params in statements
    )


async def test_warm_plans_run_every_statement_in_order():
    repository = Repository()
    await warm_retrieval_plans(repository)
    assert repository.calls == plan_warmup_statements()
    repository.calls.clear()
    await warm_page_plans(repository)
    assert repository.calls == page_warmup_statements()


class RecordingDriver:
    def __init__(self):
        self.calls = []

    async def execute_query(self, query, **options):
        self.calls.append((query.text, query.timeout, options["parameters_"], options["database_"]))
        return [], None, None


def recording_repository(settings):
    # 仅替换数据库 I/O，执行真实的仓库方法。
    repository = object.__new__(GraphRepository)
    repository.settings = settings
    repository.driver = RecordingDriver()
    return repository


async def test_repository_runs_warmup_statement_unchanged_with_its_own_budget(settings):
    # 占位参数只匹配 plan-warmup 范围，读不到任何租户数据。
    repository = recording_repository(settings)
    query, params = plan_warmup_statements()[0]
    await repository.warm_plan(query, **params)
    assert repository.driver.calls == [(query, PLAN_WARMUP_TIMEOUT_SECONDS, params, settings.neo4j_database)]


async def test_page_warmup_uses_the_same_statements_and_parameter_types_as_real_page_requests(settings):
    # 计划缓存按查询原文和参数类型命中：差一个字、少一个键，预热就白做了。
    repository = recording_repository(settings)
    request = GraphQueryRequest(knowledgeBase="general", activeSources=[source()])
    await repository.graph_rows("tenant-a", request)

    def types(params):
        return [{name: type(value) for name, value in row.items()} for row in (params, params["allowed"][0])]

    real = [(query, types(params)) for query, _, params, _ in repository.driver.calls]
    assert real == [(query, types(params)) for query, params in page_warmup_statements()[:2]]


async def test_page_queries_use_their_own_budget_while_other_queries_keep_the_interactive_one(settings):
    repository = recording_repository(settings)
    assert (settings.graph_page_timeout_seconds, settings.graph_query_timeout_seconds) == (6, 3)
    await repository.graph_rows(
        "tenant-a", GraphQueryRequest(knowledgeBase="general", activeSources=[source()])
    )
    await repository.status("tenant-a", "general", page=True)
    assert [timeout for _, timeout, _, _ in repository.driver.calls] == [6, 6, 6]
    repository.driver.calls.clear()
    # 检索的图扩展、查构建状态、心跳用的都是 rows，不跟着图谱页放宽。
    await repository.rows(NEIGHBOR_QUERY)
    await repository.status("tenant-a", "general")
    assert [timeout for _, timeout, _, _ in repository.driver.calls] == [3, 3]


async def test_repository_reads_graph_properties_with_plain_cypher_and_a_sixty_second_limit(settings):
    repository = recording_repository(settings)
    await repository.load_graph()
    expected = [(query, 60, {}, settings.neo4j_database) for query in LOAD_GRAPH_QUERIES]
    assert repository.driver.calls == expected
    for query in LOAD_GRAPH_QUERIES:
        assert "properties(" in query and "apoc" not in query.lower()
        assert not re.search(r"\b(SET|MERGE|CREATE|DELETE|REMOVE)\b", query)


@pytest.fixture
def warming(settings, monkeypatch):
    """图谱和图检索都开着，两轮预热之间不停顿。"""
    settings.graph_enabled = True
    settings.graph_retrieval_enabled = True
    monkeypatch.setattr(graph_jobs, "PLAN_WARMUP_INTERVAL_SECONDS", 0)
    return settings


@pytest.mark.asyncio
async def test_manager_prewarms_plans_outside_readiness_and_retries_after_failure(warming, caplog):
    repository = Repository(plan_failures=1)
    manager = GraphManager(warming, None, repository)
    await manager.start()
    try:
        await eventually(lambda: repository.rounds(RETRIEVAL) >= 3)
        assert manager.is_ready() is True
        assert len(manager.tasks) == 2
        # 头一轮一开始就失败，第二轮两组都预热；之后每轮只复查检索的那组。
        expected = [*RETRIEVAL, *PAGE, *RETRIEVAL, *RETRIEVAL]
        assert repository.calls[: len(expected)] == expected
        records = [
            record for record in caplog.records if "rag_graph_plan_warmup_failed" in record.getMessage()
        ]
        assert len(records) == 1 and records[0].levelno == logging.WARNING
        event = json.loads(records[0].getMessage())
        assert event["event"] == "rag_diagnostic"
        assert event["diagnostic"] == "rag_graph_plan_warmup_failed code=GRAPH_STORE_UNAVAILABLE"
        assert PRIVATE not in caplog.text
    finally:
        await manager.stop()
    assert manager.plan_warmup is None


@pytest.mark.asyncio
async def test_manager_warms_only_page_plans_when_graph_retrieval_is_disabled(warming):
    warming.graph_retrieval_enabled = False
    repository = Repository()
    manager = GraphManager(warming, None, repository)
    await manager.start()
    try:
        await eventually(lambda: repository.loads == 1)
        await settle()
        assert repository.calls == PAGE
        assert manager.is_ready() is True
    finally:
        await manager.stop()


@pytest.mark.asyncio
async def test_page_plans_and_graph_data_are_warmed_once_after_the_first_success(warming):
    repository = Repository(plan_failures=2)
    manager = GraphManager(warming, None, repository)
    await manager.start()
    try:
        await eventually(lambda: repository.rounds(RETRIEVAL) >= 3)
        # 头两轮预热失败，不读数据；之后每轮都成功，也只做这一遍。
        assert repository.loads == repository.rounds(PAGE) == 1
    finally:
        await manager.stop()


@pytest.mark.asyncio
async def test_page_plans_and_graph_data_are_warmed_again_after_a_warmup_failure(warming):
    repository = Repository()
    manager = GraphManager(warming, None, repository)
    await manager.start()
    try:
        await eventually(lambda: repository.loads == 1)
        repository.plan_failures = 1
        await eventually(lambda: repository.loads == 2)
        rounds = repository.rounds(RETRIEVAL)
        await eventually(lambda: repository.rounds(RETRIEVAL) >= rounds + 2)
        assert repository.loads == repository.rounds(PAGE) == 2
    finally:
        await manager.stop()


@pytest.mark.asyncio
async def test_page_plans_and_graph_data_are_warmed_again_after_a_heartbeat_failure(
    warming, monkeypatch, caplog
):
    # 数据库重启可能刚好落在两轮预热之间：预热没赶上，心跳断过一次也说明它内存里的计划和数据没了。
    warming.graph_lease_seconds = 1
    warming.graph_query_timeout_seconds = 0.01
    monkeypatch.setattr(graph_repository, "CLIENT_GRACE_SECONDS", 0.01)
    monkeypatch.setattr(graph_jobs, "HEARTBEAT_RETRY_SECONDS", 0.01)
    repository = Repository()
    manager = GraphManager(warming, None, repository)
    await manager.start()
    try:
        await eventually(lambda: repository.loads == 1)
        repository.fail_heartbeat.set()
        await eventually(lambda: repository.loads == 2)
        assert repository.rounds(PAGE) == 2 and manager.is_ready() is True
        assert "rag_graph_worker_heartbeat_retry" in caplog.text
        assert "rag_graph_plan_warmup_failed" not in caplog.text
    finally:
        await manager.stop()


@pytest.mark.asyncio
async def test_failed_graph_data_read_only_logs_and_is_tried_again(warming, caplog):
    repository = Repository(load_failures=2)
    manager = GraphManager(warming, None, repository)
    await manager.start()
    try:
        await eventually(lambda: repository.loads == 3)
        rounds = repository.rounds(RETRIEVAL)
        await eventually(lambda: repository.rounds(RETRIEVAL) >= rounds + 2)
        # 第三遍读成了就不再读；读不成不影响就绪，也不算数据库断过。
        assert repository.loads == 3 and manager.is_ready() is True
    finally:
        await manager.stop()
    records = [record for record in caplog.records if "rag_graph_data_warmup_failed" in record.getMessage()]
    assert len(records) == 2 and all(record.levelno == logging.WARNING for record in records)
    event = json.loads(records[0].getMessage())
    assert event["diagnostic"] == "rag_graph_data_warmup_failed code=GRAPH_STORE_UNAVAILABLE"
    assert PRIVATE not in caplog.text and "rag_graph_plan_warmup_failed" not in caplog.text
