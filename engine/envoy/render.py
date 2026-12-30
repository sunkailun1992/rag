"""渲染检索引擎 Envoy 边车的启动配置（服务身份第二期）。

用法：python3 envoy/render.py [--mode permissive|strict] [--trust-domain 环境名]
                              [--output 路径 | --directory 目录]
  - 模式缺省取环境变量 RAG_ENGINE_TLS_MODE。
    - strict：没有有效的客户端证书握手即失败；RBAC 按调用方身份放行，名单外 403。
    - permissive：客户端证书可选（出示了照样校验）；RBAC 只评估（shadow_rules），
      按访问日志与统计计“本该拒绝”，不拒绝。
  - 信任域就是环境名，放行的是 spiffe://<信任域>/ 下的身份；缺省取环境变量
    RAG_ENGINE_TRUST_DOMAIN。不读 .env：起编排时用的是哪个值，这里就要给哪个值。
  - --output 只写启动配置，缺省 envoy/generated/envoy.yaml（不进 Git），编排把它只读挂到
    /etc/envoy/envoy.yaml；改完重建 envoy 容器才生效。没给信任域就是 github-dev。
  - --directory 把启动配置、sds/ 与证书代理的配置一起写进一个目录。引擎镜像里带着这份程序与模板，
    换一台服务器部署时由镜像渲染，不用检出仓库。信任域一定要给。
  - off 不用 Envoy：编排不开 mtls profile，改叠 compose.nas.plain.yaml，让引擎照旧直接映射宿主端口。
只用标准库，NAS 与本机都能直接跑。
"""

import argparse
import os
import re
from pathlib import Path

HERE = Path(__file__).resolve().parent
TEMPLATE = HERE / "envoy.yaml.tmpl"
AGENT = HERE.parent / "openbao-agent" / "agent.hcl"
# 与 utils 的环境名同一条规则：它还是 OpenBao 的信任域与各处的 DNS 名。
TRUST_DOMAIN = re.compile(r"[a-z](?:[a-z0-9-]{0,30}[a-z0-9])?")
MODES = {
    "strict": {"REQUIRE_CLIENT_CERTIFICATE": "true", "RBAC_FIELD": "rules"},
    "permissive": {"REQUIRE_CLIENT_CERTIFICATE": "false", "RBAC_FIELD": "shadow_rules"},
}


def render(mode, trust_domain="github-dev"):
    """按模式与信任域填模板，返回 Envoy 启动配置的 YAML 文本；模式不认识、信任域写得不对就报错。"""
    if mode not in MODES:
        raise ValueError(f"RAG_ENGINE_TLS_MODE 只能是 permissive 或 strict（off 不用 Envoy），收到 {mode!r}")
    if not TRUST_DOMAIN.fullmatch(trust_domain or ""):
        raise ValueError(
            "RAG_ENGINE_TRUST_DOMAIN 要以小写字母开头，只含小写字母、数字与连字符，不以连字符结尾，"
            f"最长 32 个字符，收到 {trust_domain!r}"
        )
    text = TEMPLATE.read_text(encoding="utf-8")
    for key, value in MODES[mode].items():
        placeholder = f"__{key}__"
        if text.count(placeholder) != 1:
            raise ValueError(f"模板里的 {placeholder} 应恰好出现一次")
        text = text.replace(placeholder, value)
    text = text.replace("__TRUST_DOMAIN__", trust_domain)
    leftover = sorted(set(re.findall(r"__[A-Z][A-Z_]*__", text)))
    if leftover:
        raise ValueError(f"模板里还有没填的占位符：{', '.join(leftover)}")
    return text


def write(path, text):
    """先写临时文件再改名，正在读它的容器不会看到一半。"""
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_name(path.name + ".tmp")
    temporary.unlink(missing_ok=True)
    temporary.write_text(text, encoding="utf-8")
    os.replace(temporary, path)


def main(argv=None):
    parser = argparse.ArgumentParser(description="渲染检索引擎 Envoy 边车的启动配置")
    parser.add_argument("--mode", default=os.environ.get("RAG_ENGINE_TLS_MODE"), help="permissive 或 strict")
    domain = os.environ.get("RAG_ENGINE_TRUST_DOMAIN")
    parser.add_argument("--trust-domain", default=domain, help="信任域，就是环境名")
    target = parser.add_mutually_exclusive_group()
    target.add_argument("--output", type=Path, default=HERE / "generated" / "envoy.yaml", help="只写启动配置")
    target.add_argument("--directory", type=Path, help="把两个边车要读的文件都写进这个目录")
    args = parser.parse_args(argv)
    if args.directory and not args.trust_domain:
        parser.error("写进目录是给别的服务器用的，要用 --trust-domain 或 RAG_ENGINE_TRUST_DOMAIN 给出环境名")
    trust_domain = args.trust_domain or "github-dev"
    # 读它们的容器各是各的用户，都不是 root：写出来的目录与文件要人人可读，不看调用方的 umask。
    os.umask(0o022)
    text = render(args.mode, trust_domain)
    if args.directory:
        write(args.directory / "envoy" / "envoy.yaml", text)
        for source in (*sorted((HERE / "sds").glob("*.yaml")), AGENT):
            write(args.directory / source.relative_to(HERE.parent), source.read_text(encoding="utf-8"))
    else:
        write(args.output, text)
    print(f"已按 {args.mode} 为环境 {trust_domain} 渲染 {args.directory or args.output}")


if __name__ == "__main__":
    main()
