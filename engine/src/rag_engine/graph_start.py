"""图谱启动的退避重试：数据库晚就绪、启动语句超时这类暂时故障不必重启进程。

只管“还没启动成功”的阶段；运行中失去租约仍按 0.3.0 的约定 fail-stop，由受控重启恢复。
"""

import asyncio
import logging
import random

from rag_engine.errors import EngineError
from rag_engine.observability import GRAPH_START_FAILED, NEO4J_CODE, SAFE_CODES, WORKER_FAILURE_CLASSES

logger = logging.getLogger("rag_engine.graph")
# 首次最多等 1 秒，此后上限每次翻倍、封顶 60 秒；全抖动，多个实例不会同拍重试。
START_BACKOFF_SECONDS = 1
START_BACKOFF_MAX_SECONDS = 60


def start_backoff_seconds(attempt):
    # 指数先封顶，长时间故障下次数再多也不会溢出。
    ceiling = START_BACKOFF_SECONDS * 2 ** min(attempt - 1, 10)
    return random.uniform(0, min(START_BACKOFF_MAX_SECONDS, ceiling))


def report_start_failure(error, step, delay):
    """只报固定词和服务端错误码；异常原文可能带连接地址，不落日志。"""
    engine_code = error.code if isinstance(error, EngineError) else None
    neo4j_code = None if isinstance(error, EngineError) else getattr(error, "code", None)
    known = (kind.__name__ for kind in type(error).__mro__ if kind.__name__ in WORKER_FAILURE_CLASSES)
    logger.warning(
        GRAPH_START_FAILED,
        engine_code if engine_code in SAFE_CODES else "GRAPH_STORE_UNAVAILABLE",
        step,
        next(known, "UnexpectedError"),
        neo4j_code if type(neo4j_code) is str and NEO4J_CODE.fullmatch(neo4j_code) else "-",
        round(delay * 1000),
    )


async def start_graph(manager, attempt=1):
    """启动一次：成功返回 None；失败记一条安全诊断，返回距下次重试的秒数。

    重试沿用同一个管理者和 owner：上次已拿到租约、恢复任务时才失败的，下次能直接续上，不用等租约过期。
    """
    try:
        await manager.start()
    except Exception as error:
        delay = start_backoff_seconds(attempt)
        report_start_failure(error, manager.repository.start_stage, delay)
        return delay
    return None


async def retry_graph_start(app, manager, delay):
    """后台退避重试到成功为止；成功前 app.state.graph 保持 None，检索照常降级。"""
    attempt = 1
    while delay is not None:
        await asyncio.sleep(delay)
        attempt += 1
        delay = await start_graph(manager, attempt)
    app.state.graph = manager
