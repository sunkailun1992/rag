package com.kellen.rag.client;

import com.kellen.rag.config.RagEngineProperties;
import com.kellen.rag.config.RagVectorProperties;
import com.kellen.rag.exception.DocumentRejectedException;
import com.kellen.rag.exception.ExternalServiceException;
import com.kellen.rag.exception.GraphSubmissionConflictException;
import com.kellen.rag.model.KnowledgeChunkDraft;
import com.kellen.rag.model.ParsedKnowledgeDocument;
import com.kellen.rag.model.VectorSearchHit;
import com.kellen.rag.model.ActiveGraphSource;
import com.kellen.rag.model.GraphRemovalFence;
import com.kellen.rag.model.KnowledgeGraphViewMode;
import com.kellen.rag.entity.enums.RagGraphNodeType;
import com.kellen.rag.entity.vo.GraphBuildVO;
import com.kellen.rag.entity.vo.RagKnowledgeGraphVO;
import com.kellen.resilience.FleetResilience;
import com.kellen.security.http.HttpAccessDecision;
import com.kellen.security.http.HttpAccessReason;
import com.kellen.security.http.HttpIdentityDecisions;
import com.kellen.security.identity.SecurityMode;
import com.kellen.security.identity.SecurityStartupModes;
import com.kellen.security.identity.SpiffeId;
import com.kellen.security.identity.WorkloadIdentitySource;
import com.kellen.security.mtls.FleetTlsContexts;
import com.kellen.security.oauth2.client.FleetOAuth2Clients;
import com.kellen.utils.context.TenantContextHolder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * RAG 引擎专属 HTTP 适配器。服务凭据是 Keycloak 客户端凭证令牌（客户端注册 {@value #ENGINE_REGISTRATION}：客户端 github-rag、
 * 受众 github-rag-engine，由 utils 的 {@link FleetOAuth2Clients} 取得并缓存），租户来自认证上下文；没取到令牌就不调用引擎。
 * 响应体有大小和总时间上限；返回内容再次核对租户，不能信任上游过滤一定正确。
 *
 * <p>内部 HTTP 的安全模式不是 off 时（服务身份第二期）走 mTLS：出示本服务证书（每次握手取当前证书），按
 * {@code spiffe://<信任域>/rag-engine} 核对引擎（引擎由 Envoy 边车终止 TLS），身份不符时请求不发出；{@code rag.engine.base-url}
 * 必须是 https，启动时与每次请求都查。off 时行为同前（明文）。</p>
 *
 * <p>熔断按操作分三个目标（服务间熔断设计稿“rag 调引擎和 Qdrant”）：检索 {@value #RETRIEVAL_TARGET}、图谱 {@value #GRAPH_TARGET}、
 * 解析 {@value #PARSE_TARGET}。图谱依赖 Neo4j，解析很慢，它们坏了不该断开检索。租户、令牌、地址和请求体都在本地核对完才过熔断，
 * 这些失败没有发出请求，不计入引擎；熔断打开时抛现有的 {@link ExternalServiceException}。</p>
 */
@Slf4j
@Component
public class RagEngineClient {
    /** 调 RAG 引擎的出站客户端注册 ID（Nacos rag-spring.yaml 的 spring.security.oauth2.client.registration.github-rag-engine）。 */
    public static final String ENGINE_REGISTRATION = "github-rag-engine";

    private final RagEngineProperties properties;
    private final RagVectorProperties vectorProperties;
    private final ObjectMapper mapper;
    private final FleetOAuth2Clients oauth2Clients;
    /** 检索引擎的服务身份名（OpenBao 角色与 Envoy 出示的证书）。 */
    static final String ENGINE_IDENTITY = "rag-engine";

    static final String RETRIEVAL_TARGET = "rag-engine.retrieval";

    static final String GRAPH_TARGET = "rag-engine.graph";

    static final String PARSE_TARGET = "rag-engine.parse";

    private static final String ENGINE_SERVICE = "RAG engine";

    private final HttpClient http;

    private final boolean tls;

    private final OperationBreaker retrieval;

    private final OperationBreaker graph;

    private final OperationBreaker parse;

    /**
     * 服务里用的构造器：按本 JVM 的 HTTP 启动模式决定是否走 mTLS；熔断用 utils 自动配置的那一个，没有时（只起部分 Bean 的测试）不加熔断。
     *
     * @param properties       引擎配置
     * @param vectorProperties 向量配置
     * @param mapper           JSON
     * @param oauth2Clients    出站令牌
     * @param identity         身份来源（HTTP 启动模式不是 off 时必须有）
     * @param environment      环境（取共用的信任域）
     * @param resilience       熔断与并发上限
     */
    @Autowired
    public RagEngineClient(RagEngineProperties properties, RagVectorProperties vectorProperties,
                           ObjectMapper mapper, FleetOAuth2Clients oauth2Clients,
                           ObjectProvider<WorkloadIdentitySource> identity, Environment environment,
                           ObjectProvider<FleetResilience> resilience) {
        this(properties, vectorProperties, mapper, oauth2Clients,
                SecurityStartupModes.of("http").orElse(SecurityMode.OFF) == SecurityMode.OFF ? null : identity.getObject(),
                environment.getProperty("fleet.security.trust-domain"), resilience.getIfAvailable(FleetResilience::disabled));
    }

    /**
     * 明文（HTTP 模式 off 的形态）。
     *
     * @param properties       引擎配置
     * @param vectorProperties 向量配置
     * @param mapper           JSON
     * @param oauth2Clients    出站令牌
     * @param resilience       熔断与并发上限
     */
    public RagEngineClient(RagEngineProperties properties, RagVectorProperties vectorProperties,
                           ObjectMapper mapper, FleetOAuth2Clients oauth2Clients, FleetResilience resilience) {
        this(properties, vectorProperties, mapper, oauth2Clients, (WorkloadIdentitySource) null, (String) null, resilience);
    }

    RagEngineClient(RagEngineProperties properties, RagVectorProperties vectorProperties, ObjectMapper mapper,
                    FleetOAuth2Clients oauth2Clients, WorkloadIdentitySource identity, String trustDomain,
                    FleetResilience resilience) {
        this.properties = properties;
        this.vectorProperties = vectorProperties;
        this.mapper = mapper;
        this.oauth2Clients = oauth2Clients;
        this.retrieval = new OperationBreaker(resilience, RETRIEVAL_TARGET, ENGINE_SERVICE);
        this.graph = new OperationBreaker(resilience, GRAPH_TARGET, ENGINE_SERVICE);
        this.parse = new OperationBreaker(resilience, PARSE_TARGET, ENGINE_SERVICE);
        this.tls = identity != null;
        HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(1000)).followRedirects(HttpClient.Redirect.NEVER);
        if (tls) {
            if (trustDomain == null || trustDomain.isBlank()) {
                throw new IllegalStateException("内部 HTTP 的安全模式不是 off，但 fleet.security.trust-domain 未配置");
            }
            String baseUrl = properties.getBaseUrl();
            if (StringUtils.hasText(baseUrl) && !baseUrl.trim().toLowerCase(java.util.Locale.ROOT).startsWith("https://")) {
                throw new IllegalStateException("内部 HTTP 的安全模式不是 off，rag.engine.base-url 必须是 https://（引擎由 Envoy 终止 TLS）");
            }
            builder.sslContext(FleetTlsContexts.jdkClient(identity,
                    FleetTlsContexts.exactly(SpiffeId.forService(trustDomain, ENGINE_IDENTITY))));
        }
        this.http = builder.build();
    }

    /** 没有启用引擎解析时，PDF 与图片一律不收。 */
    public void requireParseEnabled() {
        if (!properties.isParseEnabled()) {
            throw new DocumentRejectedException("PDF/图片解析尚未启用，请先配置 RAG 引擎");
        }
    }

    /** 提交有界活动来源快照；返回任务接收状态，不能视为图谱完成。 */
    public GraphBuildVO buildGraph(String knowledgeBase, List<ActiveGraphSource> sources, boolean reconcile) {
        return buildGraph(knowledgeBase, sources, reconcile, null);
    }

    /** 补偿票据只能由删除失败链路提供，不属于公开同步协议。 */
    public GraphBuildVO buildGraph(String knowledgeBase, List<ActiveGraphSource> sources, boolean reconcile,
                                    GraphRemovalFence fence) {
        return buildGraph(knowledgeBase, sources, reconcile, fence, null);
    }

    /** 提交键仅由 Java 校验后的调用意图提供，不接受它覆盖租户或来源。 */
    public GraphBuildVO buildGraph(String knowledgeBase, List<ActiveGraphSource> sources, boolean reconcile,
                                  GraphRemovalFence fence, String submissionKey) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("knowledgeBase", knowledgeBase);
        body.put("activeSources", sources);
        body.put("reconcile", reconcile);
        if (fence != null) body.put("restoreFence", fence);
        if (submissionKey != null) body.put("submissionKey", submissionKey);
        JsonNode result = request("/v1/graphs/builds", body, graphTimeout());
        return GraphEngineResponseValidator.build(result, requireTenant(), knowledgeBase);
    }

    /** 查回不触发来源读取、排队或模型；404只在本查询中表达未找到。 */
    public GraphBuildVO graphSubmission(String submissionKey, String knowledgeBase) {
        if (submissionKey == null || !submissionKey.matches("[A-Za-z0-9_-]{16,128}")
                || knowledgeBase == null || !knowledgeBase.matches("[A-Za-z0-9_-]{1,64}")) {
            throw new IllegalArgumentException("图谱提交或知识库编码不合法");
        }
        JsonNode result = request("GET", "/v1/graphs/submissions/" + submissionKey + "?knowledgeBase=" + knowledgeBase,
                null, bounded(properties.getGraphStatusTimeoutMillis(), 100, 30000));
        return result == null ? null : GraphEngineResponseValidator.build(result, requireTenant(), knowledgeBase);
    }

    /** 查询只接受 Java 已授权的活动来源，响应逐源重新校验，丢弃未知属性。 */
    public RagKnowledgeGraphVO queryGraph(String knowledgeBase, List<ActiveGraphSource> sources,
                                          String searchText, RagGraphNodeType nodeType,
                                          KnowledgeGraphViewMode viewMode, int limit) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("knowledgeBase", knowledgeBase);
        body.put("activeSources", sources);
        if (searchText != null) body.put("searchText", searchText);
        if (nodeType != null) body.put("nodeType", nodeType.name());
        body.put("viewMode", viewMode.name());
        body.put("limit", limit);
        JsonNode result = request("/v1/graphs/queries", body, graphTimeout());
        return GraphEngineResponseValidator.graph(result, requireTenant(), knowledgeBase, viewMode, limit, sources);
    }

    /** 删除屏障成功后才能修改权威向量状态，失败时不放行后续删除。 */
    public GraphRemovalFence deactivateGraphDocument(String documentId, long documentRevision) {
        JsonNode result = request("/v1/graphs/deactivations", Map.of("documentId", documentId,
                "documentRevision", documentRevision), graphTimeout());
        require(result.path("deactivated").isBoolean() && result.path("deactivated").asBoolean());
        JsonNode epoch = result.path("barrierEpoch");
        JsonNode revision = result.path("documentRevision");
        require(epoch.isIntegralNumber() && epoch.canConvertToLong() && epoch.asLong() > 0
                && revision.isIntegralNumber() && revision.canConvertToLong()
                && revision.asLong() >= documentRevision && revision.asLong() >= 0);
        return new GraphRemovalFence(documentId, epoch.asLong(), revision.asLong());
    }

    /** 任务 ID 和知识库进入 URI 前白名单校验，不提供任意上游请求能力。 */
    public GraphBuildVO graphBuild(String buildId, String knowledgeBase) {
        if (buildId == null || !buildId.matches("[A-Za-z0-9_-]{1,64}")
                || knowledgeBase == null || !knowledgeBase.matches("[A-Za-z0-9_-]{1,64}")) {
            throw new IllegalArgumentException("图谱任务或知识库编码不合法");
        }
        JsonNode result = request("GET", "/v1/graphs/builds/" + buildId + "?knowledgeBase=" + knowledgeBase,
                null, bounded(properties.getGraphStatusTimeoutMillis(), 100, 30000));
        GraphBuildVO build = GraphEngineResponseValidator.build(result, requireTenant(), knowledgeBase);
        require(buildId.equals(build.buildId()));
        return build;
    }

    /** 握手时引擎身份不符（原因链里有证书异常）：记 fleet.http.identity.decisions{side=client, reason=server_mismatch}。 */
    private static void recordIfEngineIdentityMismatch(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof java.security.cert.CertificateException) {
                HttpIdentityDecisions.record("client", new HttpAccessDecision(ENGINE_IDENTITY, HttpAccessReason.SERVER_MISMATCH,
                        java.util.Optional.empty()), "rejected");
                return;
            }
        }
    }

    private int graphTimeout() {
        return bounded(properties.getGraphTimeoutMillis(), 100, 60000);
    }

    /** 只转发新格式，保留经 Java 规范化后的文件名及页块定位。 */
    public ParsedKnowledgeDocument parse(String sourceName, String title, String extension, byte[] bytes) {
        requireParseEnabled();
        JsonNode result = request("/v1/parses", Map.of("sourceName", sourceName, "title", title,
                "contentBase64", Base64.getEncoder().encodeToString(bytes),
                "maxChunkCharacters", vectorProperties.getMaxChunkCharacters()),
                bounded(properties.getParseTimeoutMillis(), 1000, 120000));
        JsonNode chunks = result.path("chunks");
        require(chunks.isArray() && !chunks.isEmpty() && chunks.size() <= properties.getMaxChunks());
        List<KnowledgeChunkDraft> parsed = new ArrayList<>();
        for (JsonNode chunk : chunks) {
            String content = requiredText(chunk, "content", vectorProperties.getMaxChunkCharacters());
            Map<String, Object> metadata = new LinkedHashMap<>();
            JsonNode source = chunk.path("metadata");
            require(source.isObject());
            JsonNode page = source.path("page");
            require(page.isIntegralNumber() && page.canConvertToInt()
                    && page.asInt() > 0 && page.asInt() <= 10000);
            metadata.put("page", page.asInt());
            metadata.put("block_type", requiredText(source, "block_type", 128));
            JsonNode capabilities = source.path("ocr_capabilities");
            if (!capabilities.isMissingNode() && !capabilities.isNull()) {
                require(capabilities.isObject());
                Map<String, Boolean> flags = new LinkedHashMap<>();
                for (String name : List.of("textRecognition", "tableStructure", "layoutAnalysis")) {
                    require(capabilities.path(name).isBoolean());
                    flags.put(name, capabilities.path(name).asBoolean());
                }
                metadata.put("ocr_capabilities", Map.copyOf(flags));
            }
            metadata.put("source_name", sourceName);
            JsonNode bbox = source.path("bbox");
            if (!bbox.isMissingNode() && !bbox.isNull()) {
                require(bbox.isArray() && bbox.size() == 4);
                List<Double> coordinates = new ArrayList<>();
                for (JsonNode coordinate : bbox) {
                    require(coordinate.isNumber() && Double.isFinite(coordinate.asDouble())
                            && coordinate.asDouble() >= 0);
                    coordinates.add(coordinate.asDouble());
                }
                require(coordinates.get(2) >= coordinates.get(0) && coordinates.get(3) >= coordinates.get(1));
                metadata.put("bbox", List.copyOf(coordinates));
            }
            parsed.add(new KnowledgeChunkDraft(requiredText(chunk, "chunkType", 128),
                    requiredText(chunk, "sectionPath", 1000), requiredText(chunk, "locator", 1000),
                    content, metadata));
        }
        return new ParsedKnowledgeDocument(title, sourceName, extension, List.copyOf(parsed));
    }

    /** 查询引擎只接受当前租户；响应跨租户或跨知识库时整体拒绝。 */
    public List<VectorSearchHit> retrieve(String query, String knowledgeBase, int topK, int candidates,
                                         double threshold, int contextLimit) {
        return retrieve(query, knowledgeBase, topK, candidates, threshold, contextLimit, false);
    }

    /** 灰度实例要区分健康的无命中与图谱降级。 */
    public List<VectorSearchHit> retrieveCanary(String query, String knowledgeBase, int topK, int candidates,
                                               double threshold, int contextLimit) {
        return retrieve(query, knowledgeBase, topK, candidates, threshold, contextLimit, true);
    }

    private List<VectorSearchHit> retrieve(String query, String knowledgeBase, int topK, int candidates,
                                          double threshold, int contextLimit, boolean canary) {
        String tenant = requireTenant();
        JsonNode response = request("/v1/retrievals", Map.of("query", query, "knowledgeBase", knowledgeBase,
                "topK", topK, "candidateCount", candidates, "similarityThreshold", threshold,
                "maxContextCharacters", contextLimit), bounded(properties.getRetrievalTimeoutMillis(), 100, 3500));
        // 只有明确的 dense/hybrid 模式可进入原有 RPC 契约；隔离校验对两种模式完全相同。
        require(Set.of("dense", "hybrid").contains(response.path("mode").asText()));
        // RPC 不携带降级标记，不能把未获相关性保证的候选当正常上下文；缺失沿用协议默认 false。
        JsonNode degraded = response.path("degraded");
        require(degraded.isMissingNode() || (degraded.isBoolean() && !degraded.asBoolean()));
        if (canary) {
            JsonNode graphDegraded = response.path("graphDegraded");
            require(graphDegraded.isMissingNode() || (graphDegraded.isBoolean() && !graphDegraded.asBoolean()));
        }
        JsonNode hits = response.path("hits");
        require(hits.isArray() && hits.size() <= topK);
        List<VectorSearchHit> output = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (JsonNode hit : hits) {
            JsonNode payload = hit.path("payload");
            require(tenant.equals(payload.path("tenant_id").asText())
                    && knowledgeBase.equals(payload.path("knowledge_base").asText())
                    && "ACTIVE".equals(payload.path("document_status").asText()));
            JsonNode dimension = payload.path("embedding_dimension");
            require(vectorProperties.getEmbeddingModel().equals(payload.path("embedding_model").asText())
                    && dimension.isIntegralNumber() && dimension.canConvertToInt()
                    && vectorProperties.getEmbeddingDimension() == dimension.asInt());
            String id = requiredText(hit, "id", 128);
            require(ids.add(id) && hit.path("score").isNumber() && Double.isFinite(hit.path("score").asDouble()));
            requiredText(payload, "content", vectorProperties.getMaxChunkCharacters());
            for (String field : List.of("document_id", "chunk_id", "document_title", "source_name", "content_sha256")) {
                requiredText(payload, field, 1000);
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> data = mapper.convertValue(payload, Map.class);
            output.add(new VectorSearchHit(id, hit.path("score").asDouble(), data));
        }
        return List.copyOf(output);
    }

    private JsonNode request(String path, Object body, int timeoutMillis) {
        return request("POST", path, body, timeoutMillis);
    }

    private JsonNode request(String method, String path, Object body, int timeoutMillis) {
        CompletableFuture<HttpResponse<byte[]>> pending = null;
        try {
            String tenant = requireTenant();
            // 先取令牌：Keycloak 拒绝、不可达或超时都在发请求之前失败，不会不带令牌调用引擎。
            String token = oauth2Clients.bearerToken(ENGINE_REGISTRATION);
            URI base = URI.create(properties.getBaseUrl());
            require((tls ? Set.of("https") : Set.of("http", "https")).contains(base.getScheme()) && base.getHost() != null
                    && base.getUserInfo() == null && base.getQuery() == null && base.getFragment() == null
                    && (base.getPath().isEmpty() || base.getPath().equals("/")));
            byte[] encoded = body == null ? new byte[0] : mapper.writeValueAsString(body).getBytes(StandardCharsets.UTF_8);
            if (path.startsWith("/v1/graphs/") && encoded.length > 8 * 1024 * 1024) {
                throw new IllegalArgumentException("图谱活动来源快照超过 8 MiB 上限");
            }
            HttpRequest request = HttpRequest.newBuilder(base.resolve(path))
                    .timeout(Duration.ofMillis(timeoutMillis)).header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + token).header("X-Tenant-Id", tenant)
                    .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                            : HttpRequest.BodyPublishers.ofByteArray(encoded)).build();
            HttpResponse<byte[]> response;
            // 租户、令牌、地址与请求体都核对完才过熔断：前面这些失败没有发出请求，不计入引擎。
            try (OperationBreaker.Attempt attempt = breaker(path).enter()) {
                pending = http.sendAsync(request, info -> {
                    attempt.answered(info.statusCode());
                    return new LimitedBody(bounded(properties.getMaxResponseBytes(), 1024, 32 * 1024 * 1024));
                });
                try {
                    response = pending.get(timeoutMillis, TimeUnit.MILLISECONDS);
                } catch (InterruptedException | ExecutionException | TimeoutException failure) {
                    attempt.failed(failure);
                    throw failure;
                }
            }
            if (response.statusCode() != 200) {
                if (response.statusCode() == 404 && method.equals("GET")
                        && path.startsWith("/v1/graphs/submissions/")) return null;
                String errorCode = errorCode(response.body());
                if (response.statusCode() == 409 && path.equals("/v1/graphs/builds")
                        && "GRAPH_SUBMISSION_CONFLICT".equals(errorCode)) {
                    throw new GraphSubmissionConflictException();
                }
                if (path.equals("/v1/parses") && Set.of(400, 413, 422).contains(response.statusCode())) {
                    // 给用户看的那句分不出是坏了、太大还是没有文字，日志里要看得到。
                    log.warn("RAG engine refused the file, HTTP {}, code {}", response.statusCode(), errorCode);
                    throw new DocumentRejectedException("PDF/图片无法解析或超过限制，请检查文件格式、页数及大小");
                }
                throw ExternalServiceException.httpFailure(ENGINE_SERVICE, response.statusCode(),
                        RetryAfter.parse(response.headers(), Instant.now()), errorCode);
            }
            return mapper.readTree(response.body());
        } catch (GraphSubmissionConflictException | ExternalServiceException | DocumentRejectedException exception) {
            throw exception;
        } catch (IllegalArgumentException exception) {
            // URI/认证头构建异常可能包含私有配置原文，不转发JDK异常消息或cause。
            throw new IllegalArgumentException("RAG 引擎配置或请求不合法");
        } catch (Exception exception) {
            if (exception instanceof InterruptedException) Thread.currentThread().interrupt();
            recordIfEngineIdentityMismatch(exception);
            // 不把上游 URL、响应正文或认证头带入异常日志。
            throw ExternalServiceException.connectionFailure(ENGINE_SERVICE, null);
        } finally {
            if (pending != null && !pending.isDone()) pending.cancel(true);
        }
    }

    /** 错误体里的固定错误码；不是固定码的内容一律不带出去。 */
    private String errorCode(byte[] body) {
        try {
            String code = mapper.readTree(body).path("error").path("code").asText();
            return code.matches("[A-Z][A-Z0-9_]{0,79}") ? code : null;
        } catch (RuntimeException exception) {
            return null; // 网关或代理回的不是 JSON。
        }
    }

    /** 按路径分熔断目标：{@code /v1/graphs/} 开头的是图谱，{@code /v1/parses} 是解析，其余是检索。 */
    private OperationBreaker breaker(String path) {
        if (path.startsWith("/v1/graphs/")) {
            return graph;
        }
        return path.equals("/v1/parses") ? parse : retrieval;
    }

    private String requireTenant() {
        String tenant = TenantContextHolder.getTenantId();
        if (tenant == null || !tenant.matches("[A-Za-z0-9_-]{1,64}")) {
            throw new IllegalArgumentException("缺少合法租户上下文");
        }
        return tenant;
    }

    private static String requiredText(JsonNode node, String key, int maximum) {
        JsonNode value = node.path(key);
        require(value.isTextual() && StringUtils.hasText(value.asText())
                && value.asText().codePointCount(0, value.asText().length()) <= maximum);
        return value.asText();
    }

    private static void require(boolean valid) {
        if (!valid) throw ExternalServiceException.httpFailure("RAG engine response", 502);
    }

    private static int bounded(int value, int minimum, int maximum) {
        return Math.max(minimum, Math.min(value, maximum));
    }

    /** 收到超限数据立即取消订阅，不能先把完整恶意响应读入内存再校验。 */
    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final int maximum;
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final CompletableFuture<byte[]> body = new CompletableFuture<>();
        private Flow.Subscription subscription;
        private LimitedBody(int maximum) { this.maximum = maximum; }
        @Override public CompletionStage<byte[]> getBody() { return body; }
        @Override public void onSubscribe(Flow.Subscription value) { subscription = value; value.request(1); }
        @Override public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                if (buffer.remaining() > maximum - bytes.size()) {
                    subscription.cancel(); body.completeExceptionally(new IllegalStateException("response too large")); return;
                }
                byte[] chunk = new byte[buffer.remaining()]; buffer.get(chunk); bytes.writeBytes(chunk);
            }
            subscription.request(1);
        }
        @Override public void onError(Throwable error) { body.completeExceptionally(error); }
        @Override public void onComplete() { body.complete(bytes.toByteArray()); }
    }
}
