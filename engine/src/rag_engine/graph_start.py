"""图谱的启动重试与运行中恢复：数据库晚就绪、断开又回来这类暂时故障不必重启进程。

首次启动失败与运行中失租走同一条退避重试。失租后先等旧任务收尾，再换新身份申请租约：
不抢还有效的租约，中断的构建标成失败、不自动重跑。
"""

import asyncio
import logging
import random

from rag_engine.errors import EngineError
from rag_engine.observability import GRAPH_RECOVERED, GRAPH_START_FAILED, SAFE_CODES, failure_details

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
    details = failure_details(error)
    logger.warning(
        GRAPH_START_FAILED,
        engine_code if engine_code in SAFE_CODES else "GRAPH_STORE_UNAVAILABLE",
        step,
        details["failure_class"],
        details["neo4j_code"] or "-",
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


async def keep_graph_running(app, manager, delay):
    """随应用常驻：没启动成功就退避重试，运行中停了就换新身份重新启动。

    delay 是首次启动的结果：None 为已成功，否则是距下次重试的秒数。首次成功前 app.state.graph
    保持 None；之后一直是同一个管理者，恢复期间由 is_ready 拦住图谱接口，检索照常降级。
    """
    loop = asyncio.get_running_loop()
    lost_at, attempt = None, 1
    while True:
        while delay is not None:
            await asyncio.sleep(delay)
            attempt += 1
            delay = await start_graph(manager, attempt)
        app.state.graph = manager
        if lost_at is not None:
            logger.info(GRAPH_RECOVERED, (loop.time() - lost_at) * 1000, attempt)
        await manager.wait_unready()
        lost_at = loop.time()
        await manager.reset()
        attempt, delay = 0, start_backoff_seconds(1)
