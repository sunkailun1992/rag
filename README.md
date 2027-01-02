# RAG 知识检索服务说明

`rag` 是 RAG 知识检索服务后端微服务。

当前 Java 版本为 `1.8.4`，Engine 为 `0.5.5`（大的响应压缩后再传，`0.5.4` 起同一个镜像能部署到任意环境，`0.5.2` 起运行中失去图谱租约也在进程内自己恢复；`0.5.1` 起图谱启动失败后进程内退避重试，`0.5.0` 起由 Envoy 边车终止 mTLS，见 `engine/README.md` 的“mTLS 部署”）。Java `1.6.5` 接入服务间熔断与限时（`com:utils` 升到 `2.5.0`，带 fleet-resilience `1.0.0`）：调检索引擎按操作分三个熔断目标 `rag-engine.retrieval`、`rag-engine.graph`（`/v1/graphs/`）、`rag-engine.parse`（`/v1/parses`），调 Qdrant 分两个：`qdrant.interactive`（文档列表、切片、删除，以及图谱的全部读取）和 `qdrant.bulk`（上传与校验，一次可占几十秒，不拿来当试探），按“目标 + 泳道”（灰度标签，没有就是 `stable`）各算各的，一个打开不影响别的。只有没等到响应头（连不上、超时、断开）和对方回 429、502、503、504 记失败；对方答了别的状态码、取不到引擎令牌、本地被拒和调用方被中断都不计；向量化走 LiteLLM，不加熔断。打开时请求不发出，抛现有的外部服务异常：稳定流量的检索照旧返回“暂时不可用”的空结果，灰度检索照旧报 `RAG_CANARY_ENGINE_UNAVAILABLE`。时限管到正文收完（JDK 客户端的请求超时只管到响应头）：Qdrant 交互类每次 7 秒（原 15–60 秒），建连接 2 秒（原 10 秒）；上传与校验沿用 15–120 秒；图谱请求缺省 7 秒（原 10 秒）；向量化仍是建连接 10 秒、每次 90 秒。数据库连接池借连接最多等 1 秒（原 3 秒）。新键见 `docs/ai-coding/ENVIRONMENT_CONFIG_SPEC.md`；熔断档位与阈值在共享的 `traffic-governance.yaml` 的 `fleet.resilience.*`，缺这一段按 `off`。`com:fleet-identity` 随 utils 升到 `1.2.0`，测试夹具 `com:fleet-test-support` 升到 `1.1.0`；CI 固定到 utils 发布提交 3096526。回滚：熔断误伤时先把 `fleet.resilience.mode` 切回 `observe` 或 `off`（Nacos 推送即生效）；时限太短就在 `rag-spring.yaml` 调大对应的键，再重启 rag（这一轮新加或改过的时限都是改后重启生效）；代码要退时先切 `mode`，再退回 `1.6.4`（utils 2.4.0），没有数据库变更。Java `1.6.4` 将 `com:utils` 升到 `2.4.0`（S3 兼容存储改用 AWS SDK v2、删除 MinIO，本服务不用对象存储）、`com:fleet-identity` 升到 `1.1.1`（只改测试夹具）：两边的生产代码、接口与配置不变。Java 的迁移测试移到 `src/integrationTest`，由 CI 起临时 PostgreSQL 18 容器；引擎连真实 Qdrant、Neo4j 的三份测试由 CI 作业起临时容器运行；两处都核对实际执行数，有跳过就失败，不再需要 NAS 上的测试库和 `FLEET_PG_TEST` 开头的环境变量。回滚：退回 `1.6.3`（utils 2.3.0、fleet-identity 1.1.0），没有数据库变更。Java `1.6.3` 将 `com:utils` 升到 `2.3.0`、`com:fleet-identity` 升到 `1.1.0`（测试夹具），Spring Boot 升到 `4.1.3`、Spring Cloud 升到 `2025.1.5`（4.0.x 的免费支持 2026-12-31 结束）：本服务代码与 Engine 不变。fleet-identity 1.1.0 只为发布 POM 换基线，class 与 1.0.3 相同。回滚：退回 `1.6.2`（Boot 4.0.9、utils 2.2.6）。Java `1.6.2` 将 `com:utils` 升到 `2.2.6`（服务身份第三期终审修复）：本服务代码不变。取不到事务令牌的公钥集合时，验证报暂不可用（strict 回 503），不再记成令牌无效；沿用入站事务令牌、请求又没带租户头时，按令牌里的租户取业务上下文。回滚：退回 `1.6.1`。Java `1.6.1` 将 `com:utils` 升到 `2.2.5`（服务身份第三期：用户上下文令牌）：本服务代码不变。检索用的租户只取租户上下文（策略表把检索接口标了 `user-context: required` 时，就是提供方过滤器核过事务令牌后写入的令牌租户），按它发给检索引擎（`X-Tenant-Id`），也只收这个租户的命中；检索请求里没有租户字段。新增守护测试 `RagRetrievalTenantSourceTest` 固定这一点（经 RPC 入口、真实检索服务与引擎客户端，引擎是本机回环替身）。CI 固定到 utils 发布提交 a1acfe7。此前 Java `1.6.0` 将 `com:utils` 升到 `2.2.2`（服务身份第二期：内部 HTTP mTLS）：内部 HTTP 的安全模式不是 off 时，调检索引擎改走 mTLS——出示 rag 的证书、按 `spiffe://<信任域>/rag-engine` 核对引擎（引擎由 Envoy 边车终止 TLS），身份不符时请求不发出并记 `fleet.http.identity.decisions{side=client, reason=server_mismatch}`；`rag.engine.base-url`（`GITHUB_RAG_ENGINE_URL`）必须是 `https://`，否则启动失败。off 时行为不变。 此前 Java `1.5.3` 将 `com:utils` 升到 `2.1.7`：收掉服务身份第一期推迟的 7 条小问题：建流时连接未就绪（取不到连接、握手没在本次调用剩余时间内完成、握手途中断开）不再算身份拒绝，标“未发出”交给统一重试；injvm 调用按本地放行，引用不是 Triple 协议族（tri、grpc）的远程协议两种模式都拒绝，没写协议的引用限定为 tri,grpc；身份文件换证书刷盘，启动时私钥与证书不配对用 AppRole 重新取证；运行中改用 AppRole 时先核对信任包指纹；换证书刷新连接时保住并发的断线重连。本服务代码不变。Java `1.5.2` 将 `com:utils` 升到 `2.1.6`：修 2.1.5 的回归：2.1.5 的身份过滤器守卫把 Dubbo 自己在内部模块导出的 `MetadataService`、`MetadataServiceV2`（Dubbo 固定 `filter=-default`）也拦下了，提供方不导出元数据服务，消费方本地元数据缓存未命中时找不到服务；2.1.6 起守卫只放过内部模块里这两个接口，业务模块里的同名接口与 Dubbo 其他内部服务照常核对。本服务代码不变。Java `1.5.1` 将 `com:utils` 升到 `2.1.5`：收掉服务身份第一期补审的问题：启动模式不是 `off` 时，服务或引用最终的 filter 配置去掉了身份过滤器就启动失败；不经过滤器链的调用只认 Dubbo 取元数据的 `MetadataService`、`MetadataServiceV2`，其余按“没有期望”拒绝；推送的安全策略按 SPIFFE ID 校验，写错不再中断配置刷新，启动时策略不合法直接启动失败；续期遇到虚拟机错误先记 ERROR，OpenBao 客户端的 HTTP 调试日志会带出凭据时记 WARN。本服务代码不变。Java `1.5.0` 将 `com:utils` 升到 `2.1.4`：修 2.1.3 在 `permissive`、`strict` 下拒掉 Dubbo 自己取提供方元数据的调用：元数据引用不带过滤器链，建流时线程上没有期望，2.1.3 按“没有期望”拒绝；2.1.4 起按这次调用自带的接口名用同一规则求期望（框架接口接受信任域内任意身份）。本服务代码不变。版本按 VERSIONING_SPEC 的逢 9 进位从 `1.4.9` 升到 `1.5.0`，不是新的发布线。Java `1.4.9` 将 `com:utils` 升到 `2.1.3`：加服务身份与 Dubbo mTLS（设计第一期），缺省 `off`、行为与 2.1.2 相同。Nacos 分组 `FLEET_SECURITY` 的策略改成 `permissive` 或 `strict` 并重启后，本服务用 OpenBao 签发的证书（`spiffe://github-dev/rag`，24 小时，到期前自动续期）与其他服务做双向 TLS，提供方按策略里的调用方名单放行；私有目录、OpenBao 地址、信任包指纹三个值走 OS 环境变量（`FLEET_SECURITY_IDENTITY_DIRECTORY`、`FLEET_SECURITY_IDENTITY_OPENBAO_URI`、`FLEET_SECURITY_IDENTITY_BUNDLE_SHA256`，见 kellen-workspace `docs/service-environment.md`）。本服务代码不变。Java `1.4.8` 将 `com:utils` 升到 `2.1.2`：关掉 Dubbo 自带的 Spring Security 认证传递，调用方的认证对象与访问令牌不再随 Dubbo 调用出服务；灰度授权在认证之前写入，认证阶段取业务上下文的 Dubbo 调用按灰度路由，本机经网关的请求不再因选不到提供方返回 503；业务上下文缓存按灰度和稳定分开（Redis 键加路由段），灰度核验没通过的请求不经过缓存。本服务代码不变。Java `1.4.7` 将 `com:utils` 升到 `2.1.1`：全部同步 Dubbo 调用改由调用端统一重试——请求没发出（连接待重连、提供方暂被移出可用列表）时在这次调用的超时内退避重试；提供方声明了幂等的方法，请求发出后的连接类失败也重试，最多 3 次并受重试预算约束；超时与业务异常不重试，2.1.0 的业务上下文查询重试随之去掉。同时把 `RagRetrievalRpcService.retrieve` 声明为幂等：它只向检索引擎查询、不写数据，测试锁定声明与方法名。Java `1.4.6` 将 `com:utils` 升到 `2.1.0`（修 C0110）：资源服务器经 Dubbo 向 user 取业务上下文时，请求还没到 user 的失败（Triple 连接断开待重连的 UNAVAILABLE、没有可用提供方）按指数退避加抖动重试，不再第一次就回 503；接口、配置与 Dubbo 引用不变。Java `1.4.5` 跟随 `com:utils` `2.0.9` 的排序字段改名（实体基类 `sorting` 改名 `sort`）：本服务库里没有业务表带这一列，不需要迁移；依赖升到 `2.0.9`，表结构测试的基础列清单与编码规范、示例同步改名。以上四版 Engine 不变。Java `1.4.4` 将 `com:utils` 升到 `2.0.8`（第 5 阶段推迟的小问题）：令牌有效但 user 里没有该用户时由 401 改 403「账号未开通」，网关 BFF 不再反复重新登录；资源服务器核对令牌的 `user_id` 属于它的 `sub`（OIDC Core §5.7），不一致回 403；`iat` 必须有且不能晚于当前时间 60 秒以上；没有业务上下文提供方时启动失败。随机端口的 HTTP 测试绑 `127.0.0.1`：绑通配地址时本机别的进程显式绑同号的回环端口会抢走测试连接（第 5 阶段偶发的连接被重置），新增复现用例。Java `1.4.3` 将 `com:utils` 升到 `2.0.6`：服务没配受众时只收受众含 `github-api` 的令牌（落实“受众默认 github-api”，漏配不再变成不校验受众）；本服务的 Nacos 配置照旧显式写受众，行为不变。Java `1.4.2` 去掉 dev、test、prod 三套配置里 Nacos 账号与口令的默认值（原为 `nacos`，即 Nacos 管理员账号）：`custom.nacos-username`、`custom.nacos-password` 只引用 `GITHUB_NACOS_USERNAME`、`GITHUB_NACOS_PASSWORD`，缺值时启动即失败，不再静默以管理员登录（CWE-1392 默认凭据）；值由私有环境提供（IDEA 的 env 文件、Jar 的 application.properties 或容器同名环境变量）。Java `1.4.1` 将公共依赖从 `com:utils:2.0.2` 升到 `2.0.5`，修复业务上下文的 Dubbo 引用：此前 utils 把引用写成资源服务器自动配置里的嵌套配置，本服务主类在 `com.kellen` 包、默认组件扫描覆盖 utils，嵌套配置被提前当作普通配置处理，早于 `@EnableDubbo` 登记引用注解处理器，引用建不出来，所有用户令牌都按“用户不存在”返回 401（2.0.4 改为单独的自动配置，只由 imports 文件加载）；引用与本服务其他 Dubbo 引用一样在启动时不初始化（2.0.5，`init = false`），第一次需要业务上下文的请求才初始化并连接。另带上 2.0.3 的受保护资源元数据（`authorization_servers` 声明为 Keycloak 签发方）；完整上下文测试不配注册中心，2.0.5 起照常启动。Java 其余代码与 Engine 不变。Java `1.4.0`／Engine `0.4.0` 改用 Keycloak 统一身份：rag 调引擎改用 `github-rag` 客户端凭证令牌（`com:utils:2.0.2` 的 `FleetOAuth2Clients.bearerToken`，取不到令牌即拒绝、不调引擎），删除共享密钥 `rag.engine.api-key`；引擎只收 Keycloak 签的 RS256 令牌，按签发方、受众 `github-rag-engine` 与 `azp` 校验，Prometheus 抓引擎指标改用 OAuth2 客户端凭证（`github-prometheus`）；rag 自身的入站认证随 utils 2.0 改为 Keycloak 资源服务器，`security-jwt` 导入已删，细节见 `engine/README.md`。Java `1.3.4`／Engine `0.3.5` 防止长时间空闲后首个检索冷读机械盘：新建 Qdrant 集合的 payload 改为内存档（`on_disk_payload=false`），Engine 定期只读保温 payload 与向量索引，细节见 `engine/README.md`。Engine `0.3.4` 修正预热覆盖面：Neo4j 计划缓存也按 tenant、kb 字符串长度分档，预热改为三维档位组合各执行一次，真实知识库（如 general）的计划不再在请求里现场编译，细节见 `engine/README.md`。Engine `0.3.3` 修复图谱数据变化后首次图扩展超时降级：两条图检索查询带 `CYPHER replan=skip`，预热由 EXPLAIN 改为占位参数实际执行，编译不再落在0.4秒局部预算内；后台每次 Neo4j 往返加客户端上限，心跳不再卡在无回应连接上静默失租，超时在租约内换连接重试，细节见 `engine/README.md`。Engine `0.3.2` 把图 worker 空闲领取间隔由0.5秒改为可配置、默认5秒，本进程提交的新任务立即唤醒领取，减少 NAS 机械盘上的持续 Neo4j 小写入，细节见 `engine/README.md`。Engine `0.3.1` 修复 NAS 上图扩展持续超时降级：Engine 在请求外预编译图扩展查询计划，邻居扩展按名称截取候选后结果不变、执行耗时约降为三分之一，0.4秒局部／3秒整体预算不变，细节见 `engine/README.md`；源码与离线测试不表示已部署，NAS 镜像切换与图检索开关恢复另行取证。Engine `0.3.0` 修复图 worker 已失活但健康检查仍成功的缺口：图谱开启时，只有启动成功且 heartbeat/pump 两任务仍运行才健康；失租保持 fail-stop，健康与图谱入站返回503，不自动重拿租约（`0.5.2` 起改为自己恢复）。源码与离线测试不表示已部署或恢复实际 worker。

Java `1.8.4` 跟 `com:utils:2.7.2`：响应已经开始输出以后才出错的，不再当成处理完了：由 utils 自动装上的 `CommittedResponseExceptionResolver` 断开连接、记一条错误，调用方会报错，看得出没收全；对方自己断开的只记 DEBUG。还没开始输出的不变。本服务代码、接口与配置不变，没有数据库变更；新旧版本能混着跑。Engine 不变。回滚：退回 `1.8.3`。

Java `1.8.3`／Engine `0.5.5` 图谱页的数据压缩后再传，并把 Dubbo 升到 3.3.8（`com:utils` 升到 `2.7.1`）。整页图谱近 2 MB，前后两遍来源快照各几百 KB，以前都不压缩，打开一次 6.4 秒里大半在传数据（2026-12-30 实测）。现在调引擎、从 Qdrant 翻页时说明收得下 gzip，收到压缩过的就解开。大小上限管的是解开以后：引擎仍是 `rag.engine.max-response-bytes`，Qdrant 与向量化以前没有上限，现在是 32 MiB，带向量的翻页一页从 256 条改成 64 条，免得长文档撞上它；解不开、不完整、超限都按连接失败处理。Java 和引擎哪边先升都行，有一边没升，图谱那一份就照旧不压。Dubbo 升级改了什么见 utils 的 README。没有新配置键，没有数据库变更。回滚：退回 `1.8.2` 与 `0.5.4`，不分先后。

Java `1.8.2` 修正两处会悄悄丢内容的地方。一、一张工作表超过 1 万行或 100 列的部分、只有一列的表格、表头上面的说明、下面没有记录的表头行，以及 Word 里套在格子里的表格，以前不导入也不提示；现在照样收下，超出上限的整份不收并说明原因。二、没填编码时，以前只用标题里的字母、数字当编码，标题不同也可能一样，后传的会把先传的换下来；现在后面带上标题摘要，标题不同编码就不同，以前生成编码、还启用着的文档沿用旧编码。以前漏掉的内容，重传同一份文件补不回来（还启用着就直接沿用），要先停用那份文档再传，想接着原来的版本就填上它的编码。没有数据库变更，要退就退回 `1.8.1`；退回后给 `1.8.2` 期间没填编码传的文档传新版本，要填上页面显示的编码，不然两版会同时启用。

Java `1.8.1`／Engine `0.5.3` 上传改成后台处理。此前解析、向量化、写库和提交图谱都在上传那一个请求里做：模型网关一限流整份就作废，也不留进度；行数多了还会超过网关 590 秒的等待。现在 `POST /api/rag/documents` 校验并存下文件就返回 202 和一条任务，其余由本服务的后台线程接着做，限流、断网、重启之后从断点继续。

- 任务存在新表 `rag_ingestion_task`（迁移 V3）。一个实例一次处理一份文档，每 10 片记一次进度，每 30 秒续一次 2 分钟的租约；实例停了，别的实例等租约到期后接手。文件原文处理完就清空，失败的留 7 天供重试。
- 限流（429）按对方给的 `Retry-After` 等，夹在 1 到 120 秒之间；没给就从 4 秒翻倍到 60 秒，连续 30 分钟没有一次成功才算失败。连不上、408 和 500、502、503、504 从 2 秒翻倍到 60 秒，连续 6 次才放弃。文件本身的问题和别的状态码立即失败，原因写在任务上。
- 文档启用后就能检索，图谱由后台接着提交并跟到有结果。暂时性的失败隔 30 秒到 10 分钟自动重来，最多 24 小时。个别切片抽不出合格的关系就跳过，任务和构建状态里写明跳过了哪几行；跳过的超过 1%（至少容许 3 片）才算失败。
- 文档列表每份文档只取第一片，不再连正文下载全部切片。图谱页的查询单独给 6 秒，引擎启动后和数据库断开过之后先把它预热一遍。
- 没有新的 Java 配置键，一直没用到的 `rag.vector.vector-batch-size` 删掉了。引擎新增 `RAG_ENGINE_GRAPH_PAGE_TIMEOUT_SECONDS`，`RAG_ENGINE_GRAPH_EXTRACTION_WORKERS` 的上限放到 16。
- 上传接口的返回结构变了，管理后台要一起换成 `1.2.9`。回滚：三处一起退回（Java `1.8.0`、Engine `0.5.2`、管理后台 `1.2.8`）。新表留着没有影响，不要手工删；旧版不认没处理完的任务，要重新上传，留下的暂存切片检索不到，用原来的标题重传同一份文件时会被覆盖。

Java `1.8.0` 只有一份环境配置，按名单和比例走灰度（维护者 2026-12-26 定；`com:utils` 升到 `2.7.0`）：引导配置只剩 `application.yml` 与 `application-prod.yml`，缺省 profile 就是 `prod`；`application-dev.yml`、`application-test.yml` 删除，再写 `APP_ENV=dev` 或 `test` 会启动失败。连的还是原来 dev 那一套环境，四项缺省值与覆盖用的变量不变；私有引导文件 `config/application-dev.yml` 不再需要，移走。不给 `APP_ENV` 起的是正常实例，灰度实例用 `APP_ENV=prod,canary`；谁走灰度由 Nacos `canary.yaml` 决定，改了不用重启。开发机专用的那一套本机灰度（Nacos `local-canary.yaml`）去掉。检索不可用时报错还是降级，看本实例是不是灰度实例，不再看请求带没带灰度标记；调引擎和 Qdrant 的熔断不再按灰度标签分开（它们没有灰度实例）。Python Engine 不变。上线前先发布 Nacos 的 `canary.yaml` 与 `traffic-governance.yaml`。回滚：退回 `1.7.2`，移走的私有引导文件放回去；没有数据库变更。

Java `1.7.2` 跟 `com:utils:2.6.1`（`fleet-identity` 1.3.1）：1.3.0 取证书续期抖动用的随机算法在 `jdk.random` 模块里，只带 JRE 的镜像没有这个模块，服务在容器里一启动就失败；1.3.1 改用 `java.util.Random`。开发机跑完整 JDK，行为不变。镜像由 utils 的可复用流水线构建，见“服务镜像”一节。Python Engine 不变。生产代码与接口不变，不需要改私有文件，也不需要为这一版重启。回滚：退回 `1.7.1`（它做成的 JRE 镜像起不来），没有数据库变更。

Java `1.7.1` Nacos 连接信息写回引导配置（维护者 2026-12-25 定）：dev、test、prod 三个 profile 的 `custom.nacos-ip`、`custom.namespace`、`custom.nacos-username`、`custom.nacos-password` 改成 `${变量:缺省值}`，拉下代码、选好 profile 就能连上，不再靠开发机上的私有文件。每个 profile 只连自己的环境：dev 连 `github-dev`、test 连 `github-test`、prod 连 `github-prod`，账号是该环境的应用账号 `<环境名>-app`；dev 与 test 带口令缺省值，生产环境还没有建、prod 的口令仍由部署给。同名变量 `GITHUB_NACOS_SERVER_ADDR`、`GITHUB_NACOS_NAMESPACE`、`GITHUB_NACOS_USERNAME`、`GITHUB_NACOS_PASSWORD` 照旧可以覆盖（OS 环境变量优先于私有引导文件，私有引导文件优先于缺省值），服务器、容器与 Kubernetes 的部署方式不变。本仓库公开，写进来的地址与口令随之公开，靠的是这台 Nacos 只在内网可达；换地址或口令时 9 个服务一起改，utils 的配置校验会点名漏改的服务。Python Engine 不变。生产代码与接口不变，不需要改私有文件，也不需要为这一版重启。回滚：退回 `1.7.0`（utils 的配置校验脚本只认新写法，各仓库与 utils 一起退），没有数据库变更。

Java `1.7.0` 环境由部署时给：三个 profile 的 Nacos 地址只读 `GITHUB_NACOS_SERVER_ADDR`，命名空间（也就是环境名）只读 `GITHUB_NACOS_NAMESPACE`，都不带默认值，仓库里不再写环境名；`GITHUB_NACOS_DEV_SERVER_ADDR`、`GITHUB_NACOS_DEV_NAMESPACE` 不再读，升级前先把私有引导文件或进程环境里的键名改过来、补上命名空间。同一份制品靠这组变量部署到任意环境：开发机用私有引导文件，服务器与容器用进程环境变量，Kubernetes 用 values 与 Secret。`com:utils` 升到 `2.6.0`（`com:fleet-identity` `1.3.0`：可以用 Kubernetes 服务账号令牌向 OpenBao 取证；策略文件可放行没有证书的存活、就绪探针，缺省关），同一版起 Nacos 里的地址与端口只写在共享地址表 `reuse-configuration.yaml` 一份里，换服务器只改它，生产代码与接口不变；Python Engine 不变。回滚：退回 `1.6.6`（utils `2.5.0`）并把键名改回去（utils 的配置校验脚本只认新键名，各仓库与 utils 一起退），没有数据库变更。

Java `1.6.6` 去掉 dev、test、prod 三套配置里 Nacos 地址的默认值（原为开发环境 Nacos 的私网地址，公开仓库不该带）：`custom.nacos-ip` 先读 `GITHUB_NACOS_DEV_SERVER_ADDR`、再读 `GITHUB_NACOS_SERVER_ADDR`，两者都缺时启动即失败（Nacos 配置解析报 `illegal URI: http://${GITHUB_NACOS_SERVER_ADDR}/…`），不再静默连到写在仓库里的地址；值由私有引导文件 `config/application-dev.*`、托管启动的 application.properties 或同名环境变量提供。生产代码与接口不变。回滚：退回 `1.6.5`（熔断限流那一版，仍带默认地址）。

三个 profile 不再导入只提供 Google 凭据与模型名的 `ai-model-secrets.yaml`：Java RAG 使用 `rag.vector.*`，不创建 Google 模型。移除无关导入不改变 embedding 模型、维度、Engine 环境变量或其它 Nacos 导入；已运行进程须受控重启新制品后再核对，源码变更不代表旧进程已卸载凭据。

Java `1.2.5` / Engine `0.2.9` 增加显式 rerank 端点与 DashScope/Cohere wire 选择，可对接 LiteLLM 的完整 `/v1/rerank`；未配置新参数时保留旧路径派生。Java/Python 均严格拒绝缺失或冲突的 embedding 索引及非法向量，整份摄取不返回部分批次。物理模型、1024维默认、缓存/提取/图谱规则保持；接入参数和真实切流边界见[Engine配置](engine/README.md#启动)，源码测试不表示NAS已切换。

当前项目从现有 Java 微服务工程骨架（`report`）复制迁移而来，**不包含任何 report 业务代码**，也不包含 `user` 服务的用户、租户、角色、权限资源等业务类。当前已实现 XLSX / DOCX 结构化摄取、embedding、Qdrant 向量存储与检索、rerank 重排、文档幂等/版本、向量读回校验，以及可视化知识图谱投影；MCP 工具和 AI Registry 注册仍属后续阶段。

个人仓库仅保留 `main` 长期分支；实施中的短功能分支交付后清理，不再创建 `test/preprod`。Git 分支不改变运行 profile 或个人 `github-dev` 命名空间。

## 服务镜像

`ci.yml` 的 `Service Image` 任务调用 utils 的可复用工作流 `service-image.yml`，把 Java 服务构建成镜像，并核对镜像配置、证书能不能并入信任库、应用取不到 Nacos 配置时会不会明确失败。推送到 `main` 才发布到 GHCR（`linux/amd64` 与 `linux/arm64`，带物料清单与签名的来源证明），拉取请求和手动触发不发布。标签、按摘要引用和核对签名的办法见 utils 的 `ops/image/README.md`。

同一个镜像可以部署到任意环境，也能当灰度实例跑（部署时给 `APP_ENV=prod,canary`）。引导配置随 jar 进了镜像，所以镜像里带着连 Nacos 的缺省值，其中有应用账号的口令。部署不靠这些缺省值，`APP_ENV`、`GITHUB_NACOS_*` 等变量都在部署时给：服务器上用 utils 的 `ops/compose/services`，Kubernetes 用 utils 的 `ops/k8s/fleet`。

Python 引擎与 OCR 是另外两个镜像（`rag-engine`、`rag-ocr`），定义在 `engine/`，由同一份 `ci.yml` 的 `Build, verify, and publish NAS image` 任务构建，同样只在推送到 `main` 时发布。

## Python 引擎演进

本批 Java 版本为 `1.1.7`，同仓独立的 [`engine/`](engine/README.md) 负责解析、检索与可选的语义图谱构建。Java 继续负责权限、租户、文档版本、幂等、Qdrant 写入和图谱来源终检；现有 HTTP 和 Dubbo 契约保持。

- 开启 `rag.engine.parse-enabled` 后支持 PDF、PNG、JPG/JPEG。文字 PDF 由 pypdf + LlamaIndex 解析，扫描件/图片需另配 PaddleOCR 服务；缺少 OCR 时明确报错。
- 检索统一调用 Python Engine，失败直接返回现有 RPC 降级结果；旧 Java 查询/重排与迁移开关已移除。Python 可启用 LlamaIndex dense + TF-IDF sparse + RRF 混合召回，须先准备 `lexical-v1` schema、完整回填并启用 Java 双写；运行时逐范围检查索引完整性。
- Java 确保集合时同时创建 `sparse_model` 的 keyword payload 索引，供逐范围稀疏完整性检查过滤使用。已有集合需显式补建这一派生索引；无需重新上传文档、写入原文或向量、重新抽取图谱，检索过滤与三秒总预算保持。`1.8.1` 起另建 `chunk_index` 的 integer 索引，文档列表靠它只取每份文档的第一片；已有集合在下一次上传时补建，补建前列表照常能用。
- PDF/OCR 保存页码、区块、坐标与全部重复来源 metadata。解析有大小、页数、并发、CPU/内存和总时间限制；不支持任意 URL/文件路径输入。
- [`evaluation/`](evaluation/README.md) 提供 60 题合成基准、28 篇通用技术语料和 Recall/MRR/nDCG/延迟评估器，不能代替真实样本质量验收。
- Nacos 唯一模板仍在 `../utils/ops/nacos/DEFAULT_GROUP/rag-spring.yaml`；仅 PDF/图片解析的 `rag.engine.parse-enabled` 开关保留且默认关闭；检索和图谱固定使用 Engine/Neo4j，部署前必须配置并验证引擎地址与服务密钥。Java 引擎密钥与 Python 环境变量需一致，不能放在前端或公开 Git；回滚须恢复匹配的制品和配置。

完整范围、验收与回滚见 [改版手册](docs/rag-engine-upgrade.md)，Python 环境、接口契约与部署见 [引擎文档](engine/README.md)。轻量引擎与 OCR 模型分别部署；NAS 示例限制引擎 1.5 GiB，不包含 OCR 权重。

## LlamaIndex 与 Neo4j 知识图谱

原有 `/api/rag/graphs` 接口通过 Java 门面读取 Neo4j 派生索引。Python 使用 LlamaIndex PropertyGraph 及官方 Neo4j 适配器，Qwen 只用于实体关系抽取；Qdrant 的原文、dense/sparse schema 与嵌入维度保持独立。旧 MySQL 文档结构投影与迁移开关已移除。

构建为异步任务：同步接口返回 `buildId/status`，状态接口 `GET /api/rag/graphs/builds/{id}?knowledgeBase=...` 区分排队、运行、完成和失败。上传返回 202 只表示文件收下了，任务的 `searchable` 为真才表示向量写入、校验并启用完成；图谱抽取失败不会撤销活动向量，暂时性的失败由后台自动重来，其余的可在文档页重试任务，或在图谱页重新构建。新图在完整构建和来源重检后才发布，失败时保留之前可用的图。

图谱同步可在 `POST /api/rag/graphs/sync` 携带 `X-Graph-Submission-Key`（16–128位字母、数字、下划线或连字符）。同一调用意图重试复用键；明确再次重建使用新键。键按可信租户与知识库隔离，原任务及执行输入摘要在同一 Neo4j 事务中绑定；相同键的不同输入返回 HTTP 409，终态重放不新增任务、不重新调用模型。`GET /api/rag/graphs/submissions/{key}?knowledgeBase=...` 只读查回原任务，未找到返回 `data=null`，保持 `rag:graph:view/manage` 权限与服务端租户边界。未携带键的旧客户端保持原有显式提交行为。

Engine未知提交返回404；Java门面把该只读查询的404映射为200空data（按全局序列化设置也可能省略data字段），供页面区分“未找到”与请求失败。非法提交键返回受控400，不回显原键；权限检查仍先于参数处理。空结果不允许页面自动POST，来源快照改变时原键重发会明确409，应保留原键查回原任务。

相同活动文档版本的重复上传复用稳定图谱提交身份。引擎对用过的键只回放旧结果，所以上次构建失败或被取消时，后台（Java `1.8.1` 起）在原键后面加序号换一个新键重来，不用再到知识图谱页手工重建。提交异常后不能把“没拿到buildId”当作“未创建”；先按键查回。图谱提交协议要求 Java `1.2.4`、Engine `0.2.7` 起与后台配套发布，不能只升级发送新字段的消费者。此前 Engine `0.2.8` 补充安全后台诊断 OTLP 导出，Java API 不变；见 [引擎日志合同](engine/README.md#指标链路与安全运行事件028)。当前未创建业务Cron或Conductor工作流。

批量抽取对每个切片执行完整出处校验。局部引用纠正不适用时，在单片最多三次内容机会内重新抽取完整候选（限流和网络问题的重发不占机会）；不会把模型拼接出的名称当作原文。三次都不合格的切片跳过，只跳过这一片的实体和关系，原文照常能检索，跳过了哪几片如实列出；跳过数超过 `max(3, 总片数 // 100)` 或全部不合格时整次失败，不以空图假装成功。具体错误、验收及部署边界见 [批量抽取修复说明](docs/graph-batch-grounding-repair.md)。

语义实体类型为 `ENTITY`，关系为 `RELATED_TO`，实际谓词显示在 `label`。节点及关系分别提供多文档证据，包含文档版本、切片指纹、来源定位和受控摘录；同名实体的跨来源展示仅在当前租户和知识库范围内聚合。实体关系是模型抽取结果，应结合原文核实，不能替代原始文档。前端不连接 Neo4j，也不传租户或模型凭据。

Java 每次提供当前活动来源快照，并对引擎返回的证据逐条复核。构建 staging generation、删除屏障和 revision 比较阻止迟到任务复活旧来源。完整协议、限制与回滚见 [图谱设计](docs/neo4j-graph-design.md) 和 [实施与验收计划](docs/neo4j-graph-plan.md)。

NAS 示例的宿主端口默认 `18091`（`RAG_ENGINE_HOST_PORT`），避开 Seata 已使用的 `8091`；引擎容器内部仍为 `8091`。个人 Nacos 的 `rag.engine.base-url` 需与宿主端口一致，OCR 仍通过容器内网 `rag-ocr:8092` 访问。具体配置见 [NAS 双容器部署](engine/README.md#nas-双容器部署)。

本机验证（无 Nacos、无真实模型调用）：

```sh
./gradlew test bootJar
(cd engine && uv sync --frozen && uv run --frozen pytest -q)
python3 -m unittest discover -s evaluation/tests -q
python3 scripts/verify-rag-engine.py
```

## 启动入口

主应用类为 `com.kellen.RagApplication`，IDE 可直接运行该类。Gradle `bootRun` 与可执行 JAR 的入口由 `springBoot.mainClass` 统一指定；仍使用 `./gradlew bootRun` 或 `java -jar build/libs/rag.jar`，工作目录保持为当前服务仓库根目录。

## 本地启动

缺省 profile 是 `prod`，直接启动就行：`application-prod.yml` 里写着连 Nacos 的地址、命名空间、账号与口令缺省值，连的是现在唯一的一套环境 `github-dev`。IDE 的 working directory、`./gradlew bootRun` 和 `java -jar build/libs/rag.jar` 的当前目录都用本仓库根目录。

要连别处时用进程环境变量 `GITHUB_NACOS_SERVER_ADDR`、`GITHUB_NACOS_NAMESPACE`、`GITHUB_NACOS_GROUP`、`GITHUB_NACOS_USERNAME`、`GITHUB_NACOS_PASSWORD` 覆盖缺省值，本机、服务器、容器与 Kubernetes 都一样，不再建私有的 `config/application-*.yml`。变量设成空串不算没提供，不报错、也不用缺省值，Nacos 客户端把空地址回落到 `127.0.0.1:8848`、把空命名空间当成 public，所以不要留空的键。控制台使用 `18080`，客户端/SDK 使用 `8848`，SDK gRPC 连接使用 `9848`，不能把控制台端口当客户端地址。

灰度实例用 `APP_ENV=prod,canary` 启动：注册名变成 `rag-canary-<标签>`，没带有效灰度凭据的请求一律拒绝。谁走灰度由 Nacos `canary.yaml` 的名单与比例决定，怎么开关、代码要守什么见 utils 的 `docs/ai-coding/CANARY_SPEC.md`。

除了引导配置里这一组 Nacos 连接（本仓库公开，靠这台 Nacos 只在内网可达），别的凭据只放在部署方的私有输入里（本机私有文件、目标机的环境文件或集群 Secret）。完整约定见 `docs/ai-coding/ENVIRONMENT_CONFIG_SPEC.md`。

## 技术基线

- Java 21
- Spring Boot 4.1.3
- Spring Cloud 2025.1.5
- Spring Cloud Alibaba 2025.1.0.0
- Nacos Client 3.3.0
- Seata Client 2.6.0
- MyBatis-Plus
- Qdrant REST 向量库
- 千问 `text-embedding-v4`（默认 1024 维）与 `qwen3-rerank`
- 公共能力依赖 `com:utils`（版本以 `build.gradle` 为准），跨服务契约固定 `com:rpc-api:2.0.0`（先完成 Maven Local 消费验证，再发布远端私有 Maven 制品）
- 个人与公司共用私有 Maven 地址，utils 分别使用 `com` 与 `com.kellen` group 隔离；Java 包名保持 `com.kellen.*`。
- 测试框架统一使用 JUnit 5

## 服务职责

`rag` 定位为 fleet / AI 中台的「知识检索」能力提供方。当前 `ai` 可通过 Dubbo RPC 调用 `rag` 获取检索上下文；后续如需被智能体动态发现，再以 **MCP 工具 + Nacos AI Registry** 形式暴露给 `ai-agent` 等调用方。

- **检索**：输入查询 → embedding → Qdrant 向量检索 → 返回带出处的上下文片段（不替调用方叫模型、不下结论）。
- **摄取**：当前默认接收 XLSX 和 DOCX；启用解析引擎后增加 PDF/PNG/JPEG；XLSX 按“工作表 + 完整表头 + 单行记录”切片，DOCX 按标题段落和表格行切片，再 embedding 并写入 Qdrant。表头是第一个有两格以上有字的行；它上面的说明、只有一列的表格逐行收下，表头没盖住的格子叫“列几”，下面没有记录的表头行也当内容收下。Word 里套在格子里的表格接着读。隐藏的工作表里，表头上面只有一格有字的行不收（多半是下拉框的选项）。一张工作表超过 1 万行（空行不算）、一行超过 100 列，或整份文件超过 1 万条内容时整份不收，并说明原因，不会只收一部分。摄取侧与查询侧固定使用同 embedding 模型、同维度。
- **能力暴露**：当前先提供 `RagRetrievalRpcService` 和 `/api/rag/retrievals` HTTP 边界；后续再补 `knowledge_search` 等 MCP 工具 + Nacos AI Registry AgentCard 注册，供 fleet 内任意 agent 复用。
- **知识库管理**：Qdrant payload 显式保存租户、知识库、文档版本、来源、文件/内容指纹和重复行位置。相同文件幂等，同编码新内容生成新版本；没填编码时由标题生成，标题一样才算同一份文档（Java `1.8.2` 起；以前生成的编码只留标题里的字母、数字，那时入库、还启用着的文档沿用旧编码）。文档内语义相同且仅序号/行号不同的记录合并向量，但保留全部定位信息。
- **知识图谱**：从活动向量切片确定性投影文档、章节/工作表/页面/图片、记录/区块和概念关系；图谱表是可重建派生索引，不让模型猜测关系，稳定节点/边编码便于后续迁移到 Neo4j。PDF/图片原文没有 `- 字段: 值` 结构时只产生来源结构，不自动猜测实体或关系；关系总览会将这类无概念边的文档与已有概念网络一起纳入节点预算。

图谱节点 `properties` 保留原有字段：文档有 `documentCode/documentVersion`，章节有 `sectionPath`，记录有 `chunkId/chunkType/sectionPath`。有来源数据时，文档、章节和记录增加 `sourceName/sourceType`；记录增加白名单 `sourceMetadata`（`page/bbox/block_type/ocr_capabilities`），章节只增加页码，区块坐标不代表整页坐标。OCR 能力仅发布 `textRecognition/tableStructure/layoutAnalysis` 布尔值，不透传任意解析元数据。旧文档字段缺失时保持可读；历史图谱需通过现有同步接口从活动向量重建才能补齐来源属性，无需重新 embedding。

图谱搜索及节点类型筛选继续表示“命中节点与相邻关系”，邻居可以是其他类型；命中节点优先占用节点预算。无筛选总览交替纳入文档与概念关系，超出节点或关系上限时设置 `truncated=true`，不保证截断结果涵盖全库。接口、租户/知识库过滤、节点/边稳定 ID 和关系类型保持兼容。

公共工具、认证上下文、多租户、统一返回、统一异常、数据权限、MyBatis-Plus 公共配置等能力不在本服务重复实现，统一复用同级 `utils` 项目。

## 基础设施地址

除 `application.yml` 中连接 Nacos 自身的启动入口外，PostgreSQL、Redis、RocketMQ、Seata、Elasticsearch、Zipkin、Qdrant 等基础设施地址统一放在 Nacos（`reuse-configuration.yaml` 公共变量 / 各中间件 dataId）。业务配置只引用公共变量，不直接散落基础设施 IP。

## Nacos 配置

本地 `application.yml` 只保存基础启动入口，不保存模型密钥或 RAG 业务参数。当前 `rag` 加载（见 `application-prod.yml`）：

```text
logging.yml
reuse-configuration.yaml
traffic-governance.yaml
actuator.yaml
security-auth.yaml
swagger.yaml
rag-spring.yaml           # 服务框架、数据源、rag.vector.*、rag.engine.* 及其它服务专属参数
mybatis-plus.yaml
redis.yaml
seata.yaml
dubbo.yaml
canary.yaml
```

## 表结构

文档注册、切片元数据和向量保存在 Qdrant payload；1.3.4 起新建集合的 payload 为内存档（`on_disk_payload=false`，Qdrant 1.20 存为 `in_ram_mmap`）。已有集合不由服务自动改动：先 `POST /collections/{集合}/snapshots?wait=true` 留快照，再 `PATCH /collections/{集合}`、请求体 `{"params":{"on_disk_payload":false}}`，等集合回到 green 并在 `/telemetry` 里读回各段 `payload_storage_type` 均为 `in_ram_mmap`（2026-11-20 个人 dev 集合 883 点约 20 秒完成）；回退为同样把参数改回 `true`，或用快照恢复。Neo4j 是唯一派生图实现，个人 PostgreSQL 库里只有上传任务表 `rag_ingestion_task`（Java `1.8.1` 起，处理中的文件原文暂存在它的 `file_content` 列）和 Seata AT 的 `undo_log`。旧节点/边表的历史建表 SQL 与清理候选已在 1.3.3 删除（Git 历史可查），回滚边界见 [旧实现清理](docs/legacy-rag-retirement.md)。表结构只由本服务的 Flyway 迁移维护：

```text
src/main/resources/db/migration/V1__baseline.sql         Seata AT 回滚日志表 undo_log，只在空库执行
src/main/resources/db/migration/V2__drop_ddl_history.sql 删除旧 DDL 方式的执行记录表
src/main/resources/db/migration/V3__create_rag_ingestion_task.sql 上传任务表 rag_ingestion_task
```

表结构只由本服务 `src/main/resources/db/migration` 的 Flyway 迁移管理；已提交的迁移文件不修改，改结构只新增 `V<下一个>__<说明>.sql`；新库保持空库，由服务首次启动时的 Flyway 建表，不手工执行任何公共脚本。已有的库由 `baseline-on-migrate` 把版本 1 登记为基线、不执行 V1，再执行 V2 起的迁移。Seata AT 的 `undo_log` 在 `V1__baseline.sql` 里；数据源块固定 `spring.datasource.dynamic.seata: true`，不设总开关；建池时 Seata AT 代理就检查该表，utils 在创建任何 Bean 之前先执行 Flyway 迁移，新空库首次启动即建出该表。


## 接口文档

核心接口：

| 方法 | 路径 | 权限 |
| --- | --- | --- |
| `POST` | `/api/rag/documents` | `rag:document:manage` |
| `GET` | `/api/rag/documents` | `rag:document:manage` |
| `GET` | `/api/rag/documents/ingestions` | `rag:document:manage` |
| `GET` | `/api/rag/documents/ingestions/{id}` | `rag:document:manage` |
| `POST` | `/api/rag/documents/ingestions/{id}/retries` | `rag:document:manage` |
| `DELETE` | `/api/rag/documents/ingestions/{id}` | `rag:document:manage` |
| `POST` | `/api/rag/documents/{id}/validation` | `rag:document:manage` |
| `DELETE` | `/api/rag/documents/{id}` | `rag:document:manage` |
| `POST` | `/api/rag/retrievals` | `rag:retrieval:use` |
| `GET` | `/api/rag/graphs` | `rag:graph:view` |
| `POST` | `/api/rag/graphs/sync` | `rag:graph:manage` |

上传返回 202 和任务。任务列表不带 `fileSha256` 时给处理中的、失败的，以及做完了但图谱缺行、还没收起的，不带 `knowledgeBase` 就是当前租户全部知识库的；带了 `fileSha256`（小写十六进制）给这份文件最近的一条，做完的也算，没收到上传响应时靠它确认文件收到没有。`status` 有 `QUEUED`、`RUNNING`、`WAITING`、`FAILED`、`SUCCEEDED`；`WAITING` 时 `waitReason` 和 `nextRunAt` 说明在等什么、几点继续。重试只认失败且 `retryable` 为真的任务，否则回 409；放弃会清掉还没启用的切片，已启用的文档和图谱不动；做完但图谱缺行的用同一个接口收起。

HTTP 权限由 RAG Controller 的 `@PreAuthorize` 强制执行；`user` 只负责下发资源和权限，管理前端的菜单/按钮权限不能替代后端鉴权。所有向量、文档和图谱查询都必须取得当前租户上下文。

## RESTful 接口约定

新增 Controller 优先使用 RESTful 资源路径与 HTTP 方法，不使用 `/save`、`/update`、`/remove`、`/select`、`/page` 等动词路径；查询用 `GET` URL 参数。详见 `docs/ai-coding/PROJECT_CODING_SPEC.md`。

## AI 编码规范

AI 编码规范入口：`AGENTS.md` → `docs/ai-coding/README.md`。

> 注：`docs/ai-coding` 中的深度业务规范当前仍保留 `report` 骨架的业务示例，将随 Phase 2 rag 业务实现逐步细化为 RAG 领域；通用规范（注释、设计、测试、分支、版本、RPC、utils、Nacos）直接适用。详见 `AGENTS.md` 的「与现有 report 骨架的差异说明」。

## 验证命令

```bash
./gradlew clean compileJava -x test --no-daemon
./gradlew test --no-daemon
bash scripts/check-secrets.sh
```

如果依赖 `utils` 有调整，先在同级 `utils` 项目执行 `./gradlew publishToMavenLocal`，再回到本项目编译。

通用安全、隔离与本批验证边界见 [安全与架构说明](docs/security-architecture-sync.md)。

## 本批可观测性接入

可观测性自服务版本 `1.2.3` 接入（当时公共能力精确消费 `com:utils:1.6.2`，并由公共包传递引入轻量 `com:fleet-observability:0.1.2` 的安全 HTTP 终态事件），当前版本与依赖见本文开头。公共制品先完成 Maven Local 验证，再按对应 main 确定提交发布远端；目标环境的实际采集与全链读回单独验收。九服务共享 `actuator.yaml` 暴露 health/info/prometheus；除 health 外仍要求 `actuatorReq` 运维令牌，空值或错误值失败关闭。`logging.yml` 使用 ECS 固定字段白名单，未知 MDC、原始消息、正文和异常不进入采集结果；OTel agent 标准 `trace_id/span_id` 与业务会话 ID 分开。应用指标带固定 application/environment 标签，禁止动态业务 ID。

Admin/Zipkin 模板与三 profile 的 imports 已退役。服务 JVM 的可选 OTel agent 由统一启动入口负责，不通过全局 JAVA_TOOL_OPTIONS 注入 Gradle 或测试。部署时 Java 指标只由 Micrometer Prometheus 提供，OTEL_METRICS_EXPORTER 与 OTEL_LOGS_EXPORTER 均为 none；监控组件、配置发布和实际采集仍须独立验证。回滚须恢复匹配的制品与配置，先恢复旧 dataId 再回退旧消费者，不能用已删除的配置项假装完成回滚。

个人业务 PostgreSQL 迁移基线服务版本为 `1.2.0`，首版公共库为 `com:utils:1.6.0`（传递安全采集库 `com:fleet-observability:0.1.1`）。版本和本机构建通过不代表目标环境已切库，正式迁移与运行态验收另行记录。

个人 Java 服务已移除 XXL-JOB 依赖、执行器配置与演示任务，不再读取 `xxl-job.yaml`。Conductor OSS 作为 NAS 独立服务通过 REST 接入；当前未接入业务 Java 调度接口，不添加 Java 21 SDK 或虚构任务开关。其他环境仍使用的 NAS 容器不由本次个人源码退役处理。

## PostgreSQL 启动修复补丁

PostgreSQL 启动修复补丁版本为 `1.2.1`，公共依赖精确固定 `com:utils:1.6.1`，接入 PostgreSQL/Druid 超时单位修复及事务化、失败即拒绝启动的 DDL 执行。原定连接 3 秒、读取 30 秒预算保持，RPC 契约 `com:rpc-api:1.0.7` 与轻量采集库 `com:fleet-observability:0.1.1` 保持。公共制品、Jar 构建、服务器与 IDEA 原生启动须分别验证，修改依赖不代表目标环境已恢复。

## JSON 请求体错误映射

当前 Java 补丁 `1.2.2` 将真实 MVC 的 `HttpMessageNotReadableException` 精确映射为 HTTP 400、`A0400` 和固定提示，不再由通用异常兜底误报 500。解析正文、cause 消息及堆栈不进入该错误日志或响应，未预期业务异常仍保持 500，检索总预算和 Engine 不变。回归及运行态边界见 [JSON 请求体绑定错误](docs/json-binding-errors.md)。

本次公共观测补丁通过 `com:utils:1.6.2` 精确传递 `com:fleet-observability:0.1.2`，修复 Servlet Security 在 ERROR 分派中再次拒绝导致终态缺失的问题；认证和错误响应保持。源码与测试通过后，目标进程和追踪/日志联结仍须单独读回验收。

`1.2.8` 为第1阶段底座升级：Java 21、Gradle 9.9.1、Spring Boot 4.0.9、Spring Cloud 2025.1.4、Nacos 客户端 3.3.0，公共依赖 `com:utils:1.6.6`（传递 `com:fleet-observability:0.1.4`）与 `com:rpc-api:1.0.9`，OTel BOM 1.67.0 对齐 Java agent 2.33.1。业务接口与配置不变；运行环境须为 Java 21。

`1.3.0` 将公共依赖升到 `com:utils:1.6.7`：修复 Dubbo 上下文透传过滤器拿不到 Spring 绑定的灰度与租户配置（提供方误拒全部灰度授权、灰度实例不带授权也放行、自定义租户头名不生效），本服务代码不变。
