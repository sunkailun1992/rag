"""图谱自己恢复的演练：真实引擎镜像加真实 Neo4j，逐种制造故障并读回。

1. 数据库晚起来：引擎先启动，图谱 503；数据库起来以后自动变 200。
2. 短暂卡顿：租约节点被别的事务占住，直到引擎记下一次续期失败，图谱不能断。
3. 运行中断开再回来：停掉数据库直到引擎判定失租，再启动，引擎换新身份自己接上；
   断开期间解析照常，恢复时“进行中”的任务标成失败，全程引擎容器没有重启。

在装有 Docker 的机器上从 engine 目录运行；口令与令牌签发方都现场生成，
服务只走回环地址，两个容器结束时删除。
"""

import argparse
import base64
import contextlib
import json
import os
import secrets
import subprocess
import sys
import time
import urllib.error
import urllib.request

from acceptance_pdf import TEXT, acceptance_pdf
from neo4j import GraphDatabase
from synthetic_issuer import SyntheticIssuer

ENGINE, NEO4J = "graph-drill-engine", "graph-drill-neo4j"
BASE_URL, NEO4J_URL = "http://127.0.0.1:8091", "bolt://127.0.0.1:7687"
TENANT, BUILD_ID = "graph-drill", "graph-drill-running"
# 租约 30 秒、每 10 秒续一次；一次续期最多等 4 秒就算失败。
RENEWAL_SECONDS, ATTEMPT_SECONDS = 10, 4
RETRY = "rag_graph_worker_heartbeat_retry"
UNAVAILABLE = (503, {"error": {"code": "GRAPH_WORKER_UNAVAILABLE"}})


def docker(*arguments, **secret_environment):
    """口令只经环境变量传给 docker，不进命令行。"""
    done = subprocess.run(
        ["docker", *arguments],
        capture_output=True,
        text=True,
        timeout=180,
        env={**os.environ, **secret_environment},
    )
    if done.returncode:
        raise RuntimeError(f"docker {arguments[0]} 失败：{done.stderr.strip()[-500:]}")
    return done.stdout + done.stderr


def call(path, body=None, token=None):
    headers = {"X-Tenant-Id": TENANT, "Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    data = None if body is None else json.dumps(body).encode()
    try:
        with urllib.request.urlopen(
            urllib.request.Request(BASE_URL + path, data=data, headers=headers), timeout=60
        ) as response:
            return response.status, json.load(response)
    except urllib.error.HTTPError as error:
        with error:
            return error.code, json.load(error)


def health():
    # 端口还没监听时连接失败，按“还不知道”处理。
    with contextlib.suppress(OSError):
        return call("/health")[0]
    return None


def wait_for_health(expected, seconds):
    started = time.monotonic()
    while (actual := health()) != expected:
        if time.monotonic() - started > seconds:
            raise AssertionError(f"/health 在 {seconds} 秒内没有变成 {expected}，现在是 {actual}")
        time.sleep(0.2)
    return time.monotonic() - started


def diagnostics(event):
    """引擎日志里某种诊断的全部记录；日志每行一个 JSON。"""
    found = []
    for line in docker("logs", ENGINE).splitlines():
        with contextlib.suppress(ValueError):
            record = json.loads(line)
            if isinstance(record, dict) and str(record.get("diagnostic", "")).startswith(event):
                found.append(record)
    return found


def expect(actual, expected, what):
    if actual != expected:
        raise AssertionError(f"{what}：应为 {expected}，实际 {actual}")


class Drill:
    def __init__(self, issuer, password):
        self.issuer, self.password = issuer, password

    def start_engine(self, image):
        environment = {
            "RAG_ENGINE_KEYCLOAK_ISSUER": self.issuer.issuer,
            "RAG_ENGINE_JWKS_URL": self.issuer.jwks_url,
            "RAG_ENGINE_GRAPH_ENABLED": "true",
            "RAG_ENGINE_GRAPH_RETRIEVAL_ENABLED": "true",
            "RAG_ENGINE_NEO4J_URL": NEO4J_URL,
            "RAG_ENGINE_NEO4J_PASSWORD": self.password,
            # 只为满足“配置齐全”：演练不建图，不会真的去连 Qdrant 和模型。
            "RAG_ENGINE_QDRANT_URL": "http://127.0.0.1:9",
            "RAG_ENGINE_QDRANT_WARMUP_SECONDS": "0",
            "RAG_ENGINE_QWEN_BASE_URL": "http://127.0.0.1:9",
            "RAG_ENGINE_QWEN_API_KEY": secrets.token_hex(16),
        }
        names = [item for name in environment for item in ("-e", name)]
        # 限额与部署一致；宿主网络让容器够得着本机回环上的签发方和数据库。
        limits = ["--memory=1536m", "--cpus=1", "--pids-limit=64", "--read-only"]
        limits += ["--tmpfs", "/tmp:rw,size=32m,mode=1777", "--network", "host"]
        docker("run", "-d", "--name", ENGINE, *limits, *names, image, **environment)

    def create_neo4j(self, image):
        options = ["--name", NEO4J, "-p", "127.0.0.1:7687:7687", "-e", "NEO4J_AUTH"]
        docker("create", *options, image, NEO4J_AUTH="neo4j/" + self.password)

    def query(self, query, **parameters):
        with GraphDatabase.driver(NEO4J_URL, auth=("neo4j", self.password)) as driver:
            records, _, _ = driver.execute_query(query, parameters, database_="neo4j")
        return [record.data() for record in records]

    def owner(self):
        return self.query("MATCH (r:RagGraphRuntime {key:'worker'}) RETURN r.owner AS owner")[0]["owner"]

    def parse(self):
        document = {
            "sourceName": "acceptance.pdf",
            "title": "Graph drill",
            "contentBase64": base64.b64encode(acceptance_pdf()).decode(),
            "maxChunkCharacters": 1000,
        }
        status, payload = call("/v1/parses", document, self.issuer.token("github-rag"))
        expect(status, 200, "解析接口")
        assert TEXT in payload["chunks"][0]["content"]

    def deactivate(self):
        """停用文档：图谱接口里最简单的一次真实写入，事务里核对 owner 与租约。"""
        body = {"documentId": "graph-drill-document", "documentRevision": 1}
        return call("/v1/graphs/deactivations", body, self.issuer.token("github-rag"))

    def wait_until_deactivated(self, seconds):
        # 数据库刚起来，查询计划要重新编译，头几次写入可能超过引擎的 3 秒预算；停用是幂等的，等到写成为止。
        started = time.monotonic()
        while (answer := self.deactivate())[0] != 200:
            if time.monotonic() - started > seconds:
                raise AssertionError(f"图谱可用以后 {seconds} 秒内停用文档没有成功：{answer}")
            time.sleep(1)

    def late_database(self, engine_image, neo4j_image):
        self.create_neo4j(neo4j_image)
        self.start_engine(engine_image)
        wait_for_health(503, 60)
        expect(self.deactivate(), UNAVAILABLE, "数据库没起来时停用文档")
        docker("start", NEO4J)
        seconds = wait_for_health(200, 240)
        self.wait_until_deactivated(60)
        print(f"情形一 数据库晚起来：启动数据库后 {seconds:.1f} 秒，图谱自动可用", flush=True)

    def brief_stall(self):
        with GraphDatabase.driver(NEO4J_URL, auth=("neo4j", self.password)) as driver:
            with driver.session(database="neo4j") as session, session.begin_transaction() as transaction:
                transaction.run("MATCH (r:RagGraphRuntime {key:'worker'}) SET r.lock=r.lock+1").consume()
                # 占固定的几秒不可靠：续期排在快放锁的时候，等一等就成功了，什么也没测到。
                started, before = time.monotonic(), len(diagnostics(RETRY))
                while len(retries := diagnostics(RETRY)) == before:
                    if time.monotonic() - started > 2 * (RENEWAL_SECONDS + ATTEMPT_SECONDS):
                        raise AssertionError("占着锁，引擎却一直没有记下续期失败")
                    self.stays_ready(0.5)
                held = time.monotonic() - started
                transaction.rollback()
        # 放锁以后再看一个续期周期，晚到的失租也算失败。
        self.stays_ready(RENEWAL_SECONDS + ATTEMPT_SECONDS)
        expect(diagnostics("rag_graph_worker_failed"), [], "短暂卡顿期间的失租记录")
        reason = f"{retries[-1]['failure_class']} {retries[-1].get('neo4j_code', '-')}"
        print(f"情形二 短暂卡顿：占锁 {held:.1f} 秒，续期失败（{reason}）后自己续上，图谱没有断", flush=True)

    @staticmethod
    def stays_ready(seconds):
        until = time.monotonic() + seconds
        while time.monotonic() < until:
            expect(health(), 200, "短暂卡顿期间的 /health")
            time.sleep(0.2)

    def dropped_database(self):
        inspect = ["inspect", "--format", "{{.State.StartedAt}} {{.RestartCount}}", ENGINE]
        container, owner = docker(*inspect), self.owner()
        self.query(
            "CREATE (:RagGraphJob {buildId:$id,tenant:$tenant,knowledgeBase:'general',status:'RUNNING'})",
            id=BUILD_ID,
            tenant=TENANT,
        )
        docker("stop", NEO4J)
        lost = wait_for_health(503, 60)
        expect(self.deactivate(), UNAVAILABLE, "断开期间停用文档")
        self.parse()
        docker("start", NEO4J)
        seconds = wait_for_health(200, 240)
        expect(docker(*inspect), container, "引擎容器的启动时刻与重启次数")
        assert self.owner() != owner, "恢复后仍是旧身份"
        job = self.query(
            "MATCH (j:RagGraphJob {buildId:$id}) RETURN j.status AS status,j.errorCode AS code", id=BUILD_ID
        )
        expect(job, [{"status": "FAILED", "code": "GRAPH_WORKER_RESTARTED"}], "断开时“进行中”的任务")
        self.wait_until_deactivated(60)
        failures = diagnostics("rag_graph_worker_failed")
        recoveries = diagnostics("rag_graph_worker_recovered")
        expect((len(failures), len(recoveries)), (1, 1), "失租与恢复各记一条")
        print(
            f"情形三 断开再回来：断开 {lost:.1f} 秒后判定失租（{failures[0]['failure_class']}），"
            f"启动数据库后 {seconds:.1f} 秒自动恢复；{recoveries[0]['diagnostic']}",
            flush=True,
        )


def main():
    parser = argparse.ArgumentParser(
        description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter
    )
    parser.add_argument("--engine-image", required=True)
    parser.add_argument("--neo4j-image", required=True)
    images = parser.parse_args()
    try:
        with SyntheticIssuer() as issuer:
            drill = Drill(issuer, secrets.token_hex(24))
            drill.late_database(images.engine_image, images.neo4j_image)
            drill.brief_stall()
            drill.dropped_database()
    except Exception:
        # 引擎日志只有白名单字段，可以直接打印。
        with contextlib.suppress(Exception):
            print("\n".join(docker("logs", "--tail", "60", ENGINE).splitlines()), file=sys.stderr)
        raise
    finally:
        with contextlib.suppress(Exception):
            docker("rm", "-f", "-v", ENGINE, NEO4J)
    print("图谱恢复演练三种情形全部通过")


if __name__ == "__main__":
    main()
