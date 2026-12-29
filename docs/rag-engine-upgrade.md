# RAG 引擎演进：需求、验收与开发手册

## 需求与兼容边界

Java `rag` 继续拥有认证、租户、文档版本、幂等、Qdrant 写入与读回校验、图谱和现有 HTTP/Dubbo 契约。`engine/` 是同仓库独立 Python 服务，负责 PDF/图片解析与全部检索。既有 XLSX/DOCX 结构化解析保持原样。

首批落地评估基准、PDF/OCR 适配、带来源信息的切片和可回退的 dense / TF-IDF sparse + RRF 混合检索引擎。真实 OCR 质量、混合检索提分和线上 5 秒预算必须分别验收，不以本机 stub 测试代替。查询改写和繁简归一仍按效果按需推进；上传已改为后台任务（Java `1.8.1` 起，见仓库 README）。

## 服务契约

- Python `/v1/*` 只接受 Java 门面调用，要求 Keycloak 签给 `github-rag-engine` 的客户端凭证令牌（`azp=github-rag`，Java 用 `github-rag` 客户端凭证取得）和 `X-Tenant-Id`。引擎按签发方与 JWKS 验证，没有共享密钥；租户只来自 Java 当前可信上下文；Python 不能公开给浏览器。
- `POST /v1/parses` 接收 `sourceName/title/contentBase64/maxChunkCharacters`，返回 `title/sourceName/sourceType/chunks`。每个切片含 `chunkType/sectionPath/locator/content/metadata`；metadata 保留页码、区块类型、坐标和来源名。请求不接受 URL 或本机路径。
- `POST /v1/retrievals` 接收 `query/knowledgeBase/topK/candidateCount/similarityThreshold/maxContextCharacters`，返回 `hits/mode/degraded`；每个 hit 含 `id/score/payload`。必须过滤当前租户、知识库与 ACTIVE 状态，Java 再次验证返回范围。
- 仅保留默认关闭的 `rag.engine.parse-enabled`，控制 PDF/图片解析。检索和图谱固定调用 Engine/Neo4j，部署前必须配置并验证引擎地址和服务密钥；失败返回原有结构化不可用结果，不叠加旧查询。恢复旧实现须回滚匹配的制品和配置，设置已删除的检索/图谱开关不会生效。
- inspect/split 子进程的墙钟等待与解析预算对齐，不再单独固定 25 秒；API 外层 55 秒仍覆盖完整链路。真实 26 秒 split 回归和短总 deadline 杀死/回收回归分别验证正常与失败路径，CPU 20/21 秒、Linux AS 768 MiB、容器限额不变。失败日志仅记录受控阶段、耗时和原因/退出码。
- OCR HTTP 读取等待使用解析预算，连接/池等待保持短超时；它不能延长 `/v1/parses` 的总 deadline，其他共享 HTTP 调用默认超时不变。真实本地延迟 HTTP 回归验证慢 OCR 可完成及总预算超时仍返回 504。
- Python 整次检索有总超时，Java HTTP 检索上限 3500 毫秒，为上游 Dubbo 5000 毫秒留余量。超时、鉴权错误与无命中分别记录，日志不记录问题、文件正文或凭据。

Engine `0.2.8` 是安全日志补丁，继续兼容 Java `1.2.4` 与既有 `/v1/*` OpenAPI。runtime/dependency 的安全 JSON 保留真实数值归一后的日志等级；已通过现有白名单的图谱后台错误另通过现有 OTLP logs 出口发送固定错误码摘要，标准 SeverityText/Number 与当前真实上下文一致，无 span 则不造 trace。原始 msg/stack、reason、source_hash、身份、header/body 不进入此诊断出口，SDK/exporter 自身日志不回流。HTTP/stage 的 INFO 业务结果语义、取消、业务预算与图谱调度不变。版本 manifest、日志资源与契约测试同步为 `0.2.8`，Java 与 API schema 不变；完整字段和本机验证边界见 [安全运行事件](../engine/README.md#指标链路与安全运行事件028)。

## 验收标准

Java `1.2.5` / Engine `0.2.9` 的协议补丁新增可选 `RAG_ENGINE_RERANK_ENDPOINT` 与 `RAG_ENGINE_RERANK_WIRE`，默认旧DashScope行为；Cohere/LiteLLM必须显式完整端点。内部 `/v1/*` OpenAPI版本仍为1.0.0，API schema不变。严格embedding索引/数值守卫不更改物理模型、默认1024维或既有缓存/提取/图算法；部署时保证代理别名仍映射相同物理模型。真实loopback合同及整批无写入验证见[本轮设计](superpowers/specs/2026-11-10-litellm-rag-wire.md)，NAS有限真实切流由主会话另验。

- [x] 既有 XLSX/DOCX、文档版本、幂等与图谱测试通过。
- [x] 文字 PDF 可在无 OCR、无付费模型的本机环境解析；扫描件没有 OCR 时明确失败，不返回缺页的成功结果。
- [x] 图片/PDF 检查真实类型、文件大小、页数、切片上限与处理超时；禁止路径穿越和任意 URL 获取。
- [x] OCR 桩服务验证官方响应转换，真实模型结果另行验收。
- [x] Java→Python 请求验证访问令牌（签发方、受众、azp、RS256）与租户；跨租户、跨知识库、非活动数据与损坏响应失败关闭。
- [x] 检索固定经 Engine，失败直接结构化降级且不调用旧检索；PDF/图片解析开关关闭时拒绝该格式，不发解析 HTTP 请求。
- [x] 50–100 题合成评估集可重复执行，Recall/MRR/nDCG/延迟可计算；合成集不代表真实业务效果。
- [x] 新依赖锁定，Python 虚拟环境、缓存、运行结果、真实密钥不进 Git。

## 开发入口与风险

Java 配置为 `rag.engine`，客户端负责服务身份和返回值校验，解析器只分流新增格式。引擎保留来源 metadata，文档服务以独立 `source_metadata` 保存，禁止 metadata 覆盖租户或状态。

Qdrant 保留 unnamed dense vector；Java `hybrid-write-enabled` 打开时原子双写 `lexical-v1` sparse（中英文无模型 TF 编码，Qdrant IDF），共享同一租户、文档和状态 payload。Python 使用 LlamaIndex 双路召回与 RRF 后重排；查询只使用倒排索引，不扫描截断语料。启用前运行显式 schema/完整回填 CLI；旧单写或缺失索引会使完整性检查拒绝 hybrid。新增库可以直接创建双向量 schema，旧库必须实际暂停写入再迁移。

## 本轮新增交付与部署判据

- `GET /api/rag/documents/{documentId}/chunks`：原管理权限、可信租户、有界游标分页；返回来源及页块 metadata，不返回向量和原始治理 payload。
- admin-web 提供真实切片 Drawer 和浏览器本地脱敏评估报告读取；报告不上传服务器。
- 图谱统一由 Python Engine / Neo4j 生成，现有 G6 页面协议保持。PDF/图片使用页面、图片和区块语义，节点按白名单携带来源信息；总览保留没有概念关系的文档。历史图谱需从活动切片重新同步以补齐来源属性，不必重新 embedding。前端图谱可查看来源信息并在具备文档管理权限时打开切片。
- Python 明确标记 `degraded=true` 时，Java 返回现有结构化检索不可用结果，不把未经重排相关度门槛保障的候选当作正常上下文。缺失标记沿用协议默认 `false`，错误类型失败关闭；外部 HTTP/Dubbo 契约不变。
- CPU OCR 位于 `engine/ocr/`，真实 PaddleOCR 轻量模型只提供文字及坐标，能力标记明确排除完整表格/版面分析；本机真实中文 PNG/扫描 PDF 验证通过，约 1 GiB 峰值。NAS 按 2 GiB/2 CPU 硬限额部署，x86 容器结果单独验收。
- rag-engine 限制 1.5 GiB/1 CPU。沿用 Qdrant 与千问；不为评估增加常驻 Langfuse 数据库等重服务。离线/真实评估输出可追溯指标，未生成答案时不声称已测 Ragas faithfulness。
- Java/Python sparse golden 与独立风险反例覆盖编码、分页、schema、凭据脱敏。Git/CI、NAS镜像、Nacos启用和实际质量评估分别记录，不能互相替代。

启用前先跑 `./gradlew test bootJar`、`engine/` 测试和 `evaluation/` 回归，再使用独立测试知识库做真实 PDF/OCR 与检索试验。上线只改个人 github-dev 配置并读回；美联、Yudao 不在范围。Python 配置由部署环境注入，Java 配置发布遵循 Nacos CAS/备份要求。

回滚须恢复上一套匹配的 Java/Engine 制品与配置；本版已移除旧检索/图谱开关，不能靠设置旧开关恢复 Java/MySQL 路径。解析开关仍可单独关闭。Qdrant 原文和文档数据保持，旧表候选不得自动执行；详见 [旧实现清理](legacy-rag-retirement.md)。

## 合成题库真实模型验收

本轮使用现有千问 text-embedding-v4 / qwen3-rerank 与真实 Qdrant，28篇合成文档、60题（52正向/8负向），dense/hybrid共用一次构建的文档向量与同一3秒请求预算。初轮记录8次不相关误召回，没有放宽门禁；修复独立重排相关性门槛，并用奇数题校准、偶数题验证0.5阈值。最终同题全量重跑正向Recall@6=1、负向误召回=0、作用域泄漏=0、错误=0；两路均通过非回退的质量门禁，临时集合删除后确认404。此合成集两种模式指标相同，不能据此声称混合检索较dense提分，仍须用真实知识样本验证泛化。

原始失败/最终报告与阈值校准记录位于Git忽略的build/evaluation-live，真实值和运行结果不提交。Langfuse导入CSV只含合成问题，可选导入；未部署常驻Langfuse服务。没有生成答案，因此不把召回指标当Ragas faithfulness或答案正确率。
