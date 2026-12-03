# 检索引擎 Envoy 边车的证书（服务身份第二期）：OpenBao Agent 以 rag-engine 身份签发、续签，写进与 Envoy 共用的 /certs。
# AppRole 登录（角色 rag-engine，策略 rag-engine-issue 只许 pki/issue/rag-engine，私钥由 OpenBao 生成交给 Agent、不入库）；
# role_id 与 secret_id 由私有工具 bao_enroll.py 经响应包装在 NAS 的临时容器里写进 auth 目录（0600），不经过维护者本机。
# OpenBao 的地址由编排的 BAO_ADDR 给（Agent 的 vault.address 可由它覆盖）：与 orb-openbao 同网络时为 https://orb-openbao:8200。

vault {
  ca_cert         = "/openbao/ca/ca.pem"
  tls_server_name = "openbao.github-dev.internal"
}

auto_auth {
  method "approle" {
    mount_path = "auth/approle"
    config = {
      role_id_file_path                   = "/openbao/agent/auth/role_id"
      secret_id_file_path                 = "/openbao/agent/auth/secret_id"
      remove_secret_id_file_after_reading = false
    }
  }
}

# 续签重试用尽就退出，由编排的 restart: unless-stopped 拉起，失败留在容器日志里
template_config {
  exit_on_retry_failure = true
}

# pkiCert 以目的文件为缓存：证书没到续签点（约 90% 寿命）就不重签；证书、CA、私钥都写进缓存，重启后才能取回私钥（OpenBao 模板文档）。
# Envoy 读 cert.pem（叶子在前、中间 CA 在后）、key.pem（0640，Envoy 以附加组 1000 读）与 ca.pem（离线根，校验调用方证书）。
# 三个文件先写好，最后目的文件原子改名进 /certs，触发 Envoy 对该目录的监视，证书与私钥成对重读，不用重启 Envoy。
template {
  contents    = <<-EOT
    {{- with pkiCert "pki/issue/rag-engine" "common_name=rag-engine.github-dev.internal" "alt_names=rag-engine.github-dev.internal" "uri_sans=spiffe://github-dev/rag-engine" "ttl=24h" -}}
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
