"""两个边车的演练：配置由真实引擎镜像写出来，照 compose.nas.yaml 起一遍，证书由真的 OpenBao 签。

1. 凭据不对：证书代理自己退出。一直重试的话，容器看着还健康，要到证书过期才发现。
2. 凭据对了：签出来的是这个环境的引擎身份，入口拿它接住 TLS，把 rag 的请求转给引擎。
3. 别的服务拿着自己的证书收到 403，没有证书的连不上。

在装有 Docker 的机器上从 engine 目录运行，要先有 .env（照 .env.example 拷一份就行）。
OpenBao 是开发模式，令牌现场生成；端口只绑回环地址，容器、卷与网络结束时删除。
"""

import argparse
import contextlib
import http.client
import json
import os
import secrets
import ssl
import subprocess
import sys
import tempfile
import time
import urllib.request
from pathlib import Path

import yaml

ENGINE = Path(__file__).resolve().parents[1]
ENVIRONMENT, PROJECT = "acceptance", "sidecar-drill"
ENTRANCE_PORT, OPENBAO_PORT = 18091, 18200
SERVER = f"rag-engine.{ENVIRONMENT}.internal"


def expect(actual, expected, what):
    if actual != expected:
        raise AssertionError(f"{what}：应为 {expected}，实际 {actual}")


def wait_until(attempt, seconds, what):
    """等到 attempt() 给出真值；连不上、文件还没写出来都算还没好。"""
    deadline, reason = time.monotonic() + seconds, "一直没好"
    while time.monotonic() < deadline:
        try:
            if attempt():
                return
        except (OSError, http.client.HTTPException) as error:
            reason = type(error).__name__
        time.sleep(0.5)
    raise AssertionError(f"{what}：等了 {seconds} 秒，最后一次 {reason}")


class Drill:
    def __init__(self, image, directory):
        self.image, self.directory, self.token = image, directory, secrets.token_hex(24)
        self.bundle, self.credentials = directory / "trust-bundle.pem", directory / "auth"
        self.environment = {
            **os.environ,
            "BAO_DEV_ROOT_TOKEN_ID": self.token,
            "RAG_ENGINE_IMAGE": image,
            "RAG_ENGINE_TRUST_DOMAIN": ENVIRONMENT,
            "RAG_ENGINE_TRUST_BUNDLE": str(self.bundle),
            "RAG_ENGINE_AGENT_AUTH_DIR": str(self.credentials),
            "RAG_ENGINE_HOST_PORT": str(ENTRANCE_PORT),
            # 这里不起 OCR，编排要求给而已。
            "RAG_OCR_IMAGE": "not-used",
            "RAG_OCR_API_KEY": "not-used",
        }

    def docker(self, *arguments, timeout=300, check=True):
        """令牌只经环境变量传给 docker，不进命令行。"""
        done = subprocess.run(
            ["docker", *arguments],
            cwd=ENGINE,
            env=self.environment,
            capture_output=True,
            text=True,
            timeout=timeout,
        )
        if check and done.returncode:
            raise RuntimeError(f"docker {arguments[0]} 失败：{done.stderr.strip()[-800:]}")
        return done

    def compose(self, *arguments, **options):
        files = ["-p", PROJECT, "-f", "compose.nas.yaml", "-f", str(self.directory / "drill.json")]
        return self.docker("compose", *files, "--profile", "mtls", *arguments, **options)

    def write_configuration(self):
        """两个边车的配置由镜像写，和换一台服务器部署时一样；编排只换这几样的来源，再加一个 OpenBao。"""
        config, certificates = self.directory / "config", self.directory / "tls"
        for directory, permissions in ((config, 0o755), (self.credentials, 0o755), (certificates, 0o777)):
            directory.mkdir()
            directory.chmod(permissions)
        self.docker(
            *("run", "--rm", "--network", "none", "--read-only", "--user", f"{os.getuid()}:{os.getgid()}"),
            *("-v", f"{config}:/config", "-e", "RAG_ENGINE_TLS_MODE=strict", "-e", "RAG_ENGINE_TRUST_DOMAIN"),
            *(self.image, "python", "envoy/render.py", "--directory", "/config"),
        )
        agent = yaml.safe_load((ENGINE / "compose.nas.yaml").read_text())["services"]["openbao-agent"]
        services = {
            "openbao-agent": {
                "volumes": [f"{config}/openbao-agent/agent.hcl:/openbao/agent/config/agent.hcl:ro"],
            },
            "envoy": {
                "volumes": [
                    f"{config}/envoy/envoy.yaml:/etc/envoy/envoy.yaml:ro",
                    f"{config}/envoy/sds:/etc/envoy/sds:ro",
                ],
            },
            # 只看请求到没到引擎，不验令牌：签发方是保留域名，公钥也取不到。
            "rag-engine": {
                "environment": {
                    "RAG_ENGINE_KEYCLOAK_ISSUER": f"https://keycloak.invalid/realms/{ENVIRONMENT}",
                    "RAG_ENGINE_JWKS_URL": "http://127.0.0.1:9/certs",
                },
            },
            # 服务名是证书代理缺省要连的那个；开发模式把主机名写进它自己的证书。
            "orb-openbao": {
                "image": agent["image"],
                "hostname": f"openbao.{ENVIRONMENT}.internal",
                "command": ["server", "-dev", "-dev-tls", "-dev-tls-cert-dir=/tls"],
                "environment": ["BAO_DEV_ROOT_TOKEN_ID"],
                "volumes": [f"{certificates}:/tls"],
                "ports": [f"127.0.0.1:{OPENBAO_PORT}:8200"],
                "networks": ["rag-egress"],
            },
        }
        (self.directory / "drill.json").write_text(json.dumps({"services": services}))

    def bao(self, path, body=None):
        """给了 body 是写，不给是读；返回响应里的 data。"""
        context = ssl.create_default_context(cafile=str(self.directory / "tls" / "vault-ca.pem"))
        data = None if body is None else json.dumps(body).encode()
        address, headers = f"https://127.0.0.1:{OPENBAO_PORT}/v1/{path}", {"X-Vault-Token": self.token}
        request = urllib.request.Request(address, data, headers)
        with urllib.request.urlopen(request, context=context, timeout=30) as response:
            content = response.read()
        return json.loads(content)["data"] if content else {}

    def prepare_openbao(self):
        """照 utils 的 Terraform：角色只签得出自己的名字与身份，代理的策略只许它为自己签。"""
        self.compose("up", "-d", "orb-openbao")
        wait_until(lambda: self.bao("sys/mounts"), 60, "OpenBao 没有起来")
        # 根只签中间 CA，各服务的证书由中间 CA 签：信任包里只有根，所以两头都要把中间 CA 一起交出来。
        for mount in ("root", "pki"):
            self.bao(f"sys/mounts/{mount}", {"type": "pki"})
        subject = {"common_name": f"{PROJECT} root", "key_type": "ec", "ttl": "720h"}
        root = self.bao("root/root/generate/internal", subject)["certificate"]
        subject = {"common_name": f"{PROJECT} intermediate", "key_type": "ec"}
        request = self.bao("pki/intermediate/generate/internal", subject)["csr"]
        signed = self.bao("root/root/sign-intermediate", {"csr": request, "ttl": "360h", **subject})
        self.bao("pki/intermediate/set-signed", {"certificate": signed["certificate"]})
        # 真实部署里 OpenBao 自己的证书也出自这个根；开发模式的是它自己生成的，一起放进信任包。
        own = (self.directory / "tls" / "vault-ca.pem").read_text()
        self.bundle.write_text(own.strip() + "\n" + root.strip() + "\n")
        for name in ("rag-engine", "rag", "user"):
            role = {
                "allowed_uri_sans": [f"spiffe://{ENVIRONMENT}/{name}"],
                "allowed_domains": [name, f"{name}.{ENVIRONMENT}.internal"],
                "allow_bare_domains": True,
                "allow_localhost": False,
                "key_type": "ec",
                "server_flag": name == "rag-engine",
                "client_flag": name != "rag-engine",
                "max_ttl": "24h",
            }
            self.bao(f"pki/roles/{name}", role)
        for name in ("rag", "user"):
            subject = {"common_name": name, "uri_sans": f"spiffe://{ENVIRONMENT}/{name}"}
            issued = self.bao(f"pki/issue/{name}", subject)
            parts = [issued[part].strip() + "\n" for part in ("private_key", "certificate", "issuing_ca")]
            (self.directory / f"{name}.pem").write_text("".join(parts))
        policy = 'path "pki/issue/rag-engine" { capabilities = ["update"] }'
        self.bao("sys/policies/acl/rag-engine-issue", {"policy": policy})
        self.bao("sys/auth/approle", {"type": "approle"})
        self.bao("auth/approle/role/rag-engine", {"token_policies": ["rag-engine-issue"]})
        role_id = self.bao("auth/approle/role/rag-engine/role-id")["role_id"]
        (self.credentials / "role_id").write_text(role_id)

    def refused_credentials(self):
        (self.credentials / "secret_id").write_text(secrets.token_hex(16))
        started = time.monotonic()
        try:
            done = self.compose("run", "--rm", "--no-deps", "-T", "openbao-agent", timeout=120, check=False)
        except subprocess.TimeoutExpired:
            raise AssertionError("凭据不对，证书代理 120 秒还没有退出") from None
        output = done.stdout + done.stderr
        if not done.returncode or "error authenticating" not in output:
            raise AssertionError(f"证书代理不是因为登录不上退出的（{done.returncode}）：{output[-800:]}")
        print(f"情形一 凭据不对：证书代理 {time.monotonic() - started:.1f} 秒内退出", flush=True)

    def call(self, caller, method, path):
        """拿 caller 的证书从入口进去，返回状态码与对面证书里的名字；caller 是 None 就不带证书。"""
        context = ssl.create_default_context(cafile=str(self.bundle))
        if caller:
            context.load_cert_chain(self.directory / f"{caller}.pem")
        with contextlib.closing(
            http.client.HTTPConnection("127.0.0.1", ENTRANCE_PORT, timeout=20)
        ) as connection:
            connection.connect()
            connection.sock = context.wrap_socket(connection.sock, server_hostname=SERVER)
            connection.request(method, path, "{}", {"Content-Type": "application/json"})
            names = sorted(connection.sock.getpeercert()["subjectAltName"])
            return connection.getresponse().status, names

    def accepted_credentials(self):
        secret_id = self.bao("auth/approle/role/rag-engine/secret-id", {})["secret_id"]
        (self.credentials / "secret_id").write_text(secret_id)
        started = time.monotonic()
        self.compose("up", "-d", "--wait", "--wait-timeout", "180", "envoy")
        # 入口不等引擎就绪，引擎可能还在起。
        wait_until(lambda: self.call("rag", "GET", "/health")[0] == 200, 60, "rag 从入口连不到引擎")
        seconds = time.monotonic() - started
        identity = [("DNS", SERVER), ("URI", f"spiffe://{ENVIRONMENT}/rag-engine")]
        expect(self.call("rag", "GET", "/health")[1], identity, "入口证书里的名字")
        expect(self.call("rag", "POST", "/v1/parses")[0], 401, "rag 没带令牌，请求到了引擎再被拒绝")
        print(f"情形二 凭据对了：{seconds:.1f} 秒后入口带着引擎的身份接住了 rag 的请求", flush=True)

    def other_callers(self):
        for method, path in (("GET", "/health"), ("POST", "/v1/parses")):
            expect(self.call("user", method, path)[0], 403, f"user 拿着自己的证书访问 {path}")
        try:
            status = self.call(None, "GET", "/health")[0]
        except (OSError, http.client.HTTPException):
            status = None
        expect(status, None, "没有证书的连接")
        print("情形三 别的调用方：user 收到 403，没有证书的连不上", flush=True)


def main():
    parser = argparse.ArgumentParser(
        description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter
    )
    parser.add_argument("--engine-image", required=True)
    image = parser.parse_args().engine_image
    with tempfile.TemporaryDirectory(prefix="sidecar-drill-") as directory:
        drill = Drill(image, Path(directory))
        try:
            drill.write_configuration()
            drill.prepare_openbao()
            drill.refused_credentials()
            drill.accepted_credentials()
            drill.other_callers()
        except Exception:
            # 不打印 OpenBao 自己的日志：开发模式会把令牌写在里面。
            with contextlib.suppress(Exception):
                logs = drill.compose(
                    "logs", "--no-color", "--tail", "40", "openbao-agent", "envoy", "rag-engine"
                )
                print(logs.stdout, file=sys.stderr)
            raise
        finally:
            with contextlib.suppress(Exception):
                drill.compose("down", "--volumes", "--remove-orphans")
    print("边车演练三种情形全部通过")


if __name__ == "__main__":
    main()
