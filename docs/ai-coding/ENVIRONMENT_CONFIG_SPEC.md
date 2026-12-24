# GitHub 环境配置入口规范

个人项目与美联公司开发环境分别维护。代码只用 main（正式主干）和短功能分支，不再建 test、preprod 长期分支（见 `BRANCHING_SPEC.md`）；Git 阶段不自动切换 Spring profile 或 Nacos namespace，也不代表环境已部署。

| profile | Nacos 地址 | 命名空间（环境名） |
|---|---|---|
| dev、test、prod | `${GITHUB_NACOS_SERVER_ADDR}` | `${GITHUB_NACOS_NAMESPACE}` |

三个 profile 的连接写法相同，都不带默认值；连哪个 Nacos、哪个环境只看部署时给的变量，仓库里不写地址和环境名（现有的开发环境是 `github-dev`）。`GITHUB_NACOS_DEV_SERVER_ADDR`、`GITHUB_NACOS_DEV_NAMESPACE` 不再读，更早的 `NACOS_NAMESPACE` 同样不读。profile 只决定加载哪个 `application-<profile>.yml`，`test`、`prod` profile 名称不代表已经建立或部署对应环境；不得指向公司 dev 临时替代。公共约定以 utils 的 `docs/ai-coding/ENVIRONMENT_CONFIG_SPEC.md` 为准。

application.yml 仅保留端口、服务名、默认 APP_ENV=dev 与 GITHUB_NACOS_GROUP。application-*.yml 同时声明连接地址、namespace、config/discovery 绑定和本 profile 的 spring.config.import。真实中间件、业务开关和密钥仍在对应 Nacos；不将业务配置搬回本地 profile。

config 与 discovery 共用 custom.nacos-ip/custom.namespace。Dubbo、Nacos AI Registry 和 Prompt SDK 也必须显式引用它们；独立 SDK 的 username/password 不能假设继承 Spring Cloud 配置。Gateway 不承担业务认证。

个人环境的可提交模板、私有渲染、CAS 发布、数据库与统一 X File Storage 入口统一见同级 utils/ops/README.md。私有配置保存在 ~/.config/kellen-github/，本机 dev 引导文件首选各服务根目录的 config/application-dev.yml（也可用 .yaml，旧的 config/application-dev.properties 仍兼容），三种文件名都已加入 .gitignore，权限必须为 0600；两者都不进 Git。前端不连接 Nacos，后端 base URL 沿用 http://localhost:7100。

本机直接启动时，Spring Boot 自动读取私有引导文件中的 GITHUB_NACOS_SERVER_ADDR、GITHUB_NACOS_NAMESPACE、GITHUB_NACOS_GROUP、GITHUB_NACOS_USERNAME、GITHUB_NACOS_PASSWORD；同目录 yml 与 properties 并存时，同名属性以 properties 为准。IDE working directory 必须为当前服务仓库根；bootRun 默认使用该目录，java -jar 也从该目录执行。无需修改 application.yml 或预先 export；OS 环境变量仍可覆盖私有文件。这个私有文件只是开发机提供这五个变量的一种方式：服务器、容器与 Kubernetes 上由进程环境变量给（Kubernetes 经 values 与 Secret），显式启用 test/prod 时也不读取 dev 文件、同样由进程环境给。服务器、容器与 Kubernetes 上必须显式给 `APP_ENV=test` 或 `prod`；不给时缺省是 `dev`，那是开发机形态：网关不注册、主端口只监听 `127.0.0.1`，别的机器连不上；其余 Java 服务改用灰度服务名 `<服务名>-canary-<标签>`，按原服务名找不到，没带灰度授权的业务请求一律拒绝，Nacos 的 `local-canary.yaml` 没标就绪时也不注册；`test`、`prod` 没有这些设置，网关在 `prod` 下另外缺省关闭 Swagger UI 与 OpenAPI 文档。地址与命名空间都不带默认值：没提供时服务起不来，不会连到 localhost、任何写在仓库里的地址或别的环境。变量设成空串不算没提供：不报错，Nacos 客户端把空地址回落到 127.0.0.1:8848、把空命名空间当成 public，所以私有文件与环境里不要留空的键。

当前个人 Nacos 的控制台使用 18080，Spring Cloud/SDK server-addr 使用 8848，客户端 gRPC 使用 9848；控制台 URL 不能直接作为 server-addr。命名空间 ID 与环境名相同（开发环境是 github-dev），与显示名一致。真实地址及账号密码只放在部署方的私有输入里（本机私有文件、目标机的环境文件或集群 Secret），不进仓库。

只读校验：在 utils 运行 python3 ops/scripts/verify_configuration.py。发布前读回旧配置，已有内容更新必须 CAS；发布后逐项读回，不能以命令成功代替运行验收。

## 调用时限与熔断（Java 1.6.5 起）

下面三个键放在本服务的 `rag-spring.yaml`，不配就用缺省值，单位都是毫秒；超出范围的按最近的边界取。改了要重启 rag 才生效（服务间熔断设计稿：这一轮新加或改过的超时都能在 Nacos 里改，改了重启对应服务）。

| 键 | 缺省 | 范围 | 用途 |
|---|---|---|---|
| `rag.vector.connect-timeout-millis` | 2000 | 100–10000 | 连 Qdrant 建连接最多等多久。向量化走 LiteLLM，仍是 10 秒，不受它管。 |
| `rag.vector.interactive-timeout-millis` | 7000 | 100–60000 | Qdrant 交互类操作（文档列表、切片、删除，以及图谱的全部读取）每次请求的总时限，含正文收完。上传与校验沿用原来的 15–120 秒，不受它管。 |
| `rag.engine.graph-timeout-millis` | 7000（原 10000） | 100–60000 | 调引擎的图谱请求（提交构建、查询、停用）每次的总时限。状态查询另用 `rag.engine.graph-status-timeout-millis`。 |

熔断档位与阈值不在这里，在共享的 `traffic-governance.yaml` 的 `fleet.resilience.*`（模板在 utils `ops/nacos/DEFAULT_GROUP/`，缺这一段按 `off`）。本服务的熔断目标是 `rag-engine.retrieval`、`rag-engine.graph`、`rag-engine.parse`、`qdrant.interactive`、`qdrant.bulk`，每个目标在每个泳道各一个；要单独设阈值时写在 `fleet.resilience.targets` 下，目标名带点，键写成 `"[qdrant.interactive]"`。
