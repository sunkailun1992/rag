"""限流与暂时故障的等待规则。全部用假时钟：看等了多久、等待期间谁都没发请求，不真的等。"""

import asyncio
from datetime import UTC, datetime

import httpx
import pytest
from conftest import ManualClock, SkippingClock, settle
from llama_index.core.graph_stores.types import KG_RELATIONS_KEY
from llama_index.core.llms import MockLLM
from llama_index.core.schema import TextNode
from test_graph_model_errors import PRIVATE_MARKER, SOURCE, extractor, wire

from rag_engine import graph_extract
from rag_engine.errors import GraphModelError
from rag_engine.graph_pacing import ModelPacing
from rag_engine.http import retry_after_seconds

NOW = datetime(2026, 12, 29, 8, 0, tzinfo=UTC)
TRIPLES = '[["Alpha","uses","Beta"]]'


@pytest.mark.parametrize(
    "value,seconds",
    [
        ("60", 60),
        (" 5 ", 5),
        ("0", 0),
        ("Tue, 29 Dec 2026 08:00:30 GMT", 30),
        ("Tue, 29 Dec 2026 10:00:30 +0200", 30),
        # 没写时区、写成 -0000 的都按 UTC。
        ("Tue, 29 Dec 2026 08:00:30", 30),
        ("Tue, 29 Dec 2026 08:00:30 -0000", 30),
        # 已经过去的时刻：不用等。
        ("Tue, 29 Dec 2026 07:59:00 GMT", 0),
    ],
)
def test_retry_after_accepts_seconds_and_http_dates(value, seconds):
    assert retry_after_seconds(value, NOW) == seconds


@pytest.mark.parametrize(
    "value",
    [
        None,
        "",
        "-1",
        "+5",
        "1.5",
        "５",
        "1234567890",
        "soon",
        PRIVATE_MARKER,
        "Tue, 32 Dec 2026 08:00:30 GMT",
        "Tue, 29 Dec 2026 08:00:30 +9999",
    ],
)
def test_missing_or_invalid_retry_after_counts_as_not_given(value):
    assert retry_after_seconds(value, NOW) is None


@pytest.fixture
def clock():
    return SkippingClock()


@pytest.fixture
def pacing(clock):
    return ModelPacing(clock.time, clock.sleep)


async def test_pause_doubles_up_to_a_minute_and_starts_over_after_a_success(clock, pacing):
    for _ in range(6):
        pacing.limited(await pacing.turn())
    await pacing.turn()
    assert clock.sleeps == [4, 8, 16, 32, 60, 60]
    pacing.succeeded()
    pacing.limited(await pacing.turn())
    await pacing.turn()
    assert clock.sleeps[6:] == [4]


async def test_success_does_not_cut_short_a_pause_that_has_started(clock, pacing):
    for _ in range(2):
        pacing.limited(await pacing.turn())
    pacing.succeeded()
    await pacing.turn()
    assert clock.sleeps == [4, 8]


async def test_rate_limits_of_the_same_wave_double_the_pause_only_once(clock, pacing):
    # 四个请求同时在途，先后都回 429；下一波才翻倍。
    for wave in [await pacing.turn() for _ in range(4)]:
        pacing.limited(wave)
    pacing.limited(await pacing.turn())
    await pacing.turn()
    assert clock.sleeps == [4, 8]


@pytest.mark.parametrize("retry_after,waited", [(0, 1), (0.2, 1), (60, 60), (120, 120), (3600, 120)])
async def test_retry_after_is_followed_within_one_second_to_two_minutes(clock, pacing, retry_after, waited):
    pacing.limited(await pacing.turn(), retry_after)
    await pacing.turn()
    assert clock.sleeps == [waited]


@pytest.mark.parametrize("answers,waited", [((60, 5), 60), ((60, 5, 90), 90), ((60, None), 60)])
async def test_late_rate_limits_of_a_wave_never_shorten_the_pause(clock, pacing, answers, waited):
    waves = [await pacing.turn() for _ in answers]
    for wave, retry_after in zip(waves, answers, strict=True):
        pacing.limited(wave, retry_after)
    await pacing.turn()
    assert clock.sleeps == [waited]


async def test_pause_asked_for_by_the_gateway_does_not_advance_the_doubling(clock, pacing):
    pacing.limited(await pacing.turn(), 60)
    pacing.limited(await pacing.turn())
    await pacing.turn()
    assert clock.sleeps == [60, 4]


async def test_transient_backoff_doubles_up_to_a_minute_without_pausing_others(clock, pacing):
    for failures in range(1, 7):
        await pacing.back_off(failures)
    assert clock.sleeps == [2, 4, 8, 16, 32, 60]
    await pacing.turn()
    assert len(clock.sleeps) == 6


async def test_pause_extended_during_the_wait_is_waited_out():
    clock = ManualClock()
    pacing = ModelPacing(clock.time, clock.sleep)
    waves = [await pacing.turn() for _ in range(2)]
    pacing.limited(waves[0], 10)
    waiting = asyncio.create_task(pacing.turn())
    await settle()
    pacing.limited(waves[1], 30)
    await clock.advance(10)
    assert not waiting.done() and clock.waiting() == [30]
    await clock.advance(20)
    assert waiting.done() and waiting.result() == 1


@pytest.mark.parametrize("wait", ["turn", "back_off"])
async def test_cancelling_a_wait_ends_it_at_once(wait):
    clock = ManualClock()
    pacing = ModelPacing(clock.time, clock.sleep)
    pacing.limited(await pacing.turn(), 60)
    waiting = asyncio.create_task(pacing.turn() if wait == "turn" else pacing.back_off(6))
    await settle()
    assert clock.waiting() == [60]
    waiting.cancel()
    with pytest.raises(asyncio.CancelledError):
        await waiting
    assert clock.now == 0 and clock.waiting() == []


def rate_limited(retry_after=None):
    headers = {} if retry_after is None else {"Retry-After": retry_after}
    return httpx.Response(429, text=PRIVATE_MARKER, headers=headers)


def rejected():
    """模型答了，但回答被截断，内容不合格。"""
    choice = {"finish_reason": "length", "message": {"content": "{}"}}
    return httpx.Response(200, json={"choices": [choice]})


async def extract(settings, clock, answers):
    """抽一片来源，按次序用掉 answers：可以是响应、只有状态码的响应，或断在传输上的异常类型。"""

    def respond(request):
        answer = answers.pop(0)
        if isinstance(answer, type):
            raise answer(PRIVATE_MARKER, request=request)
        return httpx.Response(answer) if isinstance(answer, int) else answer

    async with httpx.AsyncClient(transport=httpx.MockTransport(respond)) as client:
        nodes = await extractor(settings, client, clock).acall([TextNode(id_="synthetic", text=SOURCE)])
    assert len(nodes[0].metadata[KG_RELATIONS_KEY]) == 1 and answers == []


async def test_rate_limits_do_not_use_up_the_three_content_attempts(settings, clock):
    limits = [rate_limited() for _ in range(4)]
    await extract(settings, clock, [*limits, rejected(), rate_limited(), rejected(), wire()])
    # 内容不合格也算模型答过，之后的限流从 4 秒重新开始。
    assert clock.sleeps == [4, 8, 16, 32, 4]


async def test_rate_limits_neither_count_as_transient_failures_nor_reset_them(settings, clock):
    await extract(settings, clock, [503, 429] * 5 + [wire()])
    assert clock.sleeps == [2, 4, 4, 8, 8, 16, 16, 32, 32, 60]
    with pytest.raises(GraphModelError) as caught:
        await extract(settings, clock, [503, 429] * 5 + [503])
    assert caught.value.code == "GRAPH_MODEL_UNAVAILABLE"


@pytest.mark.parametrize(
    "header,waited",
    [
        ("60", 60),
        ("0", 1),
        ("3600", 120),
        # 两个日期离现在都很远，结果和用例几点跑无关。
        ("Fri, 31 Dec 2100 23:59:59 GMT", 120),
        ("Thu, 01 Jan 2026 00:00:00 GMT", 1),
        ("-5", 4),
        (PRIVATE_MARKER, 4),
    ],
)
async def test_extraction_waits_for_as_long_as_the_gateway_asks(settings, clock, header, waited):
    await extract(settings, clock, [rate_limited(header), wire()])
    assert clock.sleeps == [waited]


async def test_an_answer_in_between_starts_the_count_of_transient_failures_over(settings, clock):
    timeouts = [httpx.ReadTimeout] * 5
    await extract(settings, clock, [*timeouts, rejected(), *timeouts, wire()])
    assert clock.sleeps == [2, 4, 8, 16, 32] * 2


@pytest.mark.parametrize(
    "failure,code",
    [(503, "GRAPH_MODEL_UNAVAILABLE"), (httpx.ConnectError, "GRAPH_MODEL_NETWORK")],
)
async def test_sixth_transient_failure_in_a_row_fails_with_its_own_code(settings, clock, failure, code):
    answers = [failure] * 7
    with pytest.raises(GraphModelError) as caught:
        await extract(settings, clock, answers)
    assert caught.value.code == code and PRIVATE_MARKER not in repr(vars(caught.value))
    # 第七个回应没有用到。
    assert len(answers) == 1 and clock.sleeps == [2, 4, 8, 16, 32]


async def test_rate_limits_have_no_limit_of_their_own_and_end_with_the_build(settings, clock):
    """一直限流也不算失败，只有构建总时限到了、外层取消时才停。"""
    calls = []

    def respond(_request):
        calls.append(1)
        if len(calls) == 50:
            building.cancel()
        return rate_limited()

    async with httpx.AsyncClient(transport=httpx.MockTransport(respond)) as client:
        nodes = [TextNode(id_="synthetic", text=SOURCE)]
        building = asyncio.create_task(extractor(settings, client, clock).acall(nodes))
        with pytest.raises(asyncio.CancelledError):
            await building
    assert len(calls) == 50


def start_extraction(clock):
    """四个 worker 抽六片，每个请求都停着，由用例决定何时回什么；返回抽取任务和已发出的请求。"""
    requests = []

    class WaitingLLM(MockLLM):
        async def apredict(self, _prompt, **_kwargs):
            answer = asyncio.get_running_loop().create_future()
            requests.append(answer)
            return await answer

    extraction = graph_extract.ValidatedSimpleLLMPathExtractor(
        llm=WaitingLLM(),
        extract_prompt=graph_extract.EXTRACT_PROMPT,
        parse_fn=graph_extract.parse_triplets,
        max_paths_per_chunk=8,
        num_workers=4,
        raise_on_error=True,
        pacing=ModelPacing(clock.time, clock.sleep),
    )
    nodes = [TextNode(id_=f"source-{index}", text="Alpha uses Beta.") for index in range(6)]
    return asyncio.create_task(extraction.acall(nodes)), requests


async def abandon(building):
    building.cancel()
    with pytest.raises(asyncio.CancelledError):
        await building


async def test_no_worker_sends_a_request_until_the_shared_pause_is_over():
    clock = ManualClock()
    building, requests = start_extraction(clock)
    await settle()
    assert len(requests) == 4
    requests[0].set_exception(GraphModelError("MODEL_RATE_LIMIT", retry_after=60))
    await settle()
    # 另外三个请求照常答完，它们要接着抽的片也得等。
    for answer in requests[1:]:
        answer.set_result(TRIPLES)
    await settle()
    await clock.advance(59)
    assert len(requests) == 4 and clock.waiting() == [60, 60, 60]
    await clock.advance(1)
    # 被限流的那一片重发，剩下的两片开始抽。
    assert len(requests) == 7
    for answer in requests[4:]:
        answer.set_result(TRIPLES)
    nodes = await building
    assert [node.id_ for node in nodes] == [f"source-{index}" for index in range(6)]
    assert all(len(node.metadata[KG_RELATIONS_KEY]) == 1 for node in nodes)


async def test_concurrent_rate_limits_double_the_pause_once_per_wave():
    clock = ManualClock()
    building, requests = start_extraction(clock)
    await settle()
    for answer in requests:
        answer.set_exception(GraphModelError("MODEL_RATE_LIMIT"))
    await settle()
    assert clock.waiting() == [4] * 4
    await clock.advance(4)
    assert len(requests) == 8
    for answer in requests[4:]:
        answer.set_exception(GraphModelError("MODEL_RATE_LIMIT"))
    await settle()
    assert clock.waiting() == [4 + 8] * 4
    await abandon(building)


async def test_transient_failure_delays_only_its_own_source():
    clock = ManualClock()
    building, requests = start_extraction(clock)
    await settle()
    requests[0].set_exception(GraphModelError("MODEL_TIMEOUT"))
    requests[1].set_result(TRIPLES)
    await settle()
    # 超时的那一片在退避，空出来的 worker 接着发下一片。
    assert clock.waiting() == [2] and len(requests) == 5
    await clock.advance(2)
    assert clock.waiting() == [] and len(requests) == 6
    await abandon(building)


async def test_cancelling_the_build_during_a_pause_sends_nothing_more():
    clock = ManualClock()
    building, requests = start_extraction(clock)
    await settle()
    requests[0].set_exception(GraphModelError("MODEL_RATE_LIMIT", retry_after=60))
    await settle()
    assert clock.waiting() == [60]
    await abandon(building)
    await clock.advance(60)
    assert len(requests) == 4 and clock.waiting() == []
