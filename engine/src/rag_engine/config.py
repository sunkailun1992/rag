"""仅从运行环境读取私有连接，配置值不回显到 API 或日志。"""

from typing import Literal
from urllib.parse import urlsplit

from pydantic import Field, SecretStr, field_validator, model_validator
from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    model_config = SettingsConfigDict(env_prefix="RAG_ENGINE_", extra="ignore", hide_input_in_errors=True)

    # Keycloak 签发方（令牌的 iss），与令牌逐字比对，只接受 HTTPS 地址；只用来比对，不从这里取公钥。
    # 形如 https://<主机>:18443/realms/github-dev。
    keycloak_issuer: str = Field(min_length=1, max_length=512)
    # 取 Keycloak 公钥（JWKS）的完整地址；不跟随跳转、不经代理。NAS 上走编排内网、不经宿主端口：
    # http://orb-keycloak:8080/realms/github-dev/protocol/openid-connect/certs
    jwks_url: str = Field(min_length=1, max_length=2048)
    qdrant_url: str = ""
    qdrant_api_key: SecretStr = SecretStr("")
    collection: str = Field(default="knowledge-vectors", pattern=r"^[A-Za-z0-9_-]{1,128}$")
    qwen_base_url: str = ""
    qwen_api_key: SecretStr = SecretStr("")
    embedding_model: str = "text-embedding-v4"
    embedding_dimension: int = Field(default=1024, ge=1, le=8192)
    rerank_model: str = "qwen3-rerank"
    # 空值保留旧DashScope派生；显式值为完整端点，不再拼路径，不在repr显示。
    rerank_endpoint: str = Field(default="", max_length=2048, repr=False)
    # Cohere/LiteLLM需显式完整端点；默认保持旧请求载荷与派生路径。
    rerank_wire: Literal["dashscope", "cohere"] = "dashscope"
    # 只作用于成功重排的 relevance_score；与 dense 相似度、RRF 名次分数不同。
    rerank_score_threshold: float = Field(default=0.5, ge=0, le=1, allow_inf_nan=False)
    # 只有 schema、完整回填及 Java 双写都已验收后才能启用。
    hybrid_enabled: bool = False
    ocr_url: str = ""
    ocr_api_key: SecretStr = SecretStr("")
    max_file_bytes: int = Field(default=20 * 1024 * 1024, ge=1024, le=20 * 1024 * 1024)
    max_pages: int = Field(default=100, ge=1, le=100)
    max_text_characters: int = Field(default=2_000_000, ge=1000, le=2_000_000)
    max_chunks: int = Field(default=1000, ge=1, le=1000)
    parse_timeout_seconds: float = Field(default=55, ge=1, le=180)
    parse_workers: int = Field(default=2, ge=1, le=4)
    retrieval_timeout_seconds: float = Field(default=3.0, ge=0.1, le=3.0)
    rerank_timeout_seconds: float = Field(default=0.8, ge=0.05, le=1.5)
    max_upstream_bytes: int = Field(default=16 * 1024 * 1024, ge=1024, le=16 * 1024 * 1024)
    # OTLP导出独立关闭；Prometheus仍由内部Bearer端点拉取。
    observability_enabled: bool = False
    observability_environment: str = Field(default="github-dev", pattern=r"^[a-z0-9_-]{1,32}$")
    otlp_traces_endpoint: str = Field(default="http://127.0.0.1:4318/v1/traces", min_length=1)
    otlp_timeout_seconds: float = Field(default=0.5, ge=0.05, le=1, allow_inf_nan=False)
    # github-dev开启观测时固定全采样；该比例仅控制其他环境的独立根trace。
    trace_sample_ratio: float = Field(default=0.1, ge=0, le=1, allow_inf_nan=False)
    graph_enabled: bool = False
    graph_retrieval_enabled: bool = False
    neo4j_url: str = ""
    neo4j_username: str = "neo4j"
    neo4j_password: SecretStr = SecretStr("")
    neo4j_database: str = Field(default="neo4j", pattern=r"^[A-Za-z0-9_.-]{1,64}$")
    graph_model: str = Field(default="qwen3.7-plus-2026-05-26", min_length=1, max_length=128)
    # 一次构建同时抽取的来源片数；限流时所有 worker 一起停，不各自重试。
    graph_extraction_workers: int = Field(default=1, ge=1, le=16)
    graph_queue_size: int = Field(default=2, ge=1, le=8)
    graph_build_timeout_seconds: float = Field(default=300, ge=1, le=1800)
    graph_query_timeout_seconds: float = Field(default=3, ge=0.1, le=10)
    # 图谱页查询整体与其中每条语句的上限；检索、提交和心跳仍用 graph_query_timeout_seconds。
    graph_page_timeout_seconds: float = Field(default=6, ge=1, le=10, allow_inf_nan=False)
    # 批量派生图每次存储事务预算；交互查询与发布预算仍由graph_query_timeout_seconds控制。
    graph_storage_timeout_seconds: float = Field(default=30, ge=1, le=60, allow_inf_nan=False)
    graph_llm_timeout_seconds: float = Field(default=20, ge=0.1, le=60)
    graph_max_triplets_per_chunk: int = Field(default=12, ge=1, le=32)
    graph_max_edges: int = Field(default=2000, ge=1, le=4000)
    graph_lease_seconds: int = Field(default=30, ge=10, le=120)
    # 图 worker 空闲时两次领取任务的间隔（秒）；每次领取都是一次 Neo4j 写事务，本进程提交的新任务会立即唤醒。
    graph_idle_poll_seconds: float = Field(default=5, ge=0.1, le=60, allow_inf_nan=False)
    # Qdrant 保温间隔（秒，0 关闭）；每轮只读触碰全部 payload 与向量索引页，防止长时间空闲后首查冷读。
    qdrant_warmup_seconds: float = Field(default=300, ge=0, le=3600, allow_inf_nan=False)

    @field_validator("neo4j_url")
    @classmethod
    def neo4j_service_url(cls, value: str) -> str:
        if not value:
            return value
        parsed = urlsplit(value)
        if (
            parsed.scheme not in {"bolt", "bolt+s", "bolt+ssc", "neo4j", "neo4j+s", "neo4j+ssc"}
            or not parsed.hostname
            or parsed.username
            or parsed.password
            or parsed.query
            or parsed.fragment
            or parsed.path not in {"", "/"}
        ):
            raise ValueError("invalid Neo4j service URL")
        return value.rstrip("/")

    @model_validator(mode="after")
    def explicit_rerank_target(self) -> "Settings":
        if self.rerank_wire == "cohere" and not self.rerank_endpoint:
            raise ValueError("cohere rerank requires an explicit endpoint")
        return self

    @field_validator("rerank_endpoint")
    @classmethod
    def rerank_endpoint_controls(cls, value: str) -> str:
        if any(ord(character) <= 32 or ord(character) == 127 for character in value):
            raise ValueError("rerank endpoint must not contain whitespace or controls")
        return value

    @field_validator("keycloak_issuer")
    @classmethod
    def issuer_url(cls, value: str) -> str:
        """签发方按原样与令牌比对（不去尾部斜杠）；必须是 Keycloak 的 HTTPS 地址。"""
        parsed = urlsplit(value)
        if (
            parsed.scheme != "https"
            or not parsed.hostname
            or parsed.username
            or parsed.password
            or parsed.query
            or parsed.fragment
            or any(ord(character) <= 32 or ord(character) == 127 for character in value)
        ):
            raise ValueError("issuer must be an absolute https URL without credentials/query")
        return value

    @field_validator(
        "qdrant_url", "qwen_base_url", "ocr_url", "otlp_traces_endpoint", "rerank_endpoint", "jwks_url"
    )
    @classmethod
    def service_url(cls, value: str) -> str:
        """地址只能由运维配置；禁止凭据、查询串与跳转掩盖最终目标。"""
        if not value:
            return value
        parsed = urlsplit(value)
        if (
            parsed.scheme not in {"http", "https"}
            or not parsed.hostname
            or parsed.username
            or parsed.password
            or parsed.query
            or parsed.fragment
        ):
            raise ValueError("service URL must be an absolute http(s) URL without credentials/query")
        return value.rstrip("/")
