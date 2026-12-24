# GitHub 环境配置入口规范

个人项目与美联公司开发环境分别维护。代码只用 main（正式主干）和短功能分支，不再建 test、preprod 长期分支（见 `BRANCHING_SPEC.md`）；Git 阶段不自动切换 Spring profile 或 Nacos namespace，也不代表环境已部署。

| profile | 默认 namespace | Nacos 地址变量 |
|---|---|---|
| dev | github-dev | GITHUB_NACOS_DEV_SERVER_ADDR → GITHUB_NACOS_SERVER_ADDR（不带默认地址，两者都缺时启动失败） |
| test | github-dev | 同 dev |
| prod | github-dev | 同 dev |

按用户当前决定，三个 profile 均连接个人 `github-dev`，统一接受 `GITHUB_NACOS_DEV_NAMESPACE` 显式覆盖，不再接受旧 `NACOS_NAMESPACE` 回退。`test`、`prod` profile 名称不代表已经建立或部署对应环境；不得指向公司 dev 临时替代。未来建立独立环境时，需同时调整 profile、契约测试与本规范。

application.yml 仅保留端口、服务名、默认 APP_ENV=dev 与 GITHUB_NACOS_GROUP。application-*.yml 同时声明连接地址、namespace、config/discovery 绑定和本 profile 的 spring.config.import。真实中间件、业务开关和密钥仍在对应 Nacos；不将业务配置搬回本地 profile。

config 与 discovery 共用 custom.nacos-ip/custom.namespace。Dubbo、Nacos AI Registry 和 Prompt SDK 也必须显式引用它们；独立 SDK 的 username/password 不能假设继承 Spring Cloud 配置。Gateway 不承担业务认证。

个人环境的可提交模板、私有渲染、CAS 发布、数据库与统一 X File Storage 入口统一见同级 utils/ops/github-dev/README.md。私有配置保存在 ~/.config/kellen-github/，本机 dev 引导文件首选各服务根目录的 config/application-dev.yml（也可用 .yaml，旧的 config/application-dev.properties 仍兼容），三种文件名都已加入 .gitignore，权限必须为 0600；两者都不进 Git。前端不连接 Nacos，后端 base URL 沿用 http://localhost:7100。

本机直接启动时，Spring Boot 自动读取私有引导文件中的 GITHUB_NACOS_DEV_SERVER_ADDR、GITHUB_NACOS_DEV_NAMESPACE、GITHUB_NACOS_GROUP、GITHUB_NACOS_USERNAME、GITHUB_NACOS_PASSWORD；同目录 yml 与 properties 并存时，同名属性以 properties 为准。IDE working directory 必须为当前服务仓库根；bootRun 默认使用该目录，java -jar 也从该目录执行。无需修改 application.yml 或预先 export；OS 环境变量仍可覆盖私有文件。显式启用 test/prod 时不读取 dev 文件，但仍沿用个人 dev 的 Nacos 连接变量（namespace 缺省 github-dev）。地址不带默认值：两个地址变量都没提供时启动失败，不会连到 localhost 或任何写在仓库里的地址。变量设成空串不算没提供：不报错、也不再读下一个变量，Nacos 客户端回落到 127.0.0.1:8848，所以私有文件与环境里不要留空的地址键。

当前个人 Nacos 的控制台使用 18080，Spring Cloud/SDK server-addr 使用 8848，客户端 gRPC 使用 9848；控制台 URL 不能直接作为 server-addr。命名空间 ID 为 github-dev，与显示名一致。真实地址及账号密码只填入上述本机私有文件。

只读校验：在 utils 运行 python3 ops/github-dev/scripts/verify_configuration.py。发布前读回旧配置，已有内容更新必须 CAS；发布后逐项读回，不能以命令成功代替运行验收。

## 调用时限与熔断（Java 1.6.5 起）

下面三个键放在本服务的 `rag-spring.yaml`，不配就用缺省值，单位都是毫秒；超出范围的按最近的边界取。改了要重启 rag 才生效（服务间熔断设计稿：这一轮新加或改过的超时都能在 Nacos 里改，改了重启对应服务）。

| 键 | 缺省 | 范围 | 用途 |
|---|---|---|---|
| `rag.vector.connect-timeout-millis` | 2000 | 100–10000 | 连 Qdrant 建连接最多等多久。向量化走 LiteLLM，仍是 10 秒，不受它管。 |
| `rag.vector.interactive-timeout-millis` | 7000 | 100–60000 | Qdrant 交互类操作（文档列表、切片、删除，以及图谱的全部读取）每次请求的总时限，含正文收完。上传与校验沿用原来的 15–120 秒，不受它管。 |
| `rag.engine.graph-timeout-millis` | 7000（原 10000） | 100–60000 | 调引擎的图谱请求（提交构建、查询、停用）每次的总时限。状态查询另用 `rag.engine.graph-status-timeout-millis`。 |

熔断档位与阈值不在这里，在共享的 `traffic-governance.yaml` 的 `fleet.resilience.*`（模板在 utils `ops/github-dev/nacos/DEFAULT_GROUP/`，缺这一段按 `off`）。本服务的熔断目标是 `rag-engine.retrieval`、`rag-engine.graph`、`rag-engine.parse`、`qdrant.interactive`、`qdrant.bulk`，每个目标在每个泳道各一个；要单独设阈值时写在 `fleet.resilience.targets` 下，目标名带点，键写成 `"[qdrant.interactive]"`。
