"""渲染检索引擎 Envoy 边车的启动配置（服务身份第二期）。

用法：python3 envoy/render.py [--mode permissive|strict] [--output 路径]
  - 模式缺省取环境变量 RAG_ENGINE_TLS_MODE。
    - strict：没有有效的客户端证书握手即失败；RBAC 按调用方身份放行，名单外 403。
    - permissive：客户端证书可选（出示了照样校验）；RBAC 只评估（shadow_rules），
      按访问日志与统计计“本该拒绝”，不拒绝。
  - 输出缺省 envoy/generated/envoy.yaml（不进 Git），编排把它只读挂到 /etc/envoy/envoy.yaml；
    改完重建 envoy 容器才生效。
  - off 不用 Envoy：编排不开 mtls profile，改叠 compose.nas.plain.yaml，让引擎照旧直接映射宿主端口。
只用标准库，NAS 与本机都能直接跑。
"""

import argparse
import os
import re
from pathlib import Path

HERE = Path(__file__).resolve().parent
TEMPLATE = HERE / "envoy.yaml.tmpl"
MODES = {
    "strict": {"REQUIRE_CLIENT_CERTIFICATE": "true", "RBAC_FIELD": "rules"},
    "permissive": {"REQUIRE_CLIENT_CERTIFICATE": "false", "RBAC_FIELD": "shadow_rules"},
}


def render(mode):
    """按模式填模板，返回 Envoy 启动配置的 YAML 文本；模式不认识就报错，不给缺省。"""
    if mode not in MODES:
        raise ValueError(f"RAG_ENGINE_TLS_MODE 只能是 permissive 或 strict（off 不用 Envoy），收到 {mode!r}")
    text = TEMPLATE.read_text(encoding="utf-8")
    for key, value in MODES[mode].items():
        placeholder = f"__{key}__"
        if text.count(placeholder) != 1:
            raise ValueError(f"模板里的 {placeholder} 应恰好出现一次")
        text = text.replace(placeholder, value)
    leftover = sorted(set(re.findall(r"__[A-Z][A-Z_]*__", text)))
    if leftover:
        raise ValueError(f"模板里还有没填的占位符：{', '.join(leftover)}")
    return text


def main(argv=None):
    parser = argparse.ArgumentParser(description="渲染检索引擎 Envoy 边车的启动配置")
    parser.add_argument("--mode", default=os.environ.get("RAG_ENGINE_TLS_MODE"), help="permissive 或 strict")
    parser.add_argument("--output", type=Path, default=HERE / "generated" / "envoy.yaml")
    args = parser.parse_args(argv)
    text = render(args.mode)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    temporary = args.output.with_name(args.output.name + ".tmp")
    temporary.write_text(text, encoding="utf-8")
    os.replace(temporary, args.output)
    print(f"已按 {args.mode} 渲染 {args.output}")


if __name__ == "__main__":
    main()
