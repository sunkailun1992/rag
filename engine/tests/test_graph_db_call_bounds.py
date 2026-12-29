"""后台调度的每次 Neo4j 往返都有客户端上限：服务端事务超时只在连接仍有回应时生效，
失效连接会让 await 永远挂起，心跳、领取随之静默停摆。数据库与连接均为合成替身。"""

import asyncio
import json
import logging
from functools import partial

import pytest
from neo4j.exceptions import Neo4jError, ServiceUnavailable, SessionExpired

from rag_engine import graph_jobs, graph_repository
from rag_engine.errors import EngineError
from rag_engine.graph_jobs import GraphManager
from rag_engine.graph_repository import GraphRepository

PRIVATE = "SYNTHETIC_PRIVATE_HEARTBEAT_FAILURE"
TIMED_OUT = "Neo.ClientError.Transaction.TransactionTimedOutClientConfiguration"
DEADLOCK = "Neo.TransientError.Transaction.DeadlockDetected"


def server_error(code):
    return Neo4jError._hydrate_neo4j(code=code, message=PRIVATE)


class SilentDriver:
    """模拟服务端永不回应的连接：请求发出后既无结果也无错误。"""

    def __init__(self):
        self.transaction = SilentTransaction()
        self.session_exited = False

    async def execute_query(self, _query, **_options):
        await asyncio.Event().wait()

    def session(self, database=None):
        return SilentSession(self)


class SilentSession:
    def __init__(self, driver):
        self.driver = driver

    async def __aenter__(self):
        return self

    async def __aexit__(self, *_exc):
        self.driver.session_exited = True

    async def begin_transaction(self, timeout=None):
        return self.driver.transaction


class SilentTransaction:
    def __init__(self):
        self.exited = False

    async def __aenter__(self):
        return self

    async def __aexit__(self, *_exc):
        self.exited = True

    async def run(self, *_args, **_kwargs):
        await asyncio.Event().wait()

    async def commit(self):
        pass


def bounded_repository(settings, monkeypatch):
    settings.graph_query_timeout_seconds = settings.graph_page_timeout_seconds = 0.1
    monkeypatch.setattr(graph_repository, "CLIENT_GRACE_SECONDS", 0.05)
    # 仅替换数据库 I/O，执行真实的 rows/transaction。
    repository = object.__new__(GraphRepository)
    repository.settings = settings
    repository.owner = "synthetic-owner"
    repository.driver = SilentDriver()
    return repository


@pytest.mark.asyncio
async def test_query_on_a_connection_that_never_answers_fails_instead_of_hanging(settings, monkeypatch):
    repository = bounded_repository(settings, monkeypatch)
    loop = asyncio.get_running_loop()
    started = loop.time()
    # 外层守卫只保证缺少客户端上限时测试失败而不是永远挂起。
    async with asyncio.timeout(3):
        with pytest.raises(TimeoutError):
            await repository.rows("MATCH (r:RagGraphRuntime {key:'worker'}) RETURN r.key AS key")
    assert loop.time() - started < 1


@pytest.mark.asyncio
async def test_transaction_on_a_connection_that_never_answers_fails_and_releases_the_session(
    settings, monkeypatch
):
    repository = bounded_repository(settings, monkeypatch)
    loop = asyncio.get_running_loop()
    started = loop.time()
    async with asyncio.timeout(3):
        with pytest.raises(TimeoutError):
            async with repository.transaction() as tx:
                await tx.run("MATCH (j:RagGraphJob {status:'QUEUED'}) RETURN j.buildId AS buildId")
    assert loop.time() - started < 1
    # 超时沿事务与会话退出，连接交还驱动处置，不留在池里继续挂起。
    assert repository.driver.transaction.exited is True
    assert repository.driver.session_exited is True


class RecancellingDriver:
    """模拟真实驱动在握手超限时的做法（neo4j 5.28 `_bolt_socket.py` 的 `_wait_for_io`）：收到取消先吞下，
    再给当前任务补一次。后面还要等网络就在那里抛出；不用再等，报出来的就只是连接错误。"""

    def __init__(self, *, waits_again):
        self.waits_again = waits_again
        self.called = asyncio.Event()

    async def execute_query(self, _query, **_options):
        self.called.set()
        try:
            await asyncio.Event().wait()
        except asyncio.CancelledError:
            asyncio.current_task().cancel()
        if self.waits_again:
            await asyncio.sleep(0)
        raise ServiceUnavailable(PRIVATE)


@pytest.mark.asyncio
@pytest.mark.parametrize("statement", ["rows", "page_rows", "warm_plan"])
async def test_client_limit_stays_a_timeout_when_the_driver_cancels_its_task_again(
    settings, monkeypatch, statement
):
    # 补的那次要是落在调用方身上，上限到点就成了“被取消”：心跳不再重试，看守不再申请，图谱又要靠重启引擎。
    repository = bounded_repository(settings, monkeypatch)
    monkeypatch.setattr(graph_repository, "PLAN_WARMUP_TIMEOUT_SECONDS", 0.1)
    repository.driver = RecancellingDriver(waits_again=True)
    with pytest.raises(TimeoutError):
        await getattr(repository, statement)("RETURN 1 AS value")
    assert asyncio.current_task().cancelling() == 0


@pytest.mark.asyncio
async def test_cancelling_the_caller_is_not_turned_into_a_retryable_error(settings, monkeypatch):
    # 恢复和关应用都要等后台任务真的停下；取消要是变成一次连接错误，它们就会接着重试、一直停不下来。
    repository = bounded_repository(settings, monkeypatch)
    repository.driver = RecancellingDriver(waits_again=False)
    calling = asyncio.create_task(repository.rows("RETURN 1 AS value"))
    await repository.driver.called.wait()
    calling.cancel()
    with pytest.raises(asyncio.CancelledError):
        await calling


@pytest.mark.asyncio
async def test_statements_do_not_wait_for_what_an_earlier_database_run_had_written(settings, monkeypatch):
    # 驱动缺省让每条语句带上最近一次写入的书签，数据库没到那个状态就一直等。恢复沿用同一个驱动，
    # 数据库要是从备份或更早的状态起来，换多少次身份都申请不到租约。
    repository = bounded_repository(settings, monkeypatch)
    managers = []

    class Driver:
        async def execute_query(self, _query, *, bookmark_manager_="driver default", **_options):
            managers.append(bookmark_manager_)
            return [], None, None

    repository.driver = Driver()
    await repository.rows("RETURN 1 AS value")
    await repository.warm_plan("RETURN 1 AS value")
    assert managers == [None, None]


class HeartbeatRepository:
    def __init__(self, failures, error=None, *, requested_ago=0):
        # failures 为前几次心跳失败，None 表示一直失败；不给 error 就是没有回应、等到客户端上限超时。
        self.failures, self.error = failures, error
        # 启动完成时，租约已经申请了多少秒。
        self.requested_ago = requested_ago
        self.heartbeats = 0
        self.renewed = asyncio.Event()

    async def start(self):
        self.leased_at = asyncio.get_running_loop().time() - self.requested_ago

    async def stop(self):
        pass

    async def heartbeat(self):
        self.heartbeats += 1
        if self.failures is None or self.heartbeats <= self.failures:
            if self.error:
                raise self.error
            # 等同 rows() 的客户端上限到点。
            await asyncio.sleep(0.15)
            raise TimeoutError
        self.renewed.set()

    async def claim(self):
        await asyncio.Event().wait()


def short_lease(settings, monkeypatch):
    settings.graph_enabled = True
    # 只缩短测试时钟；生产配置的租约下限仍是 10 秒。
    settings.graph_lease_seconds = 1
    settings.graph_query_timeout_seconds = 0.1
    monkeypatch.setattr(graph_repository, "CLIENT_GRACE_SECONDS", 0.05)
    monkeypatch.setattr(graph_jobs, "HEARTBEAT_RETRY_SECONDS", 0.01)


@pytest.mark.asyncio
@pytest.mark.parametrize(
    ("error", "failure_class", "neo4j_code"),
    [
        (None, "TimeoutError", None),
        # 2026-12-28 的情形：语句慢了，服务端先按事务上限掐掉，报的是 ClientError。
        (server_error(TIMED_OUT), "ClientError", TIMED_OUT),
        (server_error(DEADLOCK), "TransientError", DEADLOCK),
        (ServiceUnavailable(PRIVATE), "ServiceUnavailable", None),
        (SessionExpired(PRIVATE), "SessionExpired", None),
        # 不成形的错误码可能夹带正文，不能进日志。
        (server_error(PRIVATE), "DatabaseError", None),
    ],
)
async def test_heartbeat_error_is_retried_before_the_lease_expires_without_failing_closed(
    settings, monkeypatch, caplog, error, failure_class, neo4j_code
):
    short_lease(settings, monkeypatch)
    repository = HeartbeatRepository(failures=1, error=error)
    manager = GraphManager(settings, None, repository)
    await manager.start()
    try:
        async with asyncio.timeout(3):
            await repository.renewed.wait()
        assert repository.heartbeats == 2
        assert manager.is_ready() is True
        assert not [record for record in caplog.records if "GRAPH_WORKER_LEASE_LOST" in record.getMessage()]
        retries = [
            record for record in caplog.records if "rag_graph_worker_heartbeat_retry" in record.getMessage()
        ]
        assert len(retries) == 1 and retries[0].levelno == logging.WARNING
        event = json.loads(retries[0].getMessage())
        assert event["diagnostic"] == "rag_graph_worker_heartbeat_retry code=GRAPH_STORE_UNAVAILABLE"
        assert (event["failure_class"], event.get("neo4j_code")) == (failure_class, neo4j_code)
        assert PRIVATE not in caplog.text
    finally:
        await manager.stop()


@pytest.mark.asyncio
@pytest.mark.parametrize(
    ("error", "failure_class", "neo4j_code"),
    [(None, "TimeoutError", None), (server_error(TIMED_OUT), "ClientError", TIMED_OUT)],
)
async def test_heartbeat_that_keeps_failing_fails_closed_before_the_lease_expires(
    settings, monkeypatch, caplog, error, failure_class, neo4j_code
):
    short_lease(settings, monkeypatch)
    repository = HeartbeatRepository(failures=None, error=error)
    manager = GraphManager(settings, None, repository)
    loop = asyncio.get_running_loop()
    started = loop.time()
    await manager.start()
    try:
        async with asyncio.timeout(3):
            await manager.tasks[0]
        assert loop.time() - started < settings.graph_lease_seconds + 0.5
        assert repository.heartbeats >= 2
        assert manager.is_ready() is False
        records = [record for record in caplog.records if "GRAPH_WORKER_LEASE_LOST" in record.getMessage()]
        assert len(records) == 1 and records[0].levelno == logging.ERROR
        event = json.loads(records[0].getMessage())
        assert (event["failure_class"], event.get("neo4j_code")) == (failure_class, neo4j_code)
        assert PRIVATE not in caplog.text
    finally:
        await manager.stop()


@pytest.mark.asyncio
async def test_lease_loss_confirmed_by_the_database_is_not_retried(settings, monkeypatch):
    short_lease(settings, monkeypatch)
    repository = HeartbeatRepository(failures=None, error=EngineError("GRAPH_WORKER_LEASE_LOST", 503))
    manager = GraphManager(settings, None, repository)
    await manager.start()
    try:
        async with asyncio.timeout(3):
            await manager.tasks[0]
        assert repository.heartbeats == 1
        assert manager.is_ready() is False
    finally:
        await manager.stop()


class SlowRenewal(HeartbeatRepository):
    """第一次续期成功，只是回应来得和租约一样晚；之后一直失败。"""

    async def heartbeat(self):
        if self.heartbeats:
            await super().heartbeat()
            return
        self.heartbeats += 1
        await asyncio.sleep(1)


@pytest.mark.asyncio
@pytest.mark.parametrize(
    ("repository", "heartbeats"),
    [
        # 启动的最后一步是恢复中断的任务，可能拖得很久。
        (partial(HeartbeatRepository, requested_ago=1), 1),
        (SlowRenewal, 2),
    ],
)
async def test_lease_is_counted_from_when_it_was_requested(settings, monkeypatch, repository, heartbeats):
    # 数据库处理申请或续期时就起算租约；从回应起算，会在数据库里已经过期后还当自己在线。
    short_lease(settings, monkeypatch)
    repository = repository(failures=None, error=ServiceUnavailable(PRIVATE))
    manager = GraphManager(settings, None, repository)
    await manager.start()
    try:
        async with asyncio.timeout(5):
            await manager.tasks[0]
        # 从发出时算已经满 1 秒，租约没了：下一次失败就得判丢，没有重试的余地。
        assert repository.heartbeats == heartbeats
    finally:
        await manager.stop()
