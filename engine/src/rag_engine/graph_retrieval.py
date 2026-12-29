"""以已验证向量候选为种子扩展已发布图，重新回读原文后再参与 RRF。"""

import asyncio
import json
from dataclasses import dataclass

import httpx

from rag_engine.config import Settings
from rag_engine.graph_models import ActiveGraphSource
from rag_engine.graph_repository import PAGE_EDGES_QUERY, PAGE_ENTITIES_QUERY
from rag_engine.graph_sources import content_fingerprint, document_key, source_key
from rag_engine.http import post_json
from rag_engine.lexical import SPARSE_MODEL
from rag_engine.models import Hit, RetrievalRequest

# 每一端都受自己的文档活动 generation 及来源身份约束。同名实体仅在本租户/KB 内连接。
# 不执行模型 Cypher，不从无命中的请求开始全图遍历。
# 本租户/KB 的活动文档只解析一次；每个名称只留 pointId 最小的 $limit 个合格候选，
# 全局前 $limit 个必在其中（切片 ID 由 tenant/KB/generation/pointId 派生，候选按 pointId 唯一），
# 结果与逐候选扫描文档、全量展开同名实体时相同，高频实体不再放大扩展与去重。
# replan=skip：上传/删除文档改变图统计后，Neo4j 会判定已缓存计划过期并在下一次查询里重编
# （2026-11-19 NAS 实测 330–390 ms，落在请求里即超出 0.4 秒局部预算）。两条热点查询都按固定索引
# 定向查找，计划结构不随数据量变化，故继续用已缓存计划；缓存缺失（重启、清缓存）时的编译由预热承担。
NEIGHBOR_QUERY = """
CYPHER replan=skip
MATCH (doc:RagGraphDocument {tenant:$tenant,knowledgeBase:$kb})
WHERE doc.activeGeneration IS NOT NULL
WITH collect([doc.documentId, doc.activeGeneration]) AS active
UNWIND $seeds AS a
MATCH (d:RagGraphDocument {key:a.documentKey,tenant:$tenant,knowledgeBase:$kb})
WHERE d.activeGeneration IS NOT NULL
MATCH (c:Chunk {tenant_id:$tenant,knowledge_base:$kb,generation:d.activeGeneration,
                point_id:a.pointId,source_key:a.sourceKey,document_id:a.documentId})
      -[:MENTIONS]->(s:__Entity__)
WHERE s.tenant_id=$tenant AND s.knowledge_base=$kb AND s.generation=d.activeGeneration
  AND s.point_id=a.pointId AND s.source_key=a.sourceKey AND s.document_id=a.documentId
WITH DISTINCT active, s.canonical_name AS canonical ORDER BY canonical LIMIT 40
CALL (active, canonical) {
  MATCH (t:__Entity__ {tenant_id:$tenant,knowledge_base:$kb,canonical_name:canonical})
  USING INDEX SEEK t:__Entity__(tenant_id,knowledge_base,canonical_name)
  WHERE [t.document_id, t.generation] IN active AND NOT t.point_id IN $excluded
  MATCH (t)<-[:MENTIONS]-(candidate:Chunk {tenant_id:$tenant,knowledge_base:$kb})
  WHERE candidate.generation=t.generation AND t.point_id=candidate.point_id
    AND t.source_key=candidate.source_key AND t.document_id=candidate.document_id
  WITH DISTINCT candidate ORDER BY candidate.point_id LIMIT $limit
  RETURN candidate
}
WITH DISTINCT candidate
RETURN DISTINCT candidate.point_id AS pointId,candidate.source_key AS sourceKey,
       candidate.source_json AS sourceJson,candidate.tenant_id AS tenant,
       candidate.knowledge_base AS knowledgeBase,candidate.generation AS generation
ORDER BY pointId LIMIT $limit
"""

PUBLICATION_QUERY = """
CYPHER replan=skip
UNWIND $sources AS a
MATCH (d:RagGraphDocument {key:a.documentKey,tenant:$tenant,knowledgeBase:$kb,
                          documentId:a.documentId,activeGeneration:a.generation})
MATCH (c:Chunk {tenant_id:$tenant,knowledge_base:$kb,generation:d.activeGeneration,
                document_id:a.documentId,point_id:a.pointId,source_key:a.sourceKey})
RETURN c.point_id AS pointId,c.source_key AS sourceKey,c.generation AS generation
LIMIT 20
"""

# Neo4j 按查询文本、参数类型和大小档位缓存执行计划：列表按元素个数、顶层字符串（tenant、kb）按长度，
# 5.26 实测档位均为 1、2–10、11–100；映射值与列表元素里的字符串长度不影响（2026-11-20 NAS 实测）。
# 换档即重新编译。NAS 高负载时编译要数百毫秒到数秒，在 0.4 秒局部预算内被取消就不会写入缓存，
# 下次请求又从头编译。tenant、kb 均为 1–64 位，seeds/excluded 至多 100 项，sources 至多 20 项；
# 三个维度的每个档位组合各用同类型代表参数按请求原文实际执行一次，把编译移到请求之外：
# 只 EXPLAIN 时首次真实执行仍要约 40 ms 编译执行部分。占位 tenant/kb 由合法 ID 字符集之外的 "~" 组成，
# 永远匹配不到真实范围，读不到任何租户数据；两条查询均只读。
NEIGHBOR_WARMUP_SIZES = (1, 10, 100)
PUBLICATION_WARMUP_SIZES = (1, 10, 20)
# 图谱页一次带上全部活动来源，最多 10000 项；每档只取最小的个数，占位参数短一些。
# 101 以上的分档按同样的十倍规律推算，没有实测过。搜索词只预热空串，带词的第一次查询仍在请求里编译。
PAGE_WARMUP_SIZES = (1, 2, 11, 101, 1001)
WARMUP_SCOPE_LENGTHS = (1, 10, 64)
WARMUP_SCOPE = "plan-warmup"


def _warmup_scopes() -> list[tuple[str, str]]:
    return [("~" * tenant, "~" * kb) for tenant in WARMUP_SCOPE_LENGTHS for kb in WARMUP_SCOPE_LENGTHS]


def _warmup_sources(size: int, *, generation: bool) -> list[dict]:
    sources = []
    for index in range(size):
        value = f"{WARMUP_SCOPE}-{index}"
        source = {"documentKey": value, "documentId": value, "pointId": value, "sourceKey": value}
        if generation:
            source["generation"] = WARMUP_SCOPE
        sources.append(source)
    return sources


def plan_warmup_statements() -> list[tuple[str, dict]]:
    """参数只决定类型与档位，不对应真实租户、知识库或来源；执行结果为空，不写数据。"""
    statements = []
    for tenant, kb in _warmup_scopes():
        for size in NEIGHBOR_WARMUP_SIZES:
            seeds = _warmup_sources(size, generation=False)
            params = {"tenant": tenant, "kb": kb, "seeds": seeds, "limit": 20}
            params["excluded"] = [seed["pointId"] for seed in seeds]
            statements.append((NEIGHBOR_QUERY, params))
        for size in PUBLICATION_WARMUP_SIZES:
            sources = _warmup_sources(size, generation=True)
            statements.append((PUBLICATION_QUERY, {"tenant": tenant, "kb": kb, "sources": sources}))
    return statements


def page_warmup_statements() -> list[tuple[str, dict]]:
    """图谱页两条语句的预热参数，约定同上：只决定类型与档位，匹配不到任何真实数据。"""
    statements = []
    for tenant, kb in _warmup_scopes():
        for size in PAGE_WARMUP_SIZES:
            allowed = [
                {key: source[key] for key in ("documentKey", "pointId", "sourceKey")}
                for source in _warmup_sources(size, generation=False)
            ]
            params = {"tenant": tenant, "kb": kb, "allowed": allowed, "search": "", "limit": 1}
            statements += [(PAGE_EDGES_QUERY, params), (PAGE_ENTITIES_QUERY, params)]
    return statements


async def warm_retrieval_plans(repository) -> None:
    """按固定顺序预热；失败由调用方记录并在下一周期重试。"""
    for query, params in plan_warmup_statements():
        await repository.warm_plan(query, **params)


async def warm_page_plans(repository) -> None:
    """图谱开着就预热，不看图检索开没开；失败处理同上。"""
    for query, params in page_warmup_statements():
        await repository.warm_plan(query, **params)


@dataclass
class GraphAugmentation:
    hits: list[Hit]
    augmented: bool = False
    degraded: bool = False


def _identity(point_id: str, payload: dict) -> ActiveGraphSource:
    return ActiveGraphSource(
        pointId=point_id,
        documentId=payload["document_id"],
        documentCode=payload["document_code"],
        documentVersion=payload["document_version"],
        documentRevision=payload["document_revision"],
        chunkId=payload["chunk_id"],
        contentSha256=payload["content_sha256"],
    )


def _scoped_payload(payload: dict, tenant: str, base: str, settings: Settings) -> bool:
    return (
        payload.get("tenant_id") == tenant
        and payload.get("knowledge_base") == base
        and payload.get("document_status") == "ACTIVE"
        and payload.get("embedding_model") == settings.embedding_model
        and type(payload.get("embedding_dimension")) is int
        and payload["embedding_dimension"] == settings.embedding_dimension
        and (not settings.hybrid_enabled or payload.get("sparse_model") == SPARSE_MODEL)
    )


def _fuse(original: list[Hit], extra: list[Hit], limit: int) -> list[Hit]:
    scores = {}
    values = {}
    for ranking in (original, extra):
        for rank, hit in enumerate(ranking, 1):
            scores[hit.id] = scores.get(hit.id, 0) + 1 / (60 + rank)
            values[hit.id] = hit
    seen_content = set()
    result = []
    for point_id in sorted(scores, key=lambda value: (-scores[value], value)):
        hit = values[point_id]
        content_id = hit.payload.get("content_sha256") or point_id
        if content_id not in seen_content:
            result.append(Hit(id=point_id, score=scores[point_id], payload=hit.payload))
            seen_content.add(content_id)
            if len(result) == limit:
                break
    return result


async def augment_candidates(
    hits: list[Hit],
    request: RetrievalRequest,
    tenant: str,
    settings: Settings,
    client: httpx.AsyncClient,
    repository=None,
) -> GraphAugmentation:
    """图辅助失败只回退已验证候选；调用方取消必须继续传播给三秒总预算。"""
    if not hits or not settings.graph_retrieval_enabled:
        return GraphAugmentation(hits)
    if repository is None:
        return GraphAugmentation(hits, degraded=True)
    try:
        # Neo4j 和 Qdrant 回读共享这一个局部预算，不能各自累加至超过请求总时限。
        async with asyncio.timeout(0.4):
            seeds = []
            for hit in hits[:100]:
                if not _scoped_payload(hit.payload, tenant, request.knowledgeBase, settings):
                    raise ValueError("invalid graph seed")
                identity = _identity(hit.id, hit.payload)
                seeds.append(
                    {
                        "documentKey": document_key(tenant, request.knowledgeBase, identity.documentId),
                        "documentId": identity.documentId,
                        "pointId": identity.pointId,
                        "sourceKey": source_key(identity),
                    }
                )
            rows = await repository.rows(
                NEIGHBOR_QUERY,
                tenant=tenant,
                kb=request.knowledgeBase,
                seeds=seeds,
                excluded=[hit.id for hit in hits],
                limit=20,
            )
            if not isinstance(rows, list) or len(rows) > 20:
                raise ValueError("graph candidate limit")
            identities = {}
            generations = {}
            degraded = False
            original_ids = {hit.id for hit in hits}
            for row in rows:
                try:
                    if (
                        row["tenant"] != tenant
                        or row["knowledgeBase"] != request.knowledgeBase
                        or not isinstance(row["generation"], str)
                        or not 1 <= len(row["generation"]) <= 128
                        or not isinstance(row["sourceJson"], str)
                        or len(row["sourceJson"]) > 16384
                    ):
                        raise ValueError("graph source scope")
                    raw_source = json.loads(row["sourceJson"])
                    identity = ActiveGraphSource.model_validate(
                        {field: raw_source[field] for field in ActiveGraphSource.model_fields}
                    )
                    if row["pointId"] != identity.pointId or row["sourceKey"] != source_key(identity):
                        raise ValueError("graph source identity")
                    if identity.pointId in original_ids:
                        continue
                    previous = identities.get(identity.pointId)
                    if previous is not None and previous != identity:
                        raise ValueError("inconsistent graph sources")
                    identities[identity.pointId] = identity
                    generations[identity.pointId] = row["generation"]
                except (KeyError, TypeError, ValueError):
                    degraded = True
            if not identities:
                return GraphAugmentation(hits, degraded=degraded)
            response = await post_json(
                client,
                f"{settings.qdrant_url}/collections/{settings.collection}/points",
                {"ids": list(identities), "with_payload": True, "with_vector": False},
                {"api-key": settings.qdrant_api_key.get_secret_value()}
                if settings.qdrant_api_key.get_secret_value()
                else {},
                min(settings.max_upstream_bytes, 2 * 1024 * 1024),
            )
            raw_points = response["result"]
            if not isinstance(raw_points, list) or len(raw_points) > len(identities):
                raise ValueError("graph reread limit")
            points = {}
            duplicates = set()
            for point in raw_points:
                point_id = str(point["id"])
                if point_id not in identities or point_id in points:
                    degraded = True
                    duplicates.add(point_id)
                points[point_id] = point.get("payload")
            extra = []
            for point_id, expected in identities.items():
                try:
                    payload = points.get(point_id)
                    if (
                        point_id in duplicates
                        or not isinstance(payload, dict)
                        or not _scoped_payload(payload, tenant, request.knowledgeBase, settings)
                        or _identity(point_id, payload) != expected
                        or not isinstance(payload.get("content"), str)
                        or not 1 <= len(payload["content"]) <= 6000
                        or content_fingerprint(payload["content"]) != expected.contentSha256
                    ):
                        raise ValueError("stale graph evidence")
                    extra.append(Hit(id=point_id, score=0.0, payload=payload))
                except (KeyError, TypeError, ValueError):
                    degraded = True
            if not extra:
                return GraphAugmentation(hits, degraded=degraded)
            # 删除先退役图、后修改向量。回读期间若屏障已生效，即使向量仍 ACTIVE 也不扩展。
            confirmed = await repository.rows(
                PUBLICATION_QUERY,
                tenant=tenant,
                kb=request.knowledgeBase,
                sources=[
                    {
                        "documentKey": document_key(
                            tenant, request.knowledgeBase, identities[hit.id].documentId
                        ),
                        "documentId": identities[hit.id].documentId,
                        "pointId": hit.id,
                        "sourceKey": source_key(identities[hit.id]),
                        "generation": generations[hit.id],
                    }
                    for hit in extra
                ],
            )
            if not isinstance(confirmed, list) or len(confirmed) > 20:
                raise ValueError("graph publication response")
            active = {
                value["pointId"]
                for value in confirmed
                if value["pointId"] in identities
                and value["sourceKey"] == source_key(identities[value["pointId"]])
                and value["generation"] == generations[value["pointId"]]
            }
            if any(hit.id not in active for hit in extra):
                degraded = True
                extra = [hit for hit in extra if hit.id in active]
            if not extra:
                return GraphAugmentation(hits, degraded=degraded)
            fused = _fuse(hits, extra, request.candidateCount)
            return GraphAugmentation(
                fused, augmented=any(hit.id not in original_ids for hit in fused), degraded=degraded
            )
    except Exception:
        # 仅回退已验证的原召回，不记录图服务异常正文或把模型事实拼成上下文。
        # CancelledError 是 BaseException，调用方取消不会被这条可选降级吞掉。
        return GraphAugmentation(hits, degraded=True)
