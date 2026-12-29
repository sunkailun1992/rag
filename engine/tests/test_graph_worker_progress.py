"""构建子进程边跑边报进度：父进程逐行读、有上限，再定时写进任务节点；进度写不进去不影响构建。"""

import asyncio
import io
import json
import logging
import resource
import signal
import sys
from contextlib import asynccontextmanager
from types import SimpleNamespace

import llama_index.core
import pytest
from conftest import SkippingClock, settle, worker_process
from neo4j.exceptions import ServiceUnavailable
from pydantic import ValidationError
from test_graph import source
from test_graph_model_diagnostics import skipped_source, worker_result
from test_graph_skipped_sources import rows
from test_graph_worker_failures import stub_build

from rag_engine import graph_extract, graph_jobs, graph_worker
from rag_engine.errors import EngineError, GraphContentError, GraphModelError
from rag_engine.graph_jobs import GraphManager
from rag_engine.graph_models import GraphBuildRequest, GraphSkippedSource
from rag_engine.graph_repository import GraphRepository, build_view
from rag_engine.observability import SAFE_TEMPLATES

PRIVATE = "synthetic-private-progress-marker"
JOB = {
    "buildId": "synthetic",
    "tenant": "tenant-a",
    "knowledgeBase": "general",
    "requestJson": '{"knowledgeBase":"general","activeSources":[]}',
}


def progress(processed, skipped=0):
    return json.dumps({"progress": {"processed": processed, "skipped": skipped}}).encode() + b"\n"


def answer(**changes):
    return json.dumps({"result": worker_result(**changes)}).encode() + b"\n"


async def run(settings, seen, payload=None, remaining=1):
    """跑一次构建子进程，收到的进度依次记进 seen。"""

    def report(*counts):
        seen.append(counts)

    return await graph_jobs.run_worker(payload or {}, settings, remaining, report)


async def test_progress_is_reported_line_by_line_before_the_result(settings, monkeypatch):
    skipped = {"skippedSourceCount": 1, "skippedSources": [skipped_source()]}
    process = worker_process(monkeypatch, progress(1) + progress(5, 1) + answer(**skipped))
    seen = []
    result = await run(settings, seen, {"buildId": "synthetic"})
    assert seen == [(1, 0), (5, 1)]
    # cpuSeconds 只给父进程记日志，不跟着结果往下传。
    assert result == {"processedDocumentCount": 1, "nodeCount": 2, "edgeCount": 1, **skipped}
    assert json.loads(process.stdin.data)["buildId"] == "synthetic" and process.stdin.closed
    assert process.waited and not process.killed


async def test_result_without_a_newline_is_accepted_and_progress_needs_no_listener(settings, monkeypatch):
    worker_process(monkeypatch, progress(1) + answer().rstrip())
    result = await graph_jobs.run_worker({}, settings, 1)
    assert result["nodeCount"] == 2


@pytest.mark.parametrize(
    "line",
    [
        b"\n",
        b"not json\n",
        b"\xc3\x28\n",
        b"[]\n",
        b'{"progress": null}\n',
        b'{"progress": [1, 0]}\n',
        b'{"progress": {"processed": 2}}\n',
        b'{"progress": {"processed": 2, "skipped": 0, "total": 5}}\n',
        b'{"progress": {"processed": 2, "skipped": 0}, "result": {}}\n',
        b'{"progress": {"processed": true, "skipped": 0}}\n',
        b'{"progress": {"processed": 2.0, "skipped": 0}}\n',
        b'{"progress": {"processed": "2", "skipped": 0}}\n',
        b'{"progress": {"processed": 2, "skipped": -1}}\n',
    ],
)
async def test_malformed_progress_line_spoils_the_result_after_it(settings, monkeypatch, line):
    assert graph_jobs.progress_counts(line) is None
    worker_process(monkeypatch, progress(1) + line + progress(3) + answer())
    seen = []
    with pytest.raises(EngineError, match="GRAPH_BUILD_FAILED"):
        await run(settings, seen)
    assert seen == [(1, 0)]


async def test_line_over_the_limit_stops_and_reaps_the_worker(settings, monkeypatch):
    line = progress(1)[:-1] + b" " * graph_jobs.WORKER_LINE_BYTES + b"\n"
    process = worker_process(monkeypatch, line + answer())
    seen = []
    with pytest.raises(EngineError, match="GRAPH_BUILD_FAILED"):
        await run(settings, seen)
    # 补的只是空格，内容是合法的进度；拒收只因为它太长。
    assert graph_jobs.progress_counts(line) == (1, 0) and seen == []
    assert process.killed and process.waited


async def test_too_much_output_stops_and_reaps_the_worker(settings, monkeypatch):
    line = progress(1)[:-1] + b" " * 4096 + b"\n"
    fitting = graph_jobs.WORKER_OUTPUT_BYTES // len(line)
    process = worker_process(monkeypatch, line * (fitting + 1) + answer())
    seen = []
    with pytest.raises(EngineError, match="GRAPH_BUILD_FAILED"):
        await run(settings, seen)
    # 每一行都合法，从总量过线的那一行起不再收。
    assert len(seen) == fitting and process.killed and process.waited


async def test_progress_without_a_result_is_a_failed_build(settings, monkeypatch):
    worker_process(monkeypatch, progress(1) + progress(3))
    seen = []
    with pytest.raises(EngineError, match="GRAPH_BUILD_FAILED"):
        await run(settings, seen)
    assert seen == [(1, 0), (3, 0)]


@pytest.mark.parametrize("returncode,logged", [(-9, "returncode=-9 signal=9"), (1, "returncode=1 signal=0")])
async def test_worker_dying_halfway_is_diagnosed_and_its_progress_kept(
    settings, monkeypatch, caplog, returncode, logged
):
    output = progress(3, 1) + b'{"progress": {"proce'
    worker_process(monkeypatch, output, returncode)
    seen = []
    with caplog.at_level(logging.WARNING, logger="rag_engine.graph"):
        with pytest.raises(EngineError, match="GRAPH_BUILD_FAILED"):
            await run(settings, seen)
    assert seen == [(3, 1)]
    assert f"{logged} stdout_bytes={len(output)}" in caplog.text


async def test_finished_worker_logs_only_the_numbers_needed_to_tune_the_cpu_limit(
    settings, monkeypatch, caplog
):
    skipped = [skipped_source(sourceName=PRIVATE)]
    worker_process(monkeypatch, answer(cpuSeconds=57.3, skippedSourceCount=1, skippedSources=skipped))
    payload = {"buildId": PRIVATE, "request": {"activeSources": [{}] * 866}}
    with caplog.at_level(logging.INFO, logger="rag_engine.graph"):
        await run(settings, [], payload)
    logged = "rag_graph_worker_finished sources=866 skipped=1 cpu_seconds=57.3 cpu_limit_seconds=613"
    assert logged in caplog.text and PRIVATE not in caplog.text
    # 不在白名单里的模板，线上只会记成 suppressed。
    assert any(template.startswith("rag_graph_worker_finished ") for template in SAFE_TEMPLATES)


REPORTING_WORKER = """
import json, sys
payload = json.load(sys.stdin)
for processed in (1, 2, 3):
    print(json.dumps({"progress": {"processed": processed, "skipped": 0}}), flush=True)
print(json.dumps({"result": payload["result"]}), end="")
"""
# 报过一次进度就再也不动。
HANGING_WORKER = """
import json, sys, time
json.load(sys.stdin)
print(json.dumps({"progress": {"processed": 1, "skipped": 0}}), flush=True)
time.sleep(60)
"""
# 每行都是合法的进度，合起来约 4 MB，远超总量上限。
FLOODING_WORKER = """
import json, sys
json.load(sys.stdin)
for processed in range(1000):
    print(json.dumps({"progress": {"processed": processed, "skipped": 0}}) + " " * 4096)
"""
# 管道一次放不下，子进程不读就写不完。
LARGE_INPUT = {"padding": "x" * 1_000_000}


def real_worker(monkeypatch, script):
    """换成跑一小段脚本的真子进程，走真管道；返回起过的进程。"""
    spawn, processes = asyncio.create_subprocess_exec, []

    async def spawn_script(*_arguments, **options):
        process = await spawn(sys.executable, "-c", script, **options)
        processes.append(process)
        return process

    monkeypatch.setattr(asyncio, "create_subprocess_exec", spawn_script)
    return processes


async def test_real_pipe_carries_a_large_input_and_every_progress_line(settings, monkeypatch):
    processes = real_worker(monkeypatch, REPORTING_WORKER)
    seen = []
    result = await run(settings, seen, {**LARGE_INPUT, "result": worker_result()}, remaining=30)
    assert seen == [(1, 0), (2, 0), (3, 0)] and result["nodeCount"] == 2
    assert processes[0].returncode == 0


async def test_flooding_worker_is_cut_off_and_reaped_without_delay(settings, monkeypatch, caplog):
    processes = real_worker(monkeypatch, FLOODING_WORKER)
    with caplog.at_level(logging.WARNING, logger="rag_engine.graph"):
        with pytest.raises(EngineError, match="GRAPH_BUILD_FAILED"):
            await run(settings, [], remaining=30)
    # 没等它说完就杀掉；管道里还压着输出也要当场收完，不能等满清理时限再报清理失败。
    assert processes[0].returncode == -signal.SIGKILL
    assert "rag_graph_parent_cleanup_failed" not in caplog.text


async def test_exit_before_reading_the_input_is_diagnosed_by_the_exit_code(settings, monkeypatch, caplog):
    real_worker(monkeypatch, "raise SystemExit(3)")
    with caplog.at_level(logging.WARNING, logger="rag_engine.graph"):
        with pytest.raises(EngineError, match="GRAPH_BUILD_FAILED"):
            await run(settings, [], LARGE_INPUT, remaining=30)
    # 输入写到一半断在管道上，那个错误不能盖过退出码。
    assert "returncode=3 signal=0 stdout_bytes=0" in caplog.text
    assert "rag_graph_parent_failed" not in caplog.text


async def test_worker_that_never_reads_its_input_is_killed_at_the_deadline(settings, monkeypatch):
    processes = real_worker(monkeypatch, "import time; time.sleep(60)")
    with pytest.raises(EngineError, match="GRAPH_BUILD_TIMEOUT"):
        await run(settings, [], LARGE_INPUT, remaining=0.1)
    assert processes[0].returncode == -signal.SIGKILL


async def test_cancelling_the_build_kills_a_worker_that_has_stopped_reporting(settings, monkeypatch):
    processes, reported = real_worker(monkeypatch, HANGING_WORKER), asyncio.Event()
    building = asyncio.create_task(graph_jobs.run_worker({}, settings, 30, lambda *_counts: reported.set()))
    async with asyncio.timeout(30):
        await reported.wait()
    building.cancel()
    with pytest.raises(asyncio.CancelledError):
        await building
    assert processes[0].returncode == -signal.SIGKILL


def test_worker_prints_at_most_one_line_a_second_and_always_the_last_one(capsys):
    clock = SkippingClock()
    tally = graph_extract.ExtractionTally(on_change=graph_worker.progress_reporter(clock.time))
    tally.begin(5)
    for now in (0, 0.5, 1, 1.5):
        clock.now = now
        tally.finish()
    assert tally.skip(4, "synthetic-node", "JSON_SYNTAX")
    tally.finish()
    lines = capsys.readouterr().out.splitlines()
    assert [graph_jobs.progress_counts(line) for line in lines] == [(1, 0), (3, 0), (5, 1)]


def build_with(monkeypatch, sources, extract):
    """跑真实的 build；来源是合成的，抽取和写库换成 extract(节点, 账目)。"""
    payload = stub_build(monkeypatch)

    async def read(*_args):
        return sources

    class Extractor:
        def __init__(self, *, tally, **_options):
            self.tally = tally

    def index(*, nodes, kg_extractors, **_options):
        extract(nodes, kg_extractors[0].tally)

    monkeypatch.setattr(graph_worker, "read_active_sources", read)
    monkeypatch.setattr(graph_extract, "ValidatedSimpleLLMPathExtractor", Extractor)
    monkeypatch.setattr(llama_index.core, "PropertyGraphIndex", index)
    return graph_worker.build(payload)


def test_build_reports_the_rows_it_skipped(monkeypatch, capsys):
    def extract(nodes, tally):
        tally.begin(len(nodes))
        tally.finish()
        assert tally.skip(1, nodes[1].id_, "JSON_SYNTAX")
        tally.finish()
        tally.finish()

    result = build_with(monkeypatch, rows(3), extract)
    assert result["skippedSourceCount"] == 1
    assert result["skippedSources"] == [
        {
            "documentId": "doc-1",
            "sourceName": "synthetic.xlsx",
            "sourceLocator": "Sheet 1 / 第 2 行",
            "reason": "JSON_SYNTAX",
        }
    ]
    lines = capsys.readouterr().out.splitlines()
    assert graph_jobs.progress_counts(lines[-1]) == (3, 1)


@pytest.mark.parametrize(
    "error,named",
    [
        (GraphContentError("GRAPH_EXTRACTION_INVALID", "JSON_SYNTAX"), True),
        (GraphModelError("MODEL_INPUT_REJECTED"), True),
        # 半路上因为别的原因失败时，跳过的那几行不是原因。
        (GraphModelError("MODEL_AUTHENTICATION"), False),
        (EngineError("GRAPH_SOURCE_CHANGED", 409), False),
    ],
    ids=["content", "refused", "model", "source-changed"],
)
def test_build_failing_over_too_many_rows_names_them(monkeypatch, error, named):
    def extract(nodes, tally):
        tally.begin(len(nodes))
        for index, node in enumerate(nodes):
            tally.skip(index, node.id_, "JSON_SYNTAX")
        raise error

    with pytest.raises(EngineError) as caught:
        build_with(monkeypatch, rows(2), extract)
    assert caught.value is error
    skipped = getattr(error, "skipped", {})
    assert skipped.get("skippedSourceCount") == (2 if named else None)
    assert [item["sourceLocator"] for item in skipped.get("skippedSources", [])] == (
        ["Sheet 1 / 第 1 行", "Sheet 1 / 第 2 行"] if named else []
    )


@pytest.mark.parametrize("sources,seconds", [(0, 180), (1, 181), (2, 181), (866, 613), (10000, 5180)])
def test_cpu_limit_grows_by_half_a_second_per_source(sources, seconds):
    assert graph_worker.cpu_limit_seconds(sources) == seconds


@pytest.mark.parametrize(
    "payload,count",
    [
        ({"request": {"activeSources": [{}, {}, {}]}}, 3),
        ({"request": {"activeSources": [{}] * 10001}}, 10000),
        ({"request": {"activeSources": "three"}}, 0),
        ({"request": {}}, 0),
        ({"request": None}, 0),
        ({}, 0),
        ([], 0),
    ],
)
def test_malformed_input_counts_as_no_sources_and_the_count_is_capped(payload, count):
    assert graph_worker.source_count(payload) == count


def test_worker_tightens_its_cpu_limit_before_building_and_reports_what_it_used(monkeypatch, capsys):
    events = []
    counts = {name: value for name, value in worker_result().items() if name != "cpuSeconds"}

    def build(_payload):
        events.append("build")
        return counts

    monkeypatch.setattr(resource, "setrlimit", lambda kind, limit: events.append((kind, limit)))
    monkeypatch.setattr(graph_worker.logging, "disable", lambda *_args: None)
    monkeypatch.setattr(graph_worker, "build", build)
    payload = json.dumps({"request": {"activeSources": [{}] * 866}}).encode()
    monkeypatch.setattr(graph_worker.sys, "stdin", SimpleNamespace(buffer=io.BytesIO(payload)))
    graph_worker.main()
    # 硬上限只能调低：先按最多的片数留够，读到 866 片再收紧，然后才建图。
    cpu = resource.RLIMIT_CPU
    assert events == [(cpu, (180, 5181)), (cpu, (613, 614)), "build"]
    result = graph_jobs.checked_result(json.loads(capsys.readouterr().out)["result"])
    assert result.pop("cpuSeconds") >= 0 and result == counts


class ProgressStore:
    """只收进度的合成仓库：记下每次要写的数字，前 failures 次写不进去。"""

    def __init__(self, failures=0):
        self.failures, self.attempts = failures, []

    async def record_progress(self, job, processed, skipped):
        assert job is JOB
        self.attempts.append((processed, skipped))
        if len(self.attempts) <= self.failures:
            raise ServiceUnavailable(PRIVATE)


async def test_progress_is_written_at_once_and_then_only_after_the_interval(settings, monkeypatch):
    assert graph_jobs.PROGRESS_WRITE_SECONDS == 2
    monkeypatch.setattr(graph_jobs, "PROGRESS_WRITE_SECONDS", 3600)
    store = ProgressStore()
    async with GraphManager(settings, None, store).progress_writes(JOB) as report:
        await settle()
        assert store.attempts == []
        report(1, 0)
        await settle()
        report(2, 0)
        await settle()
        assert store.attempts == [(1, 0)]


async def test_each_write_sends_the_latest_counts_and_a_failed_one_is_dropped(settings, monkeypatch):
    monkeypatch.setattr(graph_jobs, "PROGRESS_WRITE_SECONDS", 0)
    store = ProgressStore(failures=1)
    async with GraphManager(settings, None, store).progress_writes(JOB) as report:
        report(1, 0)
        await settle()
        report(2, 0)
        report(3, 1)
        await settle()
    assert store.attempts == [(1, 0), (3, 1)]


@pytest.mark.parametrize("stuck", [False, True], ids=["failing", "stuck"])
async def test_build_is_published_even_if_its_progress_cannot_be_written(settings, monkeypatch, stuck):
    events, counts = [], {"nodeCount": 2}

    class Repository:
        claimed = False

        async def claim(self):
            if self.claimed:
                raise asyncio.CancelledError()
            self.claimed = True
            return {"job": JOB, "remaining": 5}

        async def record_progress(self, *_args):
            events.append("progress")
            if stuck:
                await asyncio.Event().wait()
            raise ServiceUnavailable(PRIVATE)

        async def publish(self, _job, actual):
            events.append(actual)

        async def cleanup(self, _job):
            pass

    async def worker(_payload, _settings, _remaining, on_progress):
        on_progress(1, 0)
        await settle()
        return counts

    async def sources(*_args):
        return []

    monkeypatch.setattr(graph_jobs, "run_worker", worker)
    monkeypatch.setattr(graph_jobs, "read_active_sources", sources)
    async with asyncio.timeout(5):
        with pytest.raises(asyncio.CancelledError):
            await GraphManager(settings, None, Repository()).pump()
    assert events == ["progress", counts]


async def test_failed_build_is_marked_together_with_the_rows_behind_it(settings, monkeypatch):
    error, failures = EngineError("GRAPH_EXTRACTION_INVALID"), []
    error.skipped = {"skippedSourceCount": 1, "skippedSources": [skipped_source()]}

    class Repository:
        claimed = False

        async def claim(self):
            if self.claimed:
                raise asyncio.CancelledError()
            self.claimed = True
            return {"job": JOB, "remaining": 5}

        async def finish_failed(self, job, code, **options):
            failures.append((job["buildId"], code, options))

        async def cleanup(self, _job):
            pass

    async def worker(*_args):
        raise error

    monkeypatch.setattr(graph_jobs, "run_worker", worker)
    with pytest.raises(asyncio.CancelledError):
        await GraphManager(settings, None, Repository()).pump()
    assert failures == [("synthetic", "GRAPH_EXTRACTION_INVALID", {"skipped": error.skipped})]


def statement_repository():
    """单条语句的方法照真的跑，只把语句和参数记下来。"""
    repository, calls = object.__new__(GraphRepository), []
    repository.owner = "synthetic-owner"

    async def statement(query, **params):
        calls.append((query, params))

    repository.rows = statement
    return repository, calls


async def test_failure_stores_the_rows_only_when_they_caused_it():
    repository, calls = statement_repository()
    skipped = {"skippedSourceCount": 9, "skippedSources": [skipped_source()]}
    await repository.finish_failed(JOB, "GRAPH_EXTRACTION_INVALID", skipped=skipped)
    await repository.finish_failed(JOB, "GRAPH_MODEL_NETWORK")
    (_, named), (_, plain) = calls
    assert (named["skipped"], json.loads(named["details"])) == (9, [skipped_source()])
    assert (plain["skipped"], plain["details"]) == (None, None)


async def test_progress_statement_takes_the_lock_before_it_checks_the_job():
    repository, calls = statement_repository()
    await repository.record_progress(JOB, 40, 2)
    [(query, params)] = calls
    # 只写自己还在跑的任务。先核对、后等锁的话，排在发布后面的这一笔会拿旧数字盖掉最终结果。
    parts = ["SET j.lock=", "j.owner=$owner AND j.status='RUNNING'", "SET j.processedSourceCount=$processed"]
    assert [query.count(part) for part in parts] == [1, 1, 1]
    assert sorted(parts, key=query.index) == parts
    assert {"owner": "synthetic-owner", "processed": 40, "skipped": 2}.items() <= params.items()


# 一份文档的三片来源。
SOURCES = [
    source(index, documentId="doc-1", documentCode="guide-1", documentRevision=1001) for index in (1, 2, 3)
]


def job_row(**changes):
    """任务节点上的属性；缺省是 0.5.2 及更早写的样子，没有来源片数。"""
    return {
        "buildId": "synthetic",
        "knowledgeBase": "general",
        "status": "QUEUED",
        "documentCount": 1,
        "processedDocumentCount": 0,
        "nodeCount": 0,
        "edgeCount": 0,
        **changes,
    }


class Transaction:
    """只记语句和参数的假事务；各处核对都按通过回答。"""

    def __init__(self):
        self.calls, self.busy = [], 0

    async def run(self, query, **params):
        self.calls.append((query, params))
        return self

    async def single(self):
        return {"sequence": 1, "reconcileSequence": 0, "count": 1, "busy": self.busy, "job": job_row()}

    async def consume(self):
        pass

    async def __aiter__(self):
        for document in self.calls[-1][1]["documents"]:
            yield {"document": document, "revision": document["revision"], "barrier": {}}


def recording_repository(settings):
    """仅替换事务和租约核对，执行真实的仓库方法；另外返回那个事务。"""
    repository, transaction = object.__new__(GraphRepository), Transaction()
    repository.settings, repository.owner = settings, "synthetic-owner"

    @asynccontextmanager
    async def opened():
        yield transaction

    async def locked(_transaction):
        pass

    repository.transaction, repository.lock = opened, locked
    return repository, transaction


async def test_submitted_build_already_says_how_many_sources_it_will_extract(settings):
    repository, transaction = recording_repository(settings)
    request = GraphBuildRequest(knowledgeBase="general", activeSources=SOURCES)
    await repository.submit("tenant-a", request, "synthetic")
    query, params = transaction.calls[-1]
    assert "sourceCount:$sources,processedSourceCount:0,skippedSourceCount:0" in query
    assert (params["count"], params["sources"]) == (1, 3)


@pytest.mark.parametrize(
    "options,refused",
    [
        ({}, True),
        # 新的整库同步取代旧的；删向量没删成的恢复不能等。
        ({"reconcile": True}, False),
        ({"restoreFence": {"documentId": "doc-1", "barrierEpoch": 1, "documentRevision": 1001}}, False),
    ],
    ids=["one-document", "full-sync", "restore"],
)
async def test_document_waits_for_the_unfinished_full_sync_that_includes_it(settings, options, refused):
    repository, transaction = recording_repository(settings)
    transaction.busy = 1
    request = GraphBuildRequest(knowledgeBase="general", activeSources=SOURCES, **options)
    if not refused:
        assert (await repository.submit("tenant-a", request, "synthetic")).buildId == "synthetic"
        return
    with pytest.raises(EngineError, match="GRAPH_BUILD_IN_PROGRESS") as caught:
        await repository.submit("tenant-a", request, "synthetic")
    assert caught.value.status == 409
    # 登记一改，正在跑的整库同步就作废了：得先拒绝。
    assert not any("d.requestedBuild=$build" in query for query, _ in transaction.calls)


@pytest.mark.parametrize(
    "skipped",
    [
        {"skippedSourceCount": 1, "skippedSources": [skipped_source()]},
        # 真实库用例替换 run_worker 时给的仍是旧的三项结果。
        {},
    ],
    ids=["skipped", "three-counts"],
)
async def test_publishing_completes_the_source_counts_and_stores_the_details(settings, skipped):
    repository, transaction = recording_repository(settings)
    job = {
        **JOB,
        "sequence": 1,
        "requestJson": json.dumps({"knowledgeBase": "general", "activeSources": SOURCES}),
        "documentsJson": json.dumps([{"key": "synthetic-document"}]),
    }
    counts = {"processedDocumentCount": 1, "nodeCount": 4, "edgeCount": 2, **skipped}
    await repository.publish(job, counts)
    query, params = transaction.calls[-1]
    # 运行中最后一两秒的进度可能没写进去，发布时一律补成全部处理完。
    assert "j.sourceCount=$sources,j.processedSourceCount=$sources" in query
    assert "j.skippedSourceCount=$skipped,j.skippedSourcesJson=$details" in query
    assert (params["sources"], params["skipped"]) == (3, len(skipped.get("skippedSources", [])))
    assert json.loads(params["details"]) == skipped.get("skippedSources", [])


def test_build_status_lists_skipped_sources_and_still_reads_older_jobs():
    old = build_view(job_row())
    assert (old.sourceCount, old.processedSourceCount, old.skippedSourceCount) == (0, 0, 0)
    assert old.skippedSources == []
    details = json.dumps([skipped_source()], ensure_ascii=False)
    build = build_view(
        job_row(sourceCount=866, processedSourceCount=40, skippedSourceCount=1, skippedSourcesJson=details)
    )
    assert (build.sourceCount, build.processedSourceCount, build.skippedSourceCount) == (866, 40, 1)
    assert build.skippedSources == [GraphSkippedSource(**skipped_source())]
    with pytest.raises(ValidationError):
        build_view(job_row(skippedSourcesJson=json.dumps([skipped_source()] * 21)))
