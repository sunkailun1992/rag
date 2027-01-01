"""显式元数据白名单；不安装全局SDK或自动内容/异常采集器。"""

import asyncio
import contextvars
import json
import logging
import math
import re
import time
import weakref
from contextlib import contextmanager
from dataclasses import dataclass
from datetime import UTC, datetime
from urllib.parse import urlsplit, urlunsplit

import httpx
from opentelemetry import trace
from opentelemetry._logs import SeverityNumber
from opentelemetry.context import Context
from opentelemetry.exporter.otlp.proto.http._common import _resolve_headers
from opentelemetry.exporter.otlp.proto.http._log_exporter import OTLPLogExporter
from opentelemetry.exporter.otlp.proto.http.trace_exporter import OTLPSpanExporter
from opentelemetry.metrics import NoOpMeterProvider
from opentelemetry.sdk._logs import LoggerProvider, LogRecordLimits
from opentelemetry.sdk._logs.export import BatchLogRecordProcessor, LogRecordExporter
from opentelemetry.sdk.resources import Resource
from opentelemetry.sdk.trace import SpanLimits, TracerProvider
from opentelemetry.sdk.trace.export import BatchSpanProcessor
from opentelemetry.sdk.trace.sampling import ALWAYS_ON, ParentBased, TraceIdRatioBased
from opentelemetry.trace import Link, SpanKind, Status, StatusCode
from opentelemetry.trace.propagation.tracecontext import TraceContextTextMapPropagator
from prometheus_client import CollectorRegistry, Counter, Histogram

from rag_engine.errors import GRAPH_MODEL_CODES, VALIDATION_REASONS, EngineError

VERSION = "0.5.5"
HTTP_METHODS = frozenset(
    {"GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS", "TRACE", "CONNECT", "OTHER"}
)
HTTP_ROUTES = frozenset(
    {
        "/health",
        "/metrics",
        "/v1/openapi.json",
        "/v1/parses",
        "/v1/retrievals",
        "/v1/graphs/builds",
        "/v1/graphs/builds/{buildId}",
        "/v1/graphs/submissions/{submissionKey}",
        "/v1/graphs/queries",
        "/v1/graphs/deactivations",
        "UNMATCHED",
    }
)
STAGES = frozenset(
    {
        "parse",
        "retrieval",
        "embedding",
        "recall",
        "graph_expand",
        "rerank",
        "graph_submit",
        "graph_query",
        "graph_build",
        "worker_run",
        "source_recheck",
        "publish",
        "upstream",
        "vector_warmup",
    }
)
RESULTS = frozenset({"success", "failed", "cancelled", "timeout", "degraded", "empty", "client_error"})
PROPAGATOR = TraceContextTextMapPropagator()
_CURRENT = contextvars.ContextVar("rag_observability", default=None)
_LOG_EXPORTING = contextvars.ContextVar("rag_log_exporting", default=False)
_RUNTIME_FILTERED = object()
logger = logging.getLogger("rag_engine.events")
_SERVICE_ENVIRONMENT = "github-dev"
WORKER_FAILURE_CLASSES = frozenset(
    {
        "EngineError",
        "TimeoutError",
        "ServiceUnavailable",
        "SessionExpired",
        "TransientError",
        "ClientError",
        "DatabaseError",
        "UnexpectedError",
    }
)


# 图谱启动失败的诊断只报固定词与服务端错误码：阶段、异常类名、Neo4j 错误码、多久后重试。
GRAPH_START_FAILED = "rag_graph_failed code=%s stage=%s class=%s neo4j_code=%s retry_in_ms=%d"
NEO4J_CODE = re.compile(r"Neo(?:\.[A-Za-z]{1,64}){3}")
# 这两条另带 failure_class 与 neo4j_code 两个字段，分得清连接断开、没有回应还是被服务端掐掉。
GRAPH_HEARTBEAT_RETRY = "rag_graph_worker_heartbeat_retry code=GRAPH_STORE_UNAVAILABLE"
GRAPH_LEASE_LOST = "rag_graph_worker_failed code=GRAPH_WORKER_LEASE_LOST"
GRAPH_RECOVERED = "rag_graph_worker_recovered down_ms=%d attempts=%d"


def failure_details(error):
    """异常的固定类名与 Neo4j 错误码（没有就是 None）；原文可能带连接地址，不外传。"""
    known = (kind.__name__ for kind in type(error).__mro__ if kind.__name__ in WORKER_FAILURE_CLASSES)
    code = getattr(error, "code", None)
    return {
        "failure_class": next(known, "UnexpectedError"),
        "neo4j_code": code if type(code) is str and NEO4J_CODE.fullmatch(code) else None,
    }


SAFE_TEMPLATES = frozenset(
    [
        "%s code=%s reason=%s",
        "%s code=%s reason=%s source_hash=%s",
        "rag_engine_auth_failed code=CLIENT_NOT_ALLOWED",
        "rag_engine_auth_failed code=JWKS_UNAVAILABLE",
        "rag_engine_auth_failed code=TOKEN_INVALID",
        "rag_engine_failed code=%s status=%d",
        "rag_graph_build_failed code=%s",
        "rag_graph_data_warmup_failed code=GRAPH_STORE_UNAVAILABLE",
        GRAPH_START_FAILED,
        "rag_graph_model_failed code=%s",
        "rag_graph_parent_cleanup_failed data=%s",
        "rag_graph_parent_failed data=%s",
        "rag_graph_parent_stage_failed data=%s",
        "rag_graph_plan_warmup_failed code=GRAPH_STORE_UNAVAILABLE",
        "rag_graph_scheduler_failed code=GRAPH_STORE_UNAVAILABLE",
        "rag_graph_worker_diagnostic data=%s",
        GRAPH_LEASE_LOST,
        "rag_graph_worker_finished sources=%d skipped=%d cpu_seconds=%.1f cpu_limit_seconds=%d",
        GRAPH_HEARTBEAT_RETRY,
        "rag_graph_worker_process_failed stage=%s returncode=%s signal=%s stdout_bytes=%s",
        GRAPH_RECOVERED,
        "rag_parse_finished elapsed_ms=%d",
        "rag_parser_worker_failed phase=%s reason=cancelled elapsed_ms=%d",
        "rag_parser_worker_failed phase=%s reason=exit exit_code=%d elapsed_ms=%d",
        "rag_parser_worker_failed phase=%s reason=timeout elapsed_ms=%d",
        "rag_retrieval_finished elapsed_ms=%d",
        "rag_vector_warmup_failed code=VECTOR_STORE_UNAVAILABLE",
    ]
)
SAFE_CODES = GRAPH_MODEL_CODES | frozenset(
    [
        "CHUNK_LIMIT_EXCEEDED",
        "DOCUMENT_HAS_NO_TEXT",
        "EMBEDDING_INVALID_RESPONSE",
        "EMBEDDING_METADATA_MISMATCH",
        "EMBEDDING_SCHEMA_MISMATCH",
        "FILE_SIZE_EXCEEDED",
        "GRAPH_BUILD_FAILED",
        "GRAPH_BUILD_IN_PROGRESS",
        "GRAPH_BUILD_NOT_FOUND",
        "GRAPH_BUILD_TIMEOUT",
        "GRAPH_CONTENT_LIMIT",
        "GRAPH_EXTRACTION_INVALID",
        "GRAPH_EXTRACTION_LIMIT",
        "GRAPH_EXTRACTION_UNGROUNDED",
        "GRAPH_NOT_CONFIGURED",
        "GRAPH_PUBLICATION_SUPERSEDED",
        "GRAPH_QUEUE_FULL",
        "GRAPH_READBACK_FAILED",
        "GRAPH_REQUEST_TIMEOUT",
        "GRAPH_REQUEST_TOO_LARGE",
        "GRAPH_RESPONSE_TOO_LARGE",
        "GRAPH_SCOPE_LIMIT",
        "GRAPH_SOURCE_CHANGED",
        "GRAPH_SOURCE_DEACTIVATED",
        "GRAPH_STORE_UNAVAILABLE",
        "GRAPH_WORKER_ALREADY_RUNNING",
        "GRAPH_WORKER_LEASE_LOST",
        "GRAPH_WORKER_UNAVAILABLE",
        "INVALID_BASE64",
        "INVALID_BATCH_SIZE",
        "INVALID_REQUEST",
        "INVALID_SCOPE",
        "OCR_INVALID_RESPONSE",
        "OCR_NOT_CONFIGURED",
        "OCR_PAGE_HAS_NO_TEXT",
        "OCR_UNAVAILABLE",
        "PARSER_BUSY",
        "PARSER_FAILED",
        "PARSER_RESOURCE_LIMIT",
        "PARSER_TIMEOUT",
        "RETRIEVAL_BUSY",
        "RETRIEVAL_NOT_CONFIGURED",
        "RETRIEVAL_TIMEOUT",
        "RETRIEVAL_UNAVAILABLE",
        "SCOPE_REQUIRED",
        "SPARSE_BACKFILL_NOT_COMPLETE",
        "SPARSE_INDEX_INCOMPLETE",
        "SPARSE_SCHEMA_MISMATCH",
        "SPARSE_SCHEMA_NOT_READY",
        "SPARSE_TEXT_UNSUPPORTED",
        "SPARSE_WRITE_INCOMPLETE",
        "TENANT_ISOLATION_VIOLATION",
        "TEXT_LIMIT_EXCEEDED",
        "UNSUPPORTED_FORMAT",
        "UPSTREAM_INVALID_RESPONSE",
        "UPSTREAM_REJECTED",
        "UPSTREAM_RESPONSE_TOO_LARGE",
        "VECTOR_INCONSISTENT_RESPONSE",
        "VECTOR_INVALID_RESPONSE",
        "WRITERS_PAUSED_CONFIRMATION_REQUIRED",
    ]
)
SAFE_VALUES = (
    SAFE_CODES
    | VALIDATION_REASONS
    | WORKER_FAILURE_CLASSES
    | frozenset({"schema", "lease", "recover", "-"})
    | frozenset(
        {
            "inspect",
            "split",
            "ENCODE_INPUT",
            "SPAWN",
            "COMMUNICATE",
            "DECODE_OUTPUT",
            "VALIDATE_RESULT",
            "PROCESS_CLEANUP",
            "rag_graph_model_failed",
            "rag_graph_validation_failed",
        }
    )
)


def utc_timestamp():
    return datetime.now(UTC).isoformat(timespec="milliseconds").replace("+00:00", "Z")


def event_metadata(observation=None):
    observation = observation or _CURRENT.get()
    value = {
        "@timestamp": utc_timestamp(),
        "service": {
            "name": "rag-engine",
            "version": VERSION,
            "environment": observation.environment if observation else _SERVICE_ENVIRONMENT,
        },
    }
    context = trace.get_current_span().get_span_context()
    if context.is_valid:
        value.update(trace_id=f"{context.trace_id:032x}", span_id=f"{context.span_id:016x}")
    return value


class SafeJsonFormatter(logging.Formatter):
    """在最终handler去除Uvicorn前缀；其他未受管的日志沿用原formatter。"""

    def __init__(self, original):
        super().__init__()
        self.original = original or logging.Formatter()

    def format(self, record):
        # SDK会在启动后懒创建exporter子logger；logger父级filter不会过滤子级record。
        if not getattr(record, "_rag_safe_json", False) and (
            record.name == "opentelemetry" or record.name.startswith("opentelemetry.")
        ):
            SafeDependencyLog().filter(record)
        if getattr(record, "_rag_safe_json", False):
            return record.getMessage()
        return self.original.format(record)


def protect_final_handlers(log):
    while log is not None:
        for handler in log.handlers:
            if not isinstance(handler.formatter, SafeJsonFormatter):
                handler.setFormatter(SafeJsonFormatter(handler.formatter))
        if not log.propagate:
            break
        log = log.parent


def log_severity(level):
    """从实际数值等级归一；不信任可被调用者改写的levelname。"""
    for threshold, text, number in (
        (logging.CRITICAL, "FATAL", SeverityNumber.FATAL),
        (logging.ERROR, "ERROR", SeverityNumber.ERROR),
        (logging.WARNING, "WARN", SeverityNumber.WARN),
        (logging.INFO, "INFO", SeverityNumber.INFO),
        (logging.DEBUG, "DEBUG", SeverityNumber.DEBUG),
        (1, "TRACE", SeverityNumber.TRACE),
    ):
        if type(level) is int and level >= threshold:
            return text, number
    return "UNSPECIFIED", SeverityNumber.UNSPECIFIED


def diagnostic_code(template, arguments):
    """只提升现有graph错误模板的白名单码，不解析自由正文/诊断帧。"""
    fixed = {
        "rag_graph_scheduler_failed code=GRAPH_STORE_UNAVAILABLE": "GRAPH_STORE_UNAVAILABLE",
        GRAPH_LEASE_LOST: "GRAPH_WORKER_LEASE_LOST",
        GRAPH_HEARTBEAT_RETRY: "GRAPH_STORE_UNAVAILABLE",
    }
    if template in fixed and not arguments:
        return fixed[template]
    if template in {"rag_graph_build_failed code=%s", "rag_graph_model_failed code=%s"}:
        return arguments[0] if len(arguments) == 1 and arguments[0] in SAFE_CODES else None
    if template == GRAPH_START_FAILED:
        return arguments[0] if len(arguments) == 5 and arguments[0] in SAFE_CODES else None
    if template in {"%s code=%s reason=%s", "%s code=%s reason=%s source_hash=%s"}:
        if len(arguments) in {3, 4} and arguments[0] in {
            "rag_graph_model_failed",
            "rag_graph_validation_failed",
        }:
            return arguments[1] if arguments[1] in SAFE_CODES else None
    return None


class SafeRuntimeLog(logging.Filter):
    """只序列化现有已审核模板及受限诊断；陌生模板与异常原文失败关闭。"""

    def __init__(self):
        super().__init__()
        self.observation = None

    def bind(self, observation):
        self.observation = weakref.ref(observation) if observation is not None else None

    def filter(self, record):
        if getattr(record, "_rag_runtime_filtered", None) is _RUNTIME_FILTERED:
            return True
        template = record.msg
        trusted = (
            isinstance(record.msg, str) and record.msg in SAFE_TEMPLATES and isinstance(record.args, tuple)
        )
        arguments = list(record.args) if isinstance(record.args, tuple) else []
        for index, argument in enumerate(arguments if trusted else ()):
            if type(argument) in {int, float}:
                trusted &= math.isfinite(argument)
            elif argument is None:
                pass
            elif type(argument) is str and argument in SAFE_VALUES:
                pass
            elif (
                type(argument) is str
                and "source_hash=%s" in record.msg
                and index == len(arguments) - 1
                and re.fullmatch(r"[0-9a-f]{64}", argument)
            ):
                pass
            elif (
                type(argument) is str
                and record.msg == GRAPH_START_FAILED
                and index == 3
                and NEO4J_CODE.fullmatch(argument)
            ):
                pass
            elif type(argument) is str and "data=%s" in record.msg:
                from rag_engine.graph_worker import sanitize_worker_diagnostic

                try:
                    diagnostic = json.loads(argument)
                    sanitized = sanitize_worker_diagnostic(diagnostic)
                    trusted &= sanitized == diagnostic
                    if sanitized is not None:
                        arguments[index] = json.dumps(sanitized, separators=(",", ":"))
                except (ValueError, TypeError):
                    trusted = False
            else:
                trusted = False
        record.args = tuple(arguments)
        try:
            diagnostic = record.getMessage() if trusted else "suppressed"
        except (TypeError, ValueError):
            diagnostic = "suppressed"
            trusted = False
        value = {
            **event_metadata(),
            "log": {"level": log_severity(record.levelno)[0]},
            "event": "rag_diagnostic",
            "diagnostic": diagnostic,
        }
        if trusted and template in {GRAPH_HEARTBEAT_RETRY, GRAPH_LEASE_LOST}:
            failure_class = getattr(record, "failure_class", None)
            if type(failure_class) is str and failure_class in WORKER_FAILURE_CLASSES:
                value["failure_class"] = failure_class
            neo4j_code = getattr(record, "neo4j_code", None)
            if type(neo4j_code) is str and NEO4J_CODE.fullmatch(neo4j_code):
                value["neo4j_code"] = neo4j_code
        record._rag_runtime_filtered = _RUNTIME_FILTERED
        record._rag_safe_json = True
        record.msg, record.args = json.dumps(value, separators=(",", ":")), ()
        record.exc_info = record.exc_text = record.stack_info = None
        if trusted and record.name in {"rag_engine", "rag_engine.graph"} and not _LOG_EXPORTING.get():
            try:
                code = diagnostic_code(template, arguments)
                observation = _CURRENT.get() or (self.observation() if self.observation else None)
                if code is not None and observation is not None:
                    observation._export_diagnostic(code, record.levelno, value.get("failure_class"))
            except Exception:
                # 不改变应用日志/请求结果，不用另一条日志报告日志导出失败。
                pass
        return True


class SafeDependencyLog(logging.Filter):
    """依赖诊断可能含URL和异常原文，统一替换而非以正则猜测秘密。"""

    def filter(self, record):
        record.msg = json.dumps(
            {
                **event_metadata(),
                "log": {"level": log_severity(record.levelno)[0]},
                "event": "rag_dependency_diagnostic",
                "result": "failed",
            },
            separators=(",", ":"),
        )
        record.args = ()
        record._rag_safe_json = True
        record.exc_info = record.exc_text = record.stack_info = None
        return record.levelno >= logging.WARNING


def protect_dependency_logs(environment, observation=None):
    global _SERVICE_ENVIRONMENT
    _SERVICE_ENVIRONMENT = environment
    runtime_root = logging.getLogger("rag_engine")
    runtime_root.setLevel(logging.INFO)
    if not runtime_root.hasHandlers():
        handler = logging.StreamHandler()
        handler.setFormatter(logging.Formatter("%(message)s"))
        runtime_root.addHandler(handler)
    for name in ("rag_engine", "rag_engine.graph"):
        runtime = logging.getLogger(name)
        runtime_filter = next((item for item in runtime.filters if isinstance(item, SafeRuntimeLog)), None)
        if runtime_filter is None:
            runtime_filter = SafeRuntimeLog()
            runtime.addFilter(runtime_filter)
        runtime_filter.bind(observation)
        protect_final_handlers(runtime)
    dependency_names = {
        name
        for name in logging.Logger.manager.loggerDict
        if name.startswith(("httpcore.", "urllib3.", "neo4j.", "llama_index.", "opentelemetry."))
    }
    dependency_names.update(("httpcore.connection", "urllib3.connectionpool"))
    for name in (
        *dependency_names,
        "httpx",
        "uvicorn.access",
        "uvicorn.error",
        "opentelemetry.exporter.otlp.proto.http.trace_exporter",
        "opentelemetry.exporter.http_transport",
        "opentelemetry.sdk._shared_internal",
    ):
        dependency = logging.getLogger(name)
        if not any(isinstance(item, SafeDependencyLog) for item in dependency.filters):
            dependency.addFilter(SafeDependencyLog())
        protect_final_handlers(dependency)


def failure_result(error):
    if isinstance(error, asyncio.CancelledError):
        return "cancelled"
    if isinstance(error, (TimeoutError, httpx.TimeoutException)) or (
        isinstance(error, EngineError) and error.code.endswith("_TIMEOUT")
    ):
        return "timeout"
    return "failed"


@dataclass
class Operation:
    result: str = "success"


class BoundedLogRecordProcessor(BatchLogRecordProcessor):
    """固定SDK 1.45.2的public shutdown不收预算；仅收紧其官方batch退出等待。"""

    def shutdown(self):
        # 同版本force_flush(timeout)尚不遵守预算，不能用它假装限时退出。
        self._batch_processor.shutdown(timeout_millis=1000)


class DiagnosticGuardExporter(LogRecordExporter):
    """SDK导出线程的日志不能再进入应用诊断队列，包括委托抛错路径。"""

    def __init__(self, delegate):
        self.delegate = delegate

    def guarded(self, call, *args):
        token = _LOG_EXPORTING.set(True)
        try:
            return call(*args)
        finally:
            _LOG_EXPORTING.reset(token)

    def export(self, batch):
        return self.guarded(self.delegate.export, batch)

    def shutdown(self):
        return self.guarded(self.delegate.shutdown)

    def force_flush(self, timeout_millis=30000):
        return self.guarded(self.delegate.force_flush, timeout_millis)


class Observability:
    def __init__(self, settings, *, exporter=None, log_exporter=None):
        self.environment = settings.observability_environment
        self._diagnostic_closed = False
        protect_dependency_logs(self.environment, self)
        self.registry = CollectorRegistry()
        self.requests = Counter(
            "rag_engine_requests", "HTTP请求终态", ["route", "method", "result"], registry=self.registry
        )
        self.stages = Histogram(
            "rag_engine_stage_duration_seconds",
            "阶段耗时秒",
            ["stage", "result"],
            buckets=(0.01, 0.05, 0.1, 0.4, 0.8, 1, 3, 10, 60, 300, 1800),
            registry=self.registry,
        )
        self.retrievals = Counter(
            "rag_engine_retrievals", "检索业务结果", ["mode", "result"], registry=self.registry
        )
        self.graph_builds = Counter(
            "rag_engine_graph_builds", "父进程构建终态", ["result"], registry=self.registry
        )
        self.provider = None
        self.log_provider = None
        self.event_logger = None
        if settings.observability_enabled:
            endpoint = urlsplit(settings.otlp_traces_endpoint)
            if not endpoint.path.endswith("/v1/traces"):
                raise ValueError("OTLP traces endpoint must end with /v1/traces")
            logs_endpoint = urlunsplit(endpoint._replace(path=endpoint.path[:-6] + "logs"))
            # 固定版本官方解析器；两信号复用相同认证，拒绝日志专属环境追加额外头。
            headers = _resolve_headers(None, "OTEL_EXPORTER_OTLP_TRACES_HEADERS")
            if _resolve_headers(headers, "OTEL_EXPORTER_OTLP_LOGS_HEADERS") != headers:
                raise ValueError("OTLP logs headers must match trace transport headers")
            resource = Resource(
                {
                    "service.name": "rag-engine",
                    "service.version": VERSION,
                    "deployment.environment.name": settings.observability_environment,
                }
            )
            # Resource.create会隐式读取环境属性和进程信息；这里仅保留显式白名单。
            self.provider = TracerProvider(
                resource=resource,
                # 个人开发环境全采样，包括上游sampled=0；保留原trace/parent，不新建根替代。
                sampler=(
                    ALWAYS_ON
                    if settings.observability_environment == "github-dev"
                    else ParentBased(TraceIdRatioBased(settings.trace_sample_ratio))
                ),
                shutdown_on_exit=False,
                span_limits=SpanLimits(
                    max_attributes=8,
                    max_span_attributes=8,
                    max_span_attribute_length=128,
                    max_events=0,
                    max_links=1,
                    max_attribute_length=128,
                    max_event_attributes=0,
                    max_link_attributes=0,
                ),
            )
            if exporter is None:
                # Collector地址/总HTTP等待显式设置；不从业务请求复制任何头。
                exporter = OTLPSpanExporter(
                    endpoint=settings.otlp_traces_endpoint,
                    headers=headers,
                    timeout=settings.otlp_timeout_seconds,
                    max_request_size=1024 * 1024,
                    meter_provider=NoOpMeterProvider(),
                )
            self.provider.add_span_processor(
                BatchSpanProcessor(
                    exporter,
                    max_queue_size=256,
                    max_export_batch_size=32,
                    schedule_delay_millis=500,
                    export_timeout_millis=1000,
                )
            )
            self.log_provider = LoggerProvider(
                resource=resource,
                shutdown_on_exit=False,
                meter_provider=NoOpMeterProvider(),
                log_record_limits=LogRecordLimits(max_attributes=24, max_attribute_length=512),
            )
            if log_exporter is None:
                log_exporter = OTLPLogExporter(
                    endpoint=logs_endpoint,
                    headers=headers,
                    timeout=settings.otlp_timeout_seconds,
                    max_request_size=1024 * 1024,
                    meter_provider=NoOpMeterProvider(),
                )
            self.log_provider.add_log_record_processor(
                BoundedLogRecordProcessor(
                    DiagnosticGuardExporter(log_exporter),
                    max_queue_size=256,
                    max_export_batch_size=32,
                    schedule_delay_millis=500,
                    export_timeout_millis=1000,
                    meter_provider=NoOpMeterProvider(),
                )
            )
            self.event_logger = self.log_provider.get_logger("rag_engine.safe_events", VERSION)
        provider = self.provider or trace.NoOpTracerProvider()
        self.tracer = provider.get_tracer("rag_engine", VERSION)

    @contextmanager
    def activate(self):
        token = _CURRENT.set(self)
        try:
            yield self
        finally:
            _CURRENT.reset(token)

    def event(self, stage, result, elapsed_ms):
        value = {
            **event_metadata(self),
            "event": "rag_operation_finished",
            "stage": stage if stage in STAGES else "upstream",
            "result": result if result in RESULTS else "failed",
            "elapsed_ms": max(0, int(elapsed_ms)),
        }
        emit_safe_event(value, self)

    @contextmanager
    def operation(self, stage, *, root=False, links=()):
        stage = stage if stage in STAGES else "upstream"
        operation = Operation()
        started = time.monotonic()
        context = Context() if root else None
        with self.tracer.start_as_current_span(
            "rag." + stage,
            context=context,
            links=[Link(link) for link in links if link.is_valid],
            record_exception=False,
            set_status_on_exception=False,
        ) as span:
            try:
                yield operation
            except BaseException as error:
                operation.result = failure_result(error)
                raise
            finally:
                result = operation.result if operation.result in RESULTS else "failed"
                span.set_attribute("rag.stage", stage)
                span.set_attribute("rag.result", result)
                if result in {"failed", "timeout"}:
                    span.set_status(Status(StatusCode.ERROR))
                elapsed = time.monotonic() - started
                self.stages.labels(stage, result).observe(elapsed)
                if stage == "graph_build":
                    self.graph_builds.labels(result).inc()
                self.event(stage, result, elapsed * 1000)

    def retrieval_result(self, result):
        mode = result.mode if result.mode in {"dense", "hybrid"} else "dense"
        outcome = "degraded" if result.degraded else ("success" if result.hits else "empty")
        self.retrievals.labels(mode, outcome).inc()
        if result.graphDegraded:
            self.retrievals.labels("graph", "degraded").inc()
        elif result.graphAugmented:
            self.retrievals.labels("graph", "success").inc()

    def shutdown(self):
        self._diagnostic_closed = True
        for provider in (self.provider, self.log_provider):
            if provider:
                try:
                    provider.shutdown()
                except Exception:
                    pass

    def _export_diagnostic(self, code, level, failure_class=None):
        if (
            self._diagnostic_closed
            or self.event_logger is None
            or _LOG_EXPORTING.get()
            or code not in SAFE_CODES
        ):
            return
        attributes = {
            "event": "rag_diagnostic",
            "summary": "RAG graph diagnostic: " + code,
            "error_code": code,
            "error_type": "timeout" if code.endswith("_TIMEOUT") else "server",
        }
        if (
            code == "GRAPH_WORKER_LEASE_LOST"
            and type(failure_class) is str
            and failure_class in WORKER_FAILURE_CLASSES
        ):
            attributes["failure_class"] = failure_class
        context = trace.get_current_span().get_span_context()
        if context.is_valid:
            attributes.update(trace_id=f"{context.trace_id:032x}", span_id=f"{context.span_id:016x}")
        text, number = log_severity(level)
        token = _LOG_EXPORTING.set(True)
        try:
            self.event_logger.emit(
                timestamp=time.time_ns(),
                severity_number=number,
                severity_text=text,
                body=None,
                attributes=attributes,
            )
        finally:
            _LOG_EXPORTING.reset(token)

    def export_event(self, value):
        """只接收显式安全事件，不挂通用LoggingHandler、不采标准库或worker日志。"""
        if self.event_logger is None:
            return
        attributes = safe_event_attributes(value)
        if attributes is None:
            return
        context = trace.get_current_span().get_span_context()
        if context.is_valid:
            attributes.update(trace_id=f"{context.trace_id:032x}", span_id=f"{context.span_id:016x}")
        self.event_logger.emit(
            timestamp=time.time_ns(),
            severity_number=SeverityNumber.INFO,
            severity_text="INFO",
            body=None,
            attributes=attributes,
        )


@contextmanager
def stage(name):
    observation = _CURRENT.get()
    if observation is None:
        yield Operation()
    else:
        with observation.operation(name) as operation:
            yield operation


class ObservedTransport(httpx.AsyncBaseTransport):
    """HTTPX标准传输边界；只记录固定操作及状态类别，不读取URL/正文/头。"""

    def __init__(self, transport, observation):
        self.transport, self.observation = transport, observation

    async def handle_async_request(self, request):
        with self.observation.tracer.start_as_current_span(
            "HTTP upstream",
            kind=SpanKind.CLIENT,
            record_exception=False,
            set_status_on_exception=False,
        ) as span:
            carrier = {}
            PROPAGATOR.inject(carrier)
            # 独立服务调用不转发任何baggage；配置凭据头保持原协议。
            request.headers.pop("baggage", None)
            request.headers.pop("traceparent", None)
            request.headers.pop("tracestate", None)
            request.headers.update(carrier)
            try:
                response = await self.transport.handle_async_request(request)
            except BaseException as error:
                span.set_attribute("rag.result", failure_result(error))
                span.set_status(Status(StatusCode.ERROR))
                raise
            span.set_attribute("http.response.status_code", response.status_code)
            if response.status_code >= 400:
                span.set_status(Status(StatusCode.ERROR))
            return response

    async def aclose(self):
        await self.transport.aclose()


def safe_event_attributes(value):
    """OTLP只用有限标量字段；丢弃正文、诊断、动态身份及调用者提供的summary。"""
    event = value.get("event")
    if event == "rag_operation_finished":
        if value.get("stage") not in STAGES or value.get("result") not in RESULTS:
            return None
        elapsed = value.get("elapsed_ms")
        if type(elapsed) is not int or not 0 <= elapsed <= 2**63 - 1:
            return None
        result = value["result"]
        return {
            "event": event,
            "stage": value["stage"],
            "duration_ms": elapsed,
            "outcome": "failure" if result in {"failed", "client_error"} else result,
        }
    if event != "http.server.exchange":
        return None
    method, route, outcome = (value.get(key) for key in ("http_method", "http_route", "outcome"))
    if (
        method not in HTTP_METHODS
        or route not in HTTP_ROUTES
        or outcome not in {"success", "failure", "rejected", "cancelled", "timeout"}
    ):
        return None
    attributes = {"event": event, "http_method": method, "http_route": route, "outcome": outcome}
    for key in ("duration_ms", "request_bytes", "response_bytes"):
        count = value.get(key)
        if type(count) is int and 0 <= count <= 2**63 - 1:
            attributes[key] = count
    status = value.get("http_status")
    if type(status) is int and 100 <= status <= 599:
        attributes["http_status"] = status
    for key in ("request_body_complete", "response_body_complete"):
        if type(value.get(key)) is bool:
            attributes[key] = value[key]
    for key in ("request_body_omitted", "response_body_omitted"):
        if value.get(key) in {"policy", "empty", "not_consumed", "stream", "incomplete"}:
            attributes[key] = value[key]
    if value.get("error_type") in {"cancelled", "timeout", "validation", "server"}:
        attributes["error_type"] = value["error_type"]
    if value.get("error_code") in SAFE_CODES:
        attributes["error_code"] = value["error_code"]
    attributes["summary"] = (
        f"{method} {route} {attributes.get('http_status', 'unknown')} "
        f"{attributes.get('duration_ms', 0)}ms {outcome}"
    )
    return attributes


def emit_safe_event(value, observation=None):
    """安全sink失败不能改变请求结果，也不回退打印原文或异常。"""
    try:
        logger.info(json.dumps(value, separators=(",", ":")), extra={"_rag_safe_json": True})
    except Exception:
        pass
    try:
        observation = observation or _CURRENT.get()
        if observation is not None:
            observation.export_event(value)
    except Exception:
        pass


def matched_route(scope):
    """只采用框架已经匹配的声明模板，不把原始路径或客户端值用作日志路由。"""
    path = getattr(scope.get("route"), "path", None)
    if not isinstance(path, str):
        return "UNMATCHED"
    if path in HTTP_ROUTES:
        return path
    return "UNMATCHED"


class ObservationBoundary:
    """最外层ASGI终态：只计实际receive/send字节，不消费、缓存或导出任何正文。"""

    def __init__(self, app, observation):
        self.app, self.observation = app, observation

    async def __call__(self, scope, receive, send):
        if scope["type"] != "http":
            await self.app(scope, receive, send)
            return
        method = (
            scope["method"]
            if scope["method"]
            in {"GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS", "TRACE", "CONNECT"}
            else "OTHER"
        )
        # 只接受W3C trace字段，不提取baggage，也不向span复制请求header。
        carrier = {}
        for key in (b"traceparent", b"tracestate"):
            values = [value for name, value in scope["headers"] if name.lower() == key]
            if len(values) == 1:
                carrier[key.decode()] = values[0].decode("latin1")
        result, status, failure = "failed", None, None
        request_bytes = response_bytes = 0
        request_complete = response_complete = disconnected = False
        response_bytes_known = True
        response_stream = False
        started = time.monotonic()

        async def observed_receive():
            nonlocal request_bytes, request_complete, disconnected
            message = await receive()
            if message["type"] == "http.request":
                request_bytes += len(message.get("body", b""))
                if not message.get("more_body", False):
                    request_complete = True
            elif message["type"] == "http.disconnect":
                disconnected = True
            return message

        async def observed_send(message):
            nonlocal status, response_bytes, response_complete, response_stream, response_bytes_known
            # 先写成功再计数；失败分片不能按已发送处理。
            try:
                await send(message)
            except BaseException:
                # server可能已经写出当前消息的一部分，之前成功片段不代表可证明的总数。
                response_bytes_known = response_complete = False
                raise
            if message["type"] == "http.response.start":
                value = message["status"]
                if type(value) is int and 100 <= value <= 599:
                    status = value
                response_stream = any(
                    key.lower() == b"content-type" and value.lower().startswith(b"text/event-stream")
                    for key, value in message.get("headers", ())
                )
            elif message["type"] == "http.response.body":
                response_bytes += len(message.get("body", b""))
                if not message.get("more_body", False):
                    response_complete = True

        with (
            self.observation.activate(),
            self.observation.tracer.start_as_current_span(
                method + " UNMATCHED",
                context=PROPAGATOR.extract(carrier, context=Context()),
                kind=SpanKind.SERVER,
                attributes={"http.request.method": method},
                record_exception=False,
                set_status_on_exception=False,
            ) as span,
        ):
            try:
                await self.app(scope, observed_receive, observed_send)
                result = (
                    "cancelled"
                    if disconnected
                    else "timeout"
                    if status in {408, 504}
                    else "failed"
                    if status is None or status >= 500 or not response_complete or not response_bytes_known
                    else "client_error"
                    if status >= 400
                    else "success"
                )
                if result == "cancelled":
                    response_complete = False
                business = scope.get("state", {}).get("observation_result")
                if result == "success" and business in {"degraded", "empty"}:
                    result = business
            except BaseException as error:
                failure = error
                result = failure_result(error)
                if result == "cancelled":
                    response_complete = False
                raise
            finally:
                if not response_bytes_known:
                    response_complete = False
                route = matched_route(scope)
                span.update_name(method + " " + route)
                span.set_attribute("http.route", route)
                if status is not None:
                    span.set_attribute("http.response.status_code", status)
                span.set_attribute("rag.result", result)
                if result in {"failed", "timeout"} or status is not None and status >= 500:
                    span.set_status(Status(StatusCode.ERROR))
                try:
                    self.observation.requests.labels(route, method, result).inc()
                except Exception:
                    pass
                outcome = (
                    "rejected"
                    if status in {401, 403}
                    else "cancelled"
                    if result == "cancelled"
                    else "timeout"
                    if result == "timeout"
                    else "failure"
                    if result in {"failed", "client_error"}
                    else "success"
                )
                elapsed = max(0, int((time.monotonic() - started) * 1000))
                status_text = status if status is not None else "unknown"
                value = {
                    **event_metadata(self.observation),
                    "event": "http.server.exchange",
                    "http_method": method,
                    "http_route": route,
                    "duration_ms": elapsed,
                    "outcome": outcome,
                    "request_bytes": request_bytes,
                    "request_body_complete": request_complete,
                    "response_body_complete": response_complete,
                    "request_body_omitted": "policy"
                    if request_bytes
                    else "empty"
                    if request_complete
                    else "not_consumed",
                    "response_body_omitted": "stream"
                    if response_stream
                    else "policy"
                    if response_bytes
                    else "empty"
                    if response_complete
                    else "incomplete",
                    "summary": f"{method} {route} {status_text} {elapsed}ms {outcome}",
                }
                if status is not None:
                    value["http_status"] = status
                if response_bytes_known:
                    value["response_bytes"] = response_bytes
                if failure is not None:
                    value["error_type"] = (
                        "cancelled"
                        if result == "cancelled"
                        else "timeout"
                        if result == "timeout"
                        else "validation"
                        if isinstance(failure, ValueError)
                        else "server"
                    )
                    if isinstance(failure, EngineError) and failure.code in SAFE_CODES:
                        value["error_code"] = failure.code
                emit_safe_event(value, self.observation)
