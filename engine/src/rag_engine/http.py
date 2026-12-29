"""有大小上限的上游 JSON 调用，禁用代理环境变量与重定向。"""

import json
import re
from datetime import UTC, datetime
from email.utils import parsedate_to_datetime
from typing import Any

import httpx

from rag_engine.errors import EngineError


def retry_after_seconds(value: str | None, now: datetime | None = None) -> float | None:
    """把 Retry-After 换算成还要等的秒数：非负整数秒或 HTTP 日期；没给、非法都当没给。"""
    text = (value or "").strip()
    if re.fullmatch(r"[0-9]{1,9}", text):
        return float(text)
    try:
        moment = parsedate_to_datetime(text)
    except (ValueError, TypeError, IndexError, OverflowError):
        return None
    if moment.tzinfo is None:
        moment = moment.replace(tzinfo=UTC)
    return max(0.0, (moment - (now or datetime.now(UTC))).total_seconds())


async def post_json(
    client: httpx.AsyncClient,
    url: str,
    body: dict,
    headers: dict[str, str],
    maximum: int,
    *,
    timeout: httpx.Timeout | None = None,
) -> Any:
    return await request_json(client, "POST", url, body, headers, maximum, timeout=timeout)


async def request_json(
    client: httpx.AsyncClient,
    method: str,
    url: str,
    body: dict | None,
    headers: dict[str, str],
    maximum: int,
    *,
    timeout: httpx.Timeout | None = None,
) -> Any:
    # 未指定时完全继承 client 默认值；不能传 timeout=None，那会禁用 HTTPX 超时。
    options = {} if timeout is None else {"timeout": timeout}
    async with client.stream(method, url, json=body, headers=headers, **options) as response:
        if not 200 <= response.status_code < 300:
            error = EngineError("UPSTREAM_REJECTED")
            # 仅保留可信HTTP整数供调用方分类，原有对外code/status保持不变。
            error.upstream_status = response.status_code
            if response.status_code == 429:
                # 限流时另带换算好的等待秒数（没给就是None）；响应头原文不外传。
                error.retry_after = retry_after_seconds(response.headers.get("retry-after"))
            raise error
        buffer = bytearray()
        async for block in response.aiter_bytes():
            buffer.extend(block)
            if len(buffer) > maximum:
                raise EngineError("UPSTREAM_RESPONSE_TOO_LARGE")
        try:
            return json.loads(buffer)
        except (ValueError, UnicodeDecodeError) as error:
            raise EngineError("UPSTREAM_INVALID_RESPONSE") from error
