"""检索引擎的 Envoy 边车（服务身份第二期）：按 RAG_ENGINE_TLS_MODE 渲染 Envoy 配置。

- strict：必须出示客户端证书，按 URI SAN 授权，名单外 403；
  permissive：证书可选，只用 shadow_rules 计数、不拒绝。
- 证书走文件型 SDS，监视 /certs（OpenBao Agent 换证后不重启生效）；客户端证书按信任包与信任域核对。
- 调用方身份经 XFCC 带给引擎，请求里自带的同名头一律丢弃。
- 编排：引擎不再映射宿主端口；Envoy 与 Agent 只在 mtls profile 里，镜像锁定摘要；off 用明文覆盖文件。
断言只读仓库里的模板、静态文件与渲染结果，不起容器。
"""

import importlib.util
import os
import re
from pathlib import Path

import pytest
import yaml

ENGINE = Path(__file__).resolve().parents[1]
ENVOY = ENGINE / "envoy"
SPIFFE = "spiffe://github-dev/"


def render_module():
    spec = importlib.util.spec_from_file_location("envoy_render", ENVOY / "render.py")
    assert spec is not None and spec.loader is not None
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def rendered(mode):
    return yaml.safe_load(render_module().render(mode))


def chain(config):
    (listener,) = config["static_resources"]["listeners"]
    (filter_chain,) = listener["filter_chains"]
    return filter_chain


def tls(config):
    return chain(config)["transport_socket"]["typed_config"]


def hcm(config):
    (manager,) = chain(config)["filters"]
    return manager["typed_config"]


def rbac_of(config):
    (rbac_filter,) = [f for f in hcm(config)["http_filters"] if f["name"] == "envoy.filters.http.rbac"]
    return rbac_filter["typed_config"]


def rbac(mode):
    return rbac_of(rendered(mode))


def policies(rbac_config):
    (field,) = [key for key in ("rules", "shadow_rules") if key in rbac_config]
    assert rbac_config[field]["action"] == "ALLOW"
    return rbac_config[field]["policies"]


def principals(rbac_config, path):
    """该路径（前缀或精确）放行的 SPIFFE 身份；每条路径只许出现在一条策略里。"""
    found = []
    for policy in policies(rbac_config).values():
        matchers = [permission["url_path"]["path"] for permission in policy["permissions"]]
        if any(path in (matcher.get("prefix"), matcher.get("exact")) for matcher in matchers):
            found.append([p["authenticated"]["principal_name"]["exact"] for p in policy["principals"]])
    (only,) = found
    return sorted(only)


def sds_resource(secret_config):
    """按 SDS 配置的文件路径（容器内 /etc/envoy/sds/<名>）读仓库 envoy/sds/ 下的同名文件，
    取出唯一的 Secret。"""
    path = secret_config["sds_config"]["path_config_source"]["path"]
    assert path.startswith("/etc/envoy/sds/")
    document = yaml.safe_load((ENVOY / "sds" / Path(path).name).read_text())
    (secret,) = document["resources"]
    assert secret["name"] == secret_config["name"]
    return secret


def sds(config):
    (certificate,) = tls(config)["common_tls_context"]["tls_certificate_sds_secret_configs"]
    return sds_resource(certificate)["tls_certificate"]


def validation(config):
    return sds_resource(tls(config)["common_tls_context"]["validation_context_sds_secret_config"])[
        "validation_context"
    ]


def compose(name="compose.nas.yaml"):
    return yaml.safe_load((ENGINE / name).read_text())


def test_strict_requires_client_certificates():
    assert tls(rendered("strict"))["require_client_certificate"] is True


def test_permissive_asks_for_but_does_not_require_client_certificates():
    context = tls(rendered("permissive"))
    assert context["require_client_certificate"] is False
    # 有校验上下文，Envoy 才在握手里请求客户端证书；出示了照样按信任包校验
    assert "validation_context_sds_secret_config" in context["common_tls_context"]


def test_permissive_uses_shadow_rules_only():
    config = rbac("permissive")
    assert "rules" not in config and "shadow_rules" in config


def test_strict_enforces_rules_without_shadow():
    config = rbac("strict")
    assert "rules" in config and "shadow_rules" not in config


@pytest.mark.parametrize("mode", ["permissive", "strict"])
def test_v1_only_allows_rag(mode):
    assert principals(rbac(mode), "/v1/") == [SPIFFE + "rag"]


@pytest.mark.parametrize("mode", ["permissive", "strict"])
def test_metrics_only_allows_prometheus(mode):
    assert principals(rbac(mode), "/metrics") == [SPIFFE + "prometheus"]


@pytest.mark.parametrize("mode", ["permissive", "strict"])
def test_health_allows_rag_prometheus_and_dev_tools(mode):
    assert principals(rbac(mode), "/health") == sorted(SPIFFE + n for n in ("rag", "prometheus", "dev-tools"))


def test_nothing_else_is_allowed():
    """白名单之外的路径没有策略，strict 下一律 403。"""
    assert sorted(policies(rbac("strict"))) == ["engine-api", "health", "metrics"]


def test_certificates_come_from_a_watched_directory():
    certificate = sds(rendered("strict"))
    assert certificate["watched_directory"]["path"] == "/certs"
    assert certificate["certificate_chain"]["filename"] == "/certs/cert.pem"
    assert certificate["private_key"]["filename"] == "/certs/key.pem"


def test_client_certificates_are_checked_against_the_bundle_only():
    """信任域由 RBAC 的精确身份把关（另有中间 CA 的 URI 名字约束）。
    校验上下文里配 SAN 匹配会让 Envoy 强制要求客户端证书，
    permissive 就收不到不带证书的连接（Envoy 1.40 实测），所以不配。
    """
    context = validation(rendered("strict"))
    assert context["trusted_ca"]["filename"] == "/certs/ca.pem"
    assert context["watched_directory"]["path"] == "/certs"
    assert not {"match_typed_subject_alt_names", "match_subject_alt_names"} & set(context)


def test_caller_identity_reaches_the_engine_only_from_the_handshake():
    manager = hcm(rendered("strict"))
    assert manager["forward_client_cert_details"] == "SANITIZE_SET"
    assert manager["set_current_client_cert_details"] == {"uri": True}


def test_paths_are_normalized_before_authorization():
    manager = hcm(rendered("strict"))
    assert manager["normalize_path"] is True
    assert manager["merge_slashes"] is True
    assert manager["path_with_escaped_slashes_action"] == "REJECT_REQUEST"


def test_rbac_runs_before_the_router():
    names = [f["name"] for f in hcm(rendered("strict"))["http_filters"]]
    assert names == ["envoy.filters.http.rbac", "envoy.filters.http.router"]


def test_upstream_is_the_engine_container_with_room_for_the_parse_budget():
    config = rendered("strict")
    (cluster,) = config["static_resources"]["clusters"]
    (locality,) = cluster["load_assignment"]["endpoints"]
    (endpoint,) = locality["lb_endpoints"]
    assert endpoint["endpoint"]["address"]["socket_address"] == {"address": "rag-engine", "port_value": 8091}
    (virtual_host,) = hcm(config)["route_config"]["virtual_hosts"]
    for route in virtual_host["routes"]:
        assert route["route"]["cluster"] == cluster["name"]
        # 长文档解析：引擎 55 秒、Java 60 秒（README）；Envoy 缺省的 15 秒路由超时会先截断
        assert int(route["route"]["timeout"].removesuffix("s")) > 60


def test_access_log_records_the_caller_and_path_class_but_no_raw_path():
    """路径与查询串里有构建号、知识库编号：访问日志只记路由名（路径类别），与引擎自己的日志口径一致。"""
    manager = hcm(rendered("permissive"))
    (virtual_host,) = manager["route_config"]["virtual_hosts"]
    assert [route["name"] for route in virtual_host["routes"]] == ["engine-api", "metrics", "health", "other"]
    (access_log,) = manager["access_log"]
    fields = access_log["typed_config"]["log_format"]["json_format"]
    assert fields["caller"] == "%DOWNSTREAM_PEER_URI_SAN%"
    assert fields["route"] == "%ROUTE_NAME%"
    assert fields["shadow"] == "%DYNAMIC_METADATA(envoy.filters.http.rbac:shadow_engine_result)%"
    assert not any("PATH" in value for value in fields.values() if isinstance(value, str))


def test_bootstrap_names_the_node_because_sds_requires_it():
    """文件型 SDS 也要求启动配置带节点 id 与 cluster，否则 Envoy 拒绝启动（Envoy 1.40 实测）。"""
    node = rendered("strict")["node"]
    assert node["id"] and node["cluster"]


def test_no_admin_interface():
    assert "admin" not in rendered("strict")


@pytest.mark.parametrize("mode", ["off", "", "STRICT", "permissive ", None])
def test_other_modes_are_rejected(mode):
    with pytest.raises(ValueError):
        render_module().render(mode)


def test_another_environment_only_lets_its_own_callers_in():
    """信任域就是环境名：换一个环境，五处调用方身份要一起换，一处都不能还认 github-dev。"""
    text = render_module().render("strict", "acme-prod")
    config = rbac_of(yaml.safe_load(text))
    assert principals(config, "/v1/") == ["spiffe://acme-prod/rag"]
    assert principals(config, "/metrics") == ["spiffe://acme-prod/prometheus"]
    assert principals(config, "/health") == [
        "spiffe://acme-prod/" + n for n in ("dev-tools", "prometheus", "rag")
    ]
    assert "github-dev" not in text


@pytest.mark.parametrize(
    "name", ["", "GITHUB-DEV", "a b", "a/b", 'a"b', "a\n", "a.b", "a_b", "-a", "a-", "1a", "a" * 33, None]
)
def test_names_that_are_not_an_environment_name_are_rejected(name):
    """同一个名字也是 OpenBao 的信任域和各处的 DNS 名，那边怎么限制，这里就怎么限制。"""
    with pytest.raises(ValueError):
        render_module().render("strict", name)


def test_cli_takes_the_mode_from_the_environment(tmp_path, monkeypatch, capsys):
    output = tmp_path / "envoy.yaml"
    monkeypatch.setenv("RAG_ENGINE_TLS_MODE", "permissive")
    monkeypatch.delenv("RAG_ENGINE_TRUST_DOMAIN", raising=False)
    render_module().main(["--output", str(output)])
    config = rbac_of(yaml.safe_load(output.read_text()))
    assert "shadow_rules" in config
    # 没给信任域就是 github-dev：NAS 上照旧只给模式。写给哪个环境的要说出来，漏给了当场就看得到
    assert principals(config, "/v1/") == [SPIFFE + "rag"]
    assert "github-dev" in capsys.readouterr().out


@pytest.mark.parametrize("name", [None, ""])
def test_cli_does_not_guess_the_environment_of_a_whole_directory(name, tmp_path, monkeypatch, capsys):
    """写进目录是给别的服务器用的。当成 github-dev 的话，那里的 rag 会被全部拒绝，permissive 时还看不出来。"""
    monkeypatch.setenv("RAG_ENGINE_TLS_MODE", "strict")
    if name is None:
        monkeypatch.delenv("RAG_ENGINE_TRUST_DOMAIN", raising=False)
    else:
        monkeypatch.setenv("RAG_ENGINE_TRUST_DOMAIN", name)
    with pytest.raises(SystemExit) as stopped:
        render_module().main(["--directory", str(tmp_path / "config")])
    assert stopped.value.code == 2
    assert "RAG_ENGINE_TRUST_DOMAIN" in capsys.readouterr().err
    assert not (tmp_path / "config").exists()


def test_a_leftover_temporary_file_does_not_decide_who_can_read_the_result(tmp_path):
    """上一次写到一半被打断，留下的临时文件可能只有写它的人读得到。"""
    (tmp_path / "envoy.yaml.tmp").touch(mode=0o600)
    render_module().main(["--mode", "strict", "--output", str(tmp_path / "envoy.yaml")])
    assert (tmp_path / "envoy.yaml").stat().st_mode & 0o777 == 0o644


def test_the_documented_commands_name_the_environment():
    """Compose 会读 .env，渲染程序不读：照说明做的人漏了这一项，两个边车就各是各的环境。"""
    commands = [
        line
        for name in ("README.md", "compose.nas.yaml")
        for line in (ENGINE / name).read_text().splitlines()
        if "RAG_ENGINE_TLS_MODE=<" in line
    ]
    assert len(commands) == 2
    for line in commands:
        assert "RAG_ENGINE_TRUST_DOMAIN=<" in line


def test_cli_writes_everything_the_sidecars_read_into_one_directory(tmp_path, monkeypatch):
    """引擎镜像里带着这份程序：把两个边车要读的文件写进一个卷；它们各是各的用户，都不是 root。"""
    monkeypatch.setenv("RAG_ENGINE_TLS_MODE", "strict")
    monkeypatch.setenv("RAG_ENGINE_TRUST_DOMAIN", "acme-prod")
    previous = os.umask(0o077)
    try:
        for _ in range(2):  # 每次起编排都会再写一遍
            render_module().main(["--directory", str(tmp_path / "config")])
    finally:
        os.umask(previous)
    root = tmp_path / "config"
    entries = {str(path.relative_to(root)): path for path in root.rglob("*")}
    files = {name: path.read_text() for name, path in entries.items() if path.is_file()}
    assert files == {
        "envoy/envoy.yaml": render_module().render("strict", "acme-prod"),
        "envoy/sds/tls_certificate.yaml": (ENVOY / "sds" / "tls_certificate.yaml").read_text(),
        "envoy/sds/validation_context.yaml": (ENVOY / "sds" / "validation_context.yaml").read_text(),
        "openbao-agent/agent.hcl": (ENGINE / "openbao-agent" / "agent.hcl").read_text(),
    }
    for name, path in {**entries, ".": root}.items():
        assert path.stat().st_mode & 0o777 == (0o644 if path.is_file() else 0o755), name


def test_engine_publishes_no_host_port_any_more():
    assert "ports" not in compose()["services"]["rag-engine"]


def test_plain_override_restores_the_engine_port_for_off():
    (port,) = compose("compose.nas.plain.yaml")["services"]["rag-engine"]["ports"]
    assert port == "${RAG_ENGINE_BIND_IP:-127.0.0.1}:${RAG_ENGINE_HOST_PORT:-18091}:8091"


def test_envoy_and_agent_only_run_in_the_mtls_profile_with_pinned_images():
    services = compose()["services"]
    for name in ("envoy", "openbao-agent"):
        assert services[name]["profiles"] == ["mtls"]
        assert "@sha256:" in services[name]["image"]
    (port,) = services["envoy"]["ports"]
    assert port == "${RAG_ENGINE_BIND_IP:-127.0.0.1}:${RAG_ENGINE_HOST_PORT:-18091}:8443"


def test_envoy_reads_the_agent_certificates_read_only_once_they_exist():
    services = compose()["services"]
    assert "certs:/certs:ro" in services["envoy"]["volumes"]
    assert "certs:/certs" in services["openbao-agent"]["volumes"]
    assert services["envoy"]["depends_on"]["openbao-agent"]["condition"] == "service_healthy"


def test_envoy_reads_bind_mounts_and_the_key_through_its_primary_group():
    # NAS 编排目录里的绑定文件只认主组：以附加组 1000 读不到 envoy.yaml 与 sds（2026-12-03 实测），
    # 主组 1000 才行；内存盘上 Agent 写的 key.pem（0640，组 1000）也靠主组读。
    envoy = compose()["services"]["envoy"]
    assert envoy["user"] == "65532:1000"
    assert "group_add" not in envoy


def agent_configuration():
    """证书代理的配置，去掉注释。"""
    lines = (ENGINE / "openbao-agent" / "agent.hcl").read_text().splitlines()
    return "\n".join(line for line in lines if not line.lstrip().startswith("#"))


def test_agent_issues_the_rag_engine_identity_into_the_watched_directory():
    text = agent_configuration()
    assert '$env := env "RAG_ENGINE_TRUST_DOMAIN"' in text
    for argument in (
        "common_name=rag-engine.%s.internal",
        "alt_names=rag-engine.%s.internal",
        "uri_sans=spiffe://%s/rag-engine",
    ):
        assert f'printf "{argument}" $env' in text
    assert '{{- with pkiCert "pki/issue/rag-engine" $name $alternative $identity "ttl=24h" -}}' in text
    # 目的文件（pkiCert 的缓存）也在 /certs：它最后原子改名，触发 Envoy 的目录监视时 cert、key、ca 已经写好
    assert 'destination = "/certs/agent-cache.pem"' in text
    for name in ("cert.pem", "key.pem", "ca.pem"):
        assert f'writeToFile "/certs/{name}"' in text


def test_agent_takes_the_server_and_the_environment_from_its_container():
    """配置进了镜像，各个环境共用一份：连哪里、信哪个 CA、按什么名字核对证书，都由编排给。"""
    text = agent_configuration()
    assert "github-dev" not in text
    assert "vault {" not in text
    environment = compose()["services"]["openbao-agent"]["environment"]
    assert environment["BAO_ADDR"] == "${RAG_ENGINE_OPENBAO_ADDR:-https://orb-openbao:8200}"
    assert environment["BAO_CACERT"] == "/openbao/ca/ca.pem"
    # NAS 上什么都不用加：缺省就是现在这个环境
    assert environment["BAO_TLS_SERVER_NAME"] == "openbao.${RAG_ENGINE_TRUST_DOMAIN:-github-dev}.internal"
    assert environment["RAG_ENGINE_TRUST_DOMAIN"] == "${RAG_ENGINE_TRUST_DOMAIN:-github-dev}"


def test_agent_quits_when_it_cannot_log_in():
    """登录不上时缺省是自己一直重试：容器看着还是健康的，要到证书过期那天才会发现。"""
    method = re.search(r'method "approle" \{(.*?)\n  \}', agent_configuration(), re.S)
    # 写进里面那层 config 不起作用，所以连缩进一起认
    assert method and re.search(r"^    exit_on_err = true$", method.group(1), re.M)


def test_off_mode_does_not_need_mtls_only_variables():
    """Compose 对未启用 profile 里的服务也做变量插值（NAS 上 2.29.7 实测）：mtls 专用的变量若写成 ${X:?}，
    off 回退时整个编排都解析不了。mtls 服务里只用带缺省值的变量。"""
    services = compose()["services"]
    for name in ("envoy", "openbao-agent"):
        assert ":?" not in yaml.safe_dump(services[name]), name
