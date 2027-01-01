"""整页图谱近 2 MB，大半时间花在传输上：对方说收得下才压，压过的内容一字不差。"""

import logging

import httpx
from conftest import auth
from test_http_observation_boundary import events, observation

from rag_engine.app import create_app

# 和真实的整页图谱一样超过 128 KiB，压缩走工作线程那一支。
GRAPH = {"nodes": [{"id": f"node-{index}", "name": "合成节点"} for index in range(4000)]}


async def test_only_large_responses_are_compressed_and_only_when_asked(settings, caplog):
    obs, _ = observation(settings)
    app = create_app(settings, observability=obs)

    @app.get("/v1/synthetic-graph")
    async def graph():
        return GRAPH

    @app.get("/v1/synthetic-build")
    async def build():
        return {"status": "QUEUED"}

    with caplog.at_level(logging.INFO, logger="rag_engine.events"):
        async with (
            app.router.lifespan_context(app),
            httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test") as client,
        ):

            async def get(path, accepted):
                return await client.get(path, headers={**auth(settings), "Accept-Encoding": accepted})

            plain = await get("/v1/synthetic-graph", "identity")
            packed = await get("/v1/synthetic-graph", "gzip")
            small = await get("/v1/synthetic-build", "gzip")

    assert packed.headers["content-encoding"] == "gzip" and packed.headers["vary"] == "Accept-Encoding"
    assert packed.json() == plain.json() == GRAPH
    assert "content-encoding" not in plain.headers and "content-encoding" not in small.headers
    # 观测在最外层，记的是真正发出去的字节数。
    wire = [int(response.headers["content-length"]) for response in (plain, packed, small)]
    assert wire[0] > 128 * 1024 and wire[1] * 5 < wire[0]
    assert [event["response_bytes"] for event in events(caplog)] == wire
