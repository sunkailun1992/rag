"""个别片抽不出合格的关系就跳过它，其余照常建图；缺得太多、一片不剩，或不是内容的问题，照旧整体失败。"""

import json
from collections import Counter

import pytest
from llama_index.core import PropertyGraphIndex
from llama_index.core.graph_stores import SimplePropertyGraphStore
from llama_index.core.graph_stores.types import KG_NODES_KEY, KG_RELATIONS_KEY
from llama_index.core.llms import MockLLM
from test_graph import source

from rag_engine import graph_worker
from rag_engine.errors import (
    GRAPH_MODEL_REASONS,
    VALIDATION_REASONS,
    EngineError,
    GraphContentError,
    GraphModelError,
)
from rag_engine.graph_extract import (
    EXTRACT_PROMPT,
    ExtractionTally,
    ScopedGraphTransform,
    ValidatedSimpleLLMPathExtractor,
    parse_triplets,
)
from rag_engine.graph_models import ActiveGraphSource, GraphSkippedSource
from rag_engine.graph_sources import VerifiedSource

TRIPLES = '[["Alpha","uses","Beta"]]'
# 三次回答的毛病各不相同，看得出原因取的是最后一次（TRIPLE_LIST_TYPE）。
REJECTED = ("not json", '[["Alpha","uses"]]', "{}")


def rows(total, broken=()):
    """一张合成的表，一行一片；broken 里的行抽不出合格的关系。"""
    sources = []
    for index in range(1, total + 1):
        identity = ActiveGraphSource(**source(index, documentId="doc-1"))
        text = f"Alpha uses Beta, {'broken' if index in broken else 'good'} row {index}."
        provenance = {
            **identity.model_dump(),
            "sourceName": "synthetic.xlsx",
            "sectionPath": "Sheet 1",
            "sourceLocator": f"第 {index} 行",
        }
        sources.append(VerifiedSource(identity, text, provenance))
    return sources


def nodes_of(sources, generation="generation-a"):
    return [graph_worker.source_text_node(item, "tenant-a", "general", generation) for item in sources]


def extraction(tally, *, answers=REJECTED, extractor_type=ValidatedSimpleLLMPathExtractor):
    """真实的校验抽取；带 broken 的行依次得到 answers，其余都合格。另外返回各行被问了几次。"""
    asked = Counter()

    class RowLLM(MockLLM):
        async def apredict(self, _prompt, **kwargs):
            text = kwargs["text"]
            asked[text] += 1
            answer = answers[asked[text] - 1] if "broken" in text else TRIPLES
            if isinstance(answer, Exception):
                raise answer
            return answer

    extractor = extractor_type(
        llm=RowLLM(),
        extract_prompt=EXTRACT_PROMPT,
        parse_fn=parse_triplets,
        max_paths_per_chunk=32,
        num_workers=4,
        raise_on_error=True,
        tally=tally,
    )
    return extractor, asked


async def test_row_without_a_valid_answer_is_skipped_and_the_rest_is_extracted_as_usual():
    nodes, tally = nodes_of(rows(5, broken={3})), ExtractionTally()
    extractor, asked = extraction(tally)
    result = await extractor.acall(nodes)
    assert [node.id_ for node in result] == [node.id_ for node in nodes]
    assert [len(node.metadata[KG_RELATIONS_KEY]) for node in result] == [1, 1, 0, 1, 1]
    # 跳过的片只是没有实体和关系，正文和来源都在；传进来的节点没有动过。
    assert result[2].metadata == {KG_NODES_KEY: [], KG_RELATIONS_KEY: []}
    assert (result[2].text, result[2].relationships) == (nodes[2].text, nodes[2].relationships)
    assert nodes[2].metadata == {}
    # 三次机会都用完才跳过。
    assert asked[nodes[2].text] == 3
    assert tally.skipped == [(2, nodes[2].id_, "TRIPLE_LIST_TYPE")]
    assert (tally.total, tally.processed) == (5, 5)


@pytest.mark.parametrize(
    "total,allowed",
    [(1, 0), (2, 1), (3, 2), (4, 3), (100, 3), (399, 3), (400, 4), (866, 8), (1000, 10)],
)
def test_tolerance_is_three_rows_or_one_percent_and_never_the_whole_table(total, allowed):
    tally = ExtractionTally()
    tally.begin(total)
    skipped = 0
    while tally.skip(skipped, f"node-{skipped}", "JSON_SYNTAX"):
        skipped += 1
    assert skipped == allowed
    # 没放行的那一片也记着：构建因为它失败，要说得出是哪几片。
    assert len(tally.skipped) == allowed + 1


@pytest.mark.parametrize("total,broken", [(2, 1), (3, 2), (4, 3), (100, 3)])
async def test_build_goes_on_while_the_skipped_rows_stay_within_the_tolerance(total, broken):
    tally = ExtractionTally()
    extractor, _ = extraction(tally)
    result = await extractor.acall(nodes_of(rows(total, broken=range(1, broken + 1))))
    assert len(result) == tally.processed == total and len(tally.skipped) == broken


@pytest.mark.parametrize("total,broken", [(1, 1), (2, 2), (3, 3), (4, 4), (100, 4)])
async def test_one_row_too_many_or_no_row_left_fails_with_the_error_of_that_row(total, broken):
    nodes, tally = nodes_of(rows(total, broken=range(1, broken + 1))), ExtractionTally()
    extractor_type = graph_worker.with_source_diagnostics(ValidatedSimpleLLMPathExtractor)
    extractor, _ = extraction(tally, extractor_type=extractor_type)
    with pytest.raises(GraphContentError) as caught:
        await extractor.acall(nodes)
    error = caught.value
    assert (error.code, error.reason) == ("GRAPH_EXTRACTION_INVALID", "TRIPLE_LIST_TYPE")
    assert "c-" + error.source_fingerprint in {node.id_ for node in nodes[:broken]}
    assert [index for index, _, _ in sorted(tally.skipped)] == list(range(broken))


def test_progress_stops_once_too_many_rows_are_skipped():
    """两行同时越过容忍范围、别的行随后才处理完，那时报出去的“跳过”会比“处理完”还多。"""
    reported = []
    tally = ExtractionTally(on_change=lambda now: reported.append((now.processed, len(now.skipped))))
    tally.begin(100)
    for index in range(3):
        assert tally.skip(index, f"node-{index}", "JSON_SYNTAX")
        tally.finish()
    for index in (3, 4):
        assert not tally.skip(index, f"node-{index}", "JSON_SYNTAX")
    tally.finish()
    assert reported == [(1, 1), (2, 2), (3, 3)]


async def test_row_the_model_refuses_to_read_is_skipped_after_one_request():
    """内容安全拦截只挡带敏感字样的那一行，别的行照常。"""
    nodes, tally = nodes_of(rows(5, broken={3})), ExtractionTally()
    extractor, asked = extraction(tally, answers=[GraphModelError("MODEL_INPUT_REJECTED")])
    result = await extractor.acall(nodes)
    assert [len(node.metadata[KG_RELATIONS_KEY]) for node in result] == [1, 1, 0, 1, 1]
    assert asked[nodes[2].text] == 1
    assert tally.skipped == [(2, nodes[2].id_, "MODEL_INPUT_REJECTED")]


async def test_requests_refused_for_every_row_still_fail_the_build():
    """请求本身写错（模型名、参数）时每一行都被拒绝，不能当成跳过了事。"""
    tally = ExtractionTally()
    extractor, _ = extraction(tally, answers=[GraphModelError("MODEL_INPUT_REJECTED")])
    with pytest.raises(GraphModelError) as caught:
        await extractor.acall(nodes_of(rows(100, broken=range(1, 101))))
    assert caught.value.code == "GRAPH_MODEL_REQUEST_REJECTED" and len(tally.skipped) == 4


async def test_row_whose_correction_feedback_is_too_large_is_skipped_without_asking_again():
    invented = [["X" * 150 + f"{index:03}", "uses", "Y" * 150 + f"{index:03}"] for index in range(32)]
    nodes, tally = nodes_of(rows(2, broken={1})), ExtractionTally()
    extractor, asked = extraction(tally, answers=[json.dumps(invented)])
    await extractor.acall(nodes)
    assert asked[nodes[0].text] == 1
    assert tally.skipped == [(0, nodes[0].id_, "OUTPUT_TYPE_OR_SIZE")]


@pytest.mark.parametrize(
    "error",
    [
        GraphModelError("MODEL_AUTHENTICATION"),
        EngineError("GRAPH_SOURCE_CHANGED", 409),
        # 只有抽取自己判定的内容不合格才算，错误码长得一样也不行。
        EngineError("GRAPH_EXTRACTION_INVALID", 422),
        RuntimeError("synthetic"),
    ],
    ids=["model", "source-changed", "same-code", "unexpected"],
)
async def test_failures_that_are_not_about_the_row_itself_are_never_skipped(error):
    tally = ExtractionTally()
    extractor, _ = extraction(tally, answers=[error])
    with pytest.raises(type(error)) as caught:
        await extractor.acall(nodes_of(rows(10, broken={5})))
    assert caught.value is error and tally.skipped == []


def test_content_error_takes_only_fixed_content_reasons():
    for reason in VALIDATION_REASONS - GRAPH_MODEL_REASONS:
        error = GraphContentError("GRAPH_EXTRACTION_INVALID", reason)
        assert (error.code, error.reason, error.status) == ("GRAPH_EXTRACTION_INVALID", reason, 422)
    for reason in (*GRAPH_MODEL_REASONS, "SYNTHETIC_PRIVATE_REASON", None, ["JSON_SYNTAX"]):
        with pytest.raises(ValueError):
            GraphContentError("GRAPH_EXTRACTION_INVALID", reason)


async def test_skipped_row_is_not_cached_and_is_extracted_again_by_the_next_build():
    saved, sources = {}, rows(3, broken={2})

    class Cache:
        async def open(self):
            pass

        async def close(self):
            pass

        async def get(self, identity, _content):
            return saved.get(identity.pointId)

        async def put(self, identity, _content, triples):
            saved[identity.pointId] = triples

    async def build(generation, answers):
        nodes, tally = nodes_of(sources, generation), ExtractionTally()
        by_node = {node.id_: item for node, item in zip(nodes, sources, strict=True)}
        cached = graph_worker.with_validated_cache(ValidatedSimpleLLMPathExtractor, Cache, by_node)
        extractor, asked = extraction(tally, answers=answers, extractor_type=cached)
        await extractor.acall(nodes)
        return tally, asked

    tally, _ = await build("generation-a", REJECTED)
    assert len(tally.skipped) == 1
    assert set(saved) == {sources[0].identity.pointId, sources[2].identity.pointId}
    # 另外两行直接用缓存，只有上次跳过的那行重新问模型；这回答对了，就不再缺它。
    tally, asked = await build("generation-b", [TRIPLES])
    assert tally.skipped == [] and tally.processed == 3
    assert dict(asked) == {sources[1].content: 1} and len(saved) == 3


def test_skipped_details_list_the_first_twenty_in_table_order():
    sources = rows(25)
    nodes, tally = nodes_of(sources), ExtractionTally()
    tally.begin(2500)
    # 并发抽取的先后不定，明细仍按表里的次序。
    for index in reversed(range(25)):
        assert tally.skip(index, nodes[index].id_, "JSON_SYNTAX")
    provenance = {node.id_: item.provenance for node, item in zip(nodes, sources, strict=True)}
    reported = graph_worker.skipped_sources(tally, provenance)
    details = reported["skippedSources"]
    assert reported["skippedSourceCount"] == 25
    assert [item["sourceLocator"] for item in details] == [f"Sheet 1 / 第 {row} 行" for row in range(1, 21)]
    assert details[0] == {
        "documentId": "doc-1",
        "sourceName": "synthetic.xlsx",
        "sourceLocator": "Sheet 1 / 第 1 行",
        "reason": "JSON_SYNTAX",
    }


@pytest.mark.parametrize(
    "provenance,name,locator",
    [
        # 一个文件有几张工作表时，只写“第 12 行”分不清是哪一张。
        ({"sourceName": "a.xlsx", "sectionPath": "红", "sourceLocator": "第12行"}, "a.xlsx", "红 / 第12行"),
        ({"sectionPath": "红"}, None, "红"),
        ({"sourceLocator": "第12行"}, None, "第12行"),
        ({}, None, None),
        # 调用方不收空白的文件名和定位，收到一条就整份拒收。
        ({"sourceName": "", "sectionPath": " ", "sourceLocator": "\t"}, None, None),
        # 两段各自最长 512 字，拼起来会超过调用方收的 1000 字；行号要留着，截的是工作表名。
        ({"sectionPath": "表" * 512, "sourceLocator": "行" * 512}, None, "表" * 485 + " / " + "行" * 512),
    ],
    ids=["both", "section", "locator", "neither", "blank", "long"],
)
def test_skipped_detail_says_which_part_of_the_file_it_is(provenance, name, locator):
    tally = ExtractionTally()
    tally.begin(2)
    assert tally.skip(0, "node-0", "JSON_SYNTAX")
    reported = graph_worker.skipped_sources(tally, {"node-0": {"documentId": "doc-1", **provenance}})
    [detail] = reported["skippedSources"]
    assert (detail["sourceName"], detail["sourceLocator"]) == (name, locator)
    assert locator is None or len(locator) <= 1000
    assert GraphSkippedSource.model_validate(detail).documentId == "doc-1"


def test_skipped_row_leaves_only_its_chunk_in_the_graph():
    sources = rows(3, broken={2})
    nodes, points = nodes_of(sources), [item.identity.pointId for item in sources]
    extractor, _ = extraction(ExtractionTally())
    transform = ScopedGraphTransform(
        tenant="tenant-a",
        knowledge_base="general",
        generation="generation-a",
        sources={node.id_: item.provenance for node, item in zip(nodes, sources, strict=True)},
        max_triplets=32,
    )
    store = SimplePropertyGraphStore()
    PropertyGraphIndex(
        nodes=nodes, property_graph_store=store, embed_kg_nodes=False, kg_extractors=[extractor, transform]
    )
    entities = [value for value in store.get() if "canonical_name" in value.properties]
    chunks = [value for value in store.get() if "canonical_name" not in value.properties]
    # 三行都有切片节点，来源读回照样对得上；跳过的那行没有实体。
    assert {value.properties["point_id"] for value in chunks} == set(points)
    assert {value.properties["point_id"] for value in entities} == {points[0], points[2]}
    assert (transform.node_count, transform.edge_count) == (4, 2)
