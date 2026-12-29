"""所有文档和凭据均现场合成，不读取用户或公司数据。"""

import asyncio
import base64
import io
import secrets

import pytest
from pypdf import PdfWriter
from pypdf.generic import DecodedStreamObject, DictionaryObject, NameObject
from synthetic_issuer import SyntheticIssuer

from rag_engine.config import Settings

# 整个测试进程共用一个本机回环上的合成 Keycloak；每个应用实例经真实 HTTP 各取一次它的公钥。
ISSUER = SyntheticIssuer().__enter__()
AUTH_SETTINGS = {"keycloak_issuer": ISSUER.issuer, "jwks_url": ISSUER.jwks_url}


@pytest.fixture
def settings():
    return Settings(
        **AUTH_SETTINGS,
        qwen_api_key=secrets.token_urlsafe(32),
        qwen_base_url="https://models.example.test/compatible-mode/v1",
        qdrant_url="https://vectors.example.test",
        embedding_dimension=3,
    )


def auth(settings, tenant="tenant-a"):
    """rag（azp github-rag）调引擎的请求头：合成签发方现签的客户端凭证令牌与当前租户。"""
    assert settings.jwks_url == ISSUER.jwks_url
    return {"Authorization": "Bearer " + ISSUER.token("github-rag"), "X-Tenant-Id": tenant}


def scrape_auth():
    """Prometheus（azp github-prometheus）抓 /metrics 的请求头；/metrics 不要租户头。"""
    return {"Authorization": "Bearer " + ISSUER.token("github-prometheus")}


def pdf_bytes(text="A synthetic knowledge document.", count=1):
    writer = PdfWriter()
    for _ in range(count):
        page = writer.add_blank_page(width=300, height=300)
        if text:
            font = DictionaryObject(
                {
                    NameObject("/Type"): NameObject("/Font"),
                    NameObject("/Subtype"): NameObject("/Type1"),
                    NameObject("/BaseFont"): NameObject("/Helvetica"),
                }
            )
            page[NameObject("/Resources")] = DictionaryObject(
                {NameObject("/Font"): DictionaryObject({NameObject("/F1"): writer._add_object(font)})}
            )
            stream = DecodedStreamObject()
            stream.set_data(f"BT /F1 12 Tf 10 200 Td ({text}) Tj ET".encode())
            page[NameObject("/Contents")] = writer._add_object(stream)
    output = io.BytesIO()
    writer.write(output)
    return output.getvalue()


def parse_payload(data=None, filename="guide.pdf", limit=6000):
    return {
        "sourceName": filename,
        "title": "Synthetic guide",
        "maxChunkCharacters": limit,
        "contentBase64": base64.b64encode(data if data is not None else pdf_bytes()).decode(),
    }


class WorkerInput:
    """假子进程的标准输入，只记下收到什么、关了没有。"""

    def __init__(self):
        self.data, self.closed = b"", False

    def write(self, data):
        self.data += data

    async def drain(self):
        pass

    def close(self):
        self.closed = True


class WorkerProcess:
    """假的图构建子进程：输出一次给全，读完再等到退出码；finished=False 时不出声也不退出，只能被杀掉。"""

    def __init__(self, output=b"", returncode=0, *, finished=True):
        self.stdin, self.stdout = WorkerInput(), None
        self.output, self.exit_code, self.finished = output, returncode, finished
        self.returncode = None
        self.killed = self.waited = False

    def open(self, limit):
        # 用真的 StreamReader 和 run_worker 给的单行上限，超长行、没有换行的末行才和真管道一样处理。
        self.stdout = asyncio.StreamReader(limit=limit)
        if self.finished:
            self.stdout.feed_data(self.output)
            self.stdout.feed_eof()

    def kill(self):
        self.killed, self.exit_code = True, -9

    async def wait(self):
        self.waited, self.returncode = True, self.exit_code
        return self.returncode


def worker_process(monkeypatch, output=b"", returncode=0, *, finished=True):
    """让 run_worker 拿到假子进程，并把它返回，供检查写进去的内容、有没有被杀掉和回收。"""
    process = WorkerProcess(output, returncode, finished=finished)

    async def spawn(*_arguments, limit, **_options):
        process.open(limit)
        return process

    monkeypatch.setattr(asyncio, "create_subprocess_exec", spawn)
    return process


class SkippingClock:
    """假时钟：睡眠只记下时长、把时间拨过去，不真的等；一个 worker 的用例用它。"""

    def __init__(self):
        self.now, self.sleeps = 0.0, []

    def time(self):
        return self.now

    async def sleep(self, seconds):
        self.sleeps.append(seconds)
        self.now += seconds
        await asyncio.sleep(0)


class ManualClock:
    """手拨的假时钟：睡眠一直停着，直到 advance 把时间拨到点；用来看等待期间谁都没有动。"""

    def __init__(self):
        self.now, self.sleepers = 0.0, []

    def time(self):
        return self.now

    async def sleep(self, seconds):
        due = asyncio.get_running_loop().create_future()
        self.sleepers.append((self.now + seconds, due))
        await due

    def waiting(self):
        """还停着的睡眠各自要等到什么时候。"""
        return [until for until, due in self.sleepers if not due.done()]

    async def advance(self, seconds):
        self.now += seconds
        for until, due in self.sleepers:
            if until <= self.now and not due.done():
                due.set_result(None)
        await settle()


async def settle():
    """让已经就绪的协程都跑到各自的下一个等待点；没有真实 IO 的用例里这些轮次足够。"""
    for _ in range(100):
        await asyncio.sleep(0)


async def eventually(condition):
    """等到条件成立；只让出事件循环，不靠睡多久来判断，一直不成立就超时失败。"""
    async with asyncio.timeout(5):
        while not condition():
            await asyncio.sleep(0)
