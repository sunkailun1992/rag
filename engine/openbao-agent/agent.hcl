# 检索引擎 Envoy 边车的证书（服务身份第二期）：OpenBao Agent 以 rag-engine 身份签发、续签，写进与 Envoy 共用的 /certs。
# AppRole 登录（角色 rag-engine，策略 rag-engine-issue 只许 pki/issue/rag-engine，私钥由 OpenBao 生成交给 Agent、不入库）；
# role_id 与 secret_id 由登记工具经响应包装写进 auth 目录（0600），不经过维护者本机。
# 连哪里、信哪个 CA、按什么名字核对证书取容器的环境变量 BAO_ADDR、BAO_CACERT、BAO_TLS_SERVER_NAME，环境名取
# RAG_ENGINE_TRUST_DOMAIN：配置带在引擎镜像里，各个环境共用一份。

auto_auth {
  method "approle" {
    mount_path = "auth/approle"
    # 登录不上就退出。缺省是自己一直重试：容器看着还是健康的，要到证书过期那天才会发现
    exit_on_err = true
    config = {
      role_id_file_path                   = "/openbao/agent/auth/role_id"
      secret_id_file_path                 = "/openbao/agent/auth/secret_id"
      remove_secret_id_file_after_reading = false
    }
  }
}

# 续签重试用尽也退出。两种都由编排的 restart: unless-stopped 拉起，失败留在容器日志里
template_config {
  exit_on_retry_failure = true
}

# pkiCert 以目的文件为缓存：证书没到续签点（约 90% 寿命）就不重签；证书、CA、私钥都写进缓存，重启后才能取回私钥（OpenBao 模板文档）。
# Envoy 读 cert.pem（叶子在前、中间 CA 在后）、key.pem（0640，Envoy 靠主组 1000 读）与 ca.pem（离线根，校验调用方证书）。
# 三个文件先写好，最后目的文件原子改名进 /certs，触发 Envoy 对该目录的监视，证书与私钥成对重读，不用重启 Envoy。
template {
  contents    = <<-EOT
    {{- $env := env "RAG_ENGINE_TRUST_DOMAIN" -}}
    {{- $name := printf "common_name=rag-engine.%s.internal" $env -}}
    {{- $alternative := printf "alt_names=rag-engine.%s.internal" $env -}}
    {{- $identity := printf "uri_sans=spiffe://%s/rag-engine" $env -}}
    {{- with pkiCert "pki/issue/rag-engine" $name $alternative $identity "ttl=24h" -}}
    {{ .Cert }}{{ .CA }}{{ .Key }}
    {{ .Cert | writeToFile "/certs/cert.pem" "" "" "0644" }}
    {{ .CA | writeToFile "/certs/cert.pem" "" "" "0644" "append" }}
    {{ .Key | writeToFile "/certs/key.pem" "" "" "0640" }}
    {{ file "/openbao/ca/ca.pem" | writeToFile "/certs/ca.pem" "" "" "0644" }}
    {{- end -}}
  EOT
  destination = "/certs/agent-cache.pem"
  perms       = "0600"
}
