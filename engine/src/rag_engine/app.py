"""只有 Java 门面可访问的内部 API；租户身份来自门面，不能直接面向浏览器开放。"""

import asyncio
import logging
import re
import time
from contextlib import asynccontextmanager, suppress

import httpx
from fastapi import FastAPI, Request
from fastapi.exceptions import RequestValidationError
from fastapi.openapi.utils import get_openapi
from fastapi.responses import JSONResponse, Response
from prometheus_client import CONTENT_TYPE_LATEST, generate_latest

from rag_engine.auth import API_CLIENT, METRICS_CLIENT, TokenVerifier, Verdict
from rag_engine.config import Settings
from rag_engine.errors import EngineError
from rag_engine.graph_jobs import GraphManager
from rag_engine.graph_models import (
    GraphBuild,
    GraphBuildRequest,
    GraphDeactivation,
    GraphQueryRequest,
    GraphResponse,
)
from rag_engine.graph_start import retry_graph_start, start_graph
from rag_engine.models import ParseRequest, ParseResponse, RetrievalRequest, RetrievalResponse
from rag_engine.observability import Observability, ObservationBoundary, ObservedTransport, stage
from rag_engine.parsing import parse_document
from rag_engine.retrieval import retrieve
from rag_engine.vector_warmup import keep_vectors_warm

logger = logging.getLogger("rag_engine")


def error_response(code: str, status: int, challenge: str | None = None) -> JSONResponse:
    headers = {"Cache-Control": "no-store"}
    if challenge:
        headers["WWW-Authenticate"] = challenge
    return JSONResponse({"error": {"code": code}}, status_code=status, headers=headers)


def rejection(verdict: Verdict) -> JSONResponse:
    """RFC 6750 §3：401 带 Bearer 质询，没带令牌时不给错误码；令牌有效但无权调用时 403。"""
    if verdict is Verdict.FORBIDDEN:
        return error_response("FORBIDDEN", 403, 'Bearer error="insufficient_scope"')
    return error_response(
        "UNAUTHORIZED", 401, "Bearer" if verdict is Verdict.MISSING else 'Bearer error="invalid_token"'
    )


class RequestBoundary:
    """在 JSON 反序列化前验证访问令牌与体积，防止无权限大请求消耗解析资源。"""

    def __init__(self, app, settings: Settings, verifier: TokenVerifier):
        self.app = app
        self.settings = settings
        self.verifier = verifier

    async def __call__(self, scope, receive, send):
        if scope["type"] != "http" or (not scope["path"].startswith("/v1/") and scope["path"] != "/metrics"):
            await self.app(scope, receive, send)
            return
        headers = scope["headers"]
        auth = [v for k, v in headers if k.lower() == b"authorization"]
        tenants = [v for k, v in headers if k.lower() == b"x-tenant-id"]
        client = METRICS_CLIENT if scope["path"] == "/metrics" else API_CLIENT
        verdict = await self.verifier.verify(auth, client)
        if verdict is not Verdict.VALID:
            await rejection(verdict)(scope, receive, send)
            return
        if scope["path"] == "/metrics":
            await self.app(scope, receive, send)
            return
        if len(tenants) != 1 or not re.fullmatch(rb"[A-Za-z0-9_-]{1,64}", tenants[0]):
            await error_response("INVALID_TENANT", 400)(scope, receive, send)
            return
        scope.setdefault("state", {})["tenant"] = tenants[0].decode("ascii")
        if scope["method"] in {"POST", "PUT", "PATCH"}:
            content_types = [v for k, v in headers if k.lower() == b"content-type"]
            if len(content_types) != 1 or content_types[0].split(b";", 1)[0] != b"application/json":
                await error_response("JSON_REQUIRED", 415)(scope, receive, send)
                return
            maximum = 4 * ((self.settings.max_file_bytes + 2) // 3) + 4096
            if scope["path"].startswith("/v1/graphs/"):
                maximum = 8 * 1024 * 1024
            elif scope["path"] != "/v1/parses":
                maximum = 65536
            buffer = bytearray()
            try:
                async with asyncio.timeout(10):
                    while True:
                        event = await receive()
                        if event["type"] == "http.disconnect":
                            return
                        buffer.extend(event.get("body", b""))
                        if len(buffer) > maximum:
                            await error_response("REQUEST_TOO_LARGE", 413)(scope, receive, send)
                            return
                        if not event.get("more_body", False):
                            break
            except TimeoutError:
                await error_response("REQUEST_TIMEOUT", 408)(scope, receive, send)
                return
            sent = False

            async def bounded_receive():
                nonlocal sent
                if not sent:
                    sent = True
                    return {"type": "http.request", "body": bytes(buffer), "more_body": False}
                return await receive()

            await self.app(scope, bounded_receive, send)
        else:
            await self.app(scope, receive, send)


def graph_configured(settings: Settings) -> bool:
    """图谱开关打开且依赖配置齐全；启动是否成功另看管理器就绪。"""
    return settings.graph_enabled and all(
        [
            settings.neo4j_url,
            settings.neo4j_password.get_secret_value(),
            settings.qdrant_url,
            settings.qwen_base_url,
            settings.qwen_api_key.get_secret_value(),
        ]
    )


class ObservedFastAPI(FastAPI):
    """HTTP观测包住框架错误处理；不把内层异常提前当作最终响应。"""

    def build_middleware_stack(self):
        return ObservationBoundary(super().build_middleware_stack(), self.state.observability)


def create_app(
    settings: Settings | None = None,
    transport: httpx.AsyncBaseTransport | None = None,
    *,
    observability: Observability | None = None,
) -> FastAPI:
    settings = settings or Settings()
    observation = observability or Observability(settings)

    @asynccontextmanager
    async def lifespan(app: FastAPI):
        try:
            async with httpx.AsyncClient(
                timeout=10,
                follow_redirects=False,
                trust_env=False,
                transport=ObservedTransport(
                    transport
                    or httpx.AsyncHTTPTransport(
                        trust_env=False, limits=httpx.Limits(max_connections=20, max_keepalive_connections=10)
                    ),
                    observation,
                ),
                limits=httpx.Limits(max_connections=20, max_keepalive_connections=10),
            ) as client:
                app.state.client = client
                app.state.parse_slots = asyncio.Semaphore(settings.parse_workers)
                app.state.retrieval_slots = asyncio.Semaphore(16)
                app.state.graph = None
                manager = retry = None
                if graph_configured(settings):
                    manager = GraphManager(settings, client, observability=observation)
                    # 首次仍在就绪前同步启动；失败多是数据库晚就绪或启动语句超时，转后台重试，不重启进程。
                    delay = await start_graph(manager)
                    if delay is None:
                        app.state.graph = manager
                    else:
                        retry = asyncio.create_task(retry_graph_start(app, manager, delay))
                # 尽力而为的冷读防护，不计入就绪；失败只记固定诊断，下一周期重试。
                warmup = (
                    asyncio.create_task(keep_vectors_warm(settings, client, observation))
                    if settings.qdrant_url and settings.qdrant_warmup_seconds > 0
                    else None
                )
                try:
                    yield
                finally:
                    if warmup:
                        warmup.cancel()
                        await asyncio.gather(warmup, return_exceptions=True)
                    if retry:
                        retry.cancel()
                        await asyncio.gather(retry, return_exceptions=True)
                    if app.state.graph:
                        await app.state.graph.stop()
                    elif manager:
                        # 启动没成功也可能已拿到租约：尽力释放并关闭驱动，数据库仍不可达时不拖住应用关闭。
                        with suppress(Exception):
                            await manager.stop()
        finally:
            await asyncio.to_thread(observation.shutdown)

    app = ObservedFastAPI(
        title="RAG Engine Internal API",
        version="1.0.0",
        lifespan=lifespan,
        docs_url=None,
        redoc_url=None,
        openapi_url=None,
    )
    app.state.observability = observation
    app.add_middleware(
        RequestBoundary,
        settings=settings,
        verifier=TokenVerifier(settings.keycloak_issuer, settings.jwks_url),
    )

    @app.exception_handler(EngineError)
    async def engine_failure(_request: Request, exception: EngineError):
        logger.warning("rag_engine_failed code=%s status=%d", exception.code, exception.status)
        return error_response(exception.code, exception.status)

    @app.exception_handler(RequestValidationError)
    async def invalid_input(_request: Request, _exception: RequestValidationError):
        # Pydantic 原始 errors 里含 input，可能是正文、base64 或密钥，不对外返回。
        return error_response("INVALID_REQUEST", 422)

    @app.get("/metrics", response_class=Response)
    async def metrics():
        return Response(
            generate_latest(observation.registry),
            headers={"Content-Type": CONTENT_TYPE_LATEST, "Cache-Control": "no-store"},
        )

    @app.get("/health", responses={503: {"description": "Graph worker is unavailable"}})
    async def health():
        if settings.graph_enabled and (app.state.graph is None or not app.state.graph.is_ready()):
            return JSONResponse({"status": "down"}, status_code=503, headers={"Cache-Control": "no-store"})
        return {"status": "up"}

    @app.get("/v1/openapi.json", include_in_schema=False)
    async def openapi():
        return app.openapi()

    @app.post("/v1/parses", response_model=ParseResponse)
    async def parses(body: ParseRequest, request: Request):
        started = time.monotonic()
        try:
            await asyncio.wait_for(app.state.parse_slots.acquire(), timeout=0.01)
        except TimeoutError as error:
            raise EngineError("PARSER_BUSY", 429) from error
        try:
            with stage("parse"):
                async with asyncio.timeout(settings.parse_timeout_seconds):
                    return await parse_document(body, settings, app.state.client)
        except TimeoutError as error:
            raise EngineError("PARSER_TIMEOUT", 504) from error
        except httpx.HTTPError as error:
            raise EngineError("OCR_UNAVAILABLE", 503) from error
        finally:
            app.state.parse_slots.release()
            logger.info("rag_parse_finished elapsed_ms=%d", (time.monotonic() - started) * 1000)

    @app.post("/v1/retrievals", response_model=RetrievalResponse)
    async def retrievals(body: RetrievalRequest, request: Request):
        started = time.monotonic()
        try:
            await asyncio.wait_for(app.state.retrieval_slots.acquire(), timeout=0.01)
        except TimeoutError as error:
            raise EngineError("RETRIEVAL_BUSY", 429) from error
        try:
            with stage("retrieval") as observed:
                async with asyncio.timeout(settings.retrieval_timeout_seconds):
                    result = await retrieve(
                        body,
                        request.state.tenant,
                        settings,
                        app.state.client,
                        graph_repository=app.state.graph.repository if app.state.graph else None,
                    )
                    observation.retrieval_result(result)
                    observed.result = (
                        "degraded"
                        if result.degraded or result.graphDegraded
                        else ("success" if result.hits else "empty")
                    )
                    request.state.observation_result = observed.result
                    return result
        except TimeoutError as error:
            raise EngineError("RETRIEVAL_TIMEOUT", 504) from error
        except httpx.HTTPError as error:
            raise EngineError("RETRIEVAL_UNAVAILABLE", 503) from error
        finally:
            app.state.retrieval_slots.release()
            logger.info("rag_retrieval_finished elapsed_ms=%d", (time.monotonic() - started) * 1000)

    def graph_manager():
        if app.state.graph is None:
            # 配置齐全却没就绪是仍在启动或退避重试，不能报成“未配置”。
            code = "GRAPH_WORKER_UNAVAILABLE" if graph_configured(settings) else "GRAPH_NOT_CONFIGURED"
            raise EngineError(code, 503)
        if not app.state.graph.is_ready():
            raise EngineError("GRAPH_WORKER_UNAVAILABLE", 503)
        return app.state.graph

    async def graph_operation(operation):
        try:
            async with asyncio.timeout(settings.graph_query_timeout_seconds):
                return await operation
        except EngineError:
            raise
        except TimeoutError as error:
            raise EngineError("GRAPH_REQUEST_TIMEOUT", 504) from error
        except Exception as error:
            raise EngineError("GRAPH_STORE_UNAVAILABLE", 503) from error

    @app.post("/v1/graphs/builds", response_model=GraphBuild)
    async def graph_builds(body: GraphBuildRequest, request: Request):
        return await graph_operation(graph_manager().submit(request.state.tenant, body))

    @app.post("/v1/graphs/queries", response_model=GraphResponse, response_model_exclude_unset=True)
    async def graph_queries(body: GraphQueryRequest, request: Request):
        return await graph_operation(graph_manager().query(request.state.tenant, body))

    @app.post("/v1/graphs/deactivations")
    async def graph_deactivations(body: GraphDeactivation, request: Request):
        return await graph_operation(
            graph_manager().repository.deactivate(
                request.state.tenant,
                body.documentId,
                body.documentRevision,
            )
        )

    @app.get("/v1/graphs/builds/{buildId}", response_model=GraphBuild)
    async def graph_status(buildId: str, knowledgeBase: str, request: Request):
        if not re.fullmatch(r"[A-Za-z0-9_-]{1,128}", buildId) or not re.fullmatch(
            r"[A-Za-z0-9_-]{1,64}", knowledgeBase
        ):
            raise EngineError("INVALID_REQUEST", 422)
        return await graph_operation(
            graph_manager().repository.status(request.state.tenant, knowledgeBase, buildId)
        )

    @app.get("/v1/graphs/submissions/{submissionKey}", response_model=GraphBuild)
    async def graph_submission(submissionKey: str, knowledgeBase: str, request: Request):
        if not re.fullmatch(r"[A-Za-z0-9_-]{16,128}", submissionKey) or not re.fullmatch(
            r"[A-Za-z0-9_-]{1,64}", knowledgeBase
        ):
            raise EngineError("INVALID_REQUEST", 422)
        return await graph_operation(
            graph_manager().repository.submission_status(request.state.tenant, knowledgeBase, submissionKey)
        )

    def contract_schema():
        if app.openapi_schema is None:
            schema = get_openapi(title=app.title, version=app.version, routes=app.routes)
            schema.setdefault("components", {})["securitySchemes"] = {
                "ServiceBearer": {
                    "type": "http",
                    "scheme": "bearer",
                    "bearerFormat": "JWT",
                    "description": "Keycloak 签发的客户端凭证访问令牌（RS256，受众 github-rag-engine）："
                    "/v1/** 只收 rag（azp github-rag），/metrics 只收 Prometheus（azp github-prometheus）；"
                    "不接受用户令牌。",
                }
            }
            schema["components"].setdefault("schemas", {})["EngineError"] = {
                "type": "object",
                "required": ["error"],
                "additionalProperties": False,
                "properties": {
                    "error": {
                        "type": "object",
                        "required": ["code"],
                        "additionalProperties": False,
                        "properties": {"code": {"type": "string"}},
                    }
                },
            }
            schema["paths"]["/metrics"]["get"]["security"] = [{"ServiceBearer": []}]
            schema["paths"]["/metrics"]["get"]["responses"]["401"] = {"description": "访问令牌缺失或无效。"}
            schema["paths"]["/metrics"]["get"]["responses"]["403"] = {
                "description": "令牌有效，但不是 Prometheus。"
            }
            for path, operations in schema["paths"].items():
                if not path.startswith("/v1/"):
                    continue
                for operation in operations.values():
                    operation["security"] = [{"ServiceBearer": []}]
                    operation.setdefault("parameters", []).append(
                        {
                            "name": "X-Tenant-Id",
                            "in": "header",
                            "required": True,
                            "description": "来自 Java 已验证身份的当前租户，不能使用前端任意传值。",
                            "schema": {"type": "string", "pattern": "^[A-Za-z0-9_-]{1,64}$"},
                        }
                    )
                    for status in [400, 401, 403, 408, 413, 415, 422, 429, 502, 503, 504]:
                        operation["responses"][str(status)] = {
                            "description": "安全错误码，不含请求正文、上游响应或配置值。",
                            "content": {
                                "application/json": {"schema": {"$ref": "#/components/schemas/EngineError"}}
                            },
                        }
            app.openapi_schema = schema
        return app.openapi_schema

    app.openapi = contract_schema
    return app
