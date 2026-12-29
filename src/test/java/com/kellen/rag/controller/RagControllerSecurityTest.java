package com.kellen.rag.controller;

import com.kellen.bean.GlobalExceptionHandler;
import com.kellen.rag.entity.enums.RagIngestionStage;
import com.kellen.rag.entity.enums.RagIngestionStatus;
import com.kellen.rag.entity.enums.RagIngestionWaitReason;
import com.kellen.rag.entity.vo.RagIngestionTaskVO;
import com.kellen.rag.exception.DocumentRejectedException;
import com.kellen.rag.exception.ExternalServiceException;
import com.kellen.rag.exception.IngestionTaskConflictException;
import com.kellen.rag.exception.IngestionTaskNotFoundException;
import com.kellen.rag.service.RagDocumentService;
import com.kellen.rag.service.RagIngestionService;
import com.kellen.rag.service.RagKnowledgeGraphService;
import com.kellen.rag.service.RagRetrievalService;
import com.kellen.rpc.rag.RagRetrievalRpcDTO;
import com.kellen.rag.support.ResourceServerTestConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static com.kellen.rag.support.MockMvcSecurityUsers.authority;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * RAG HTTP 接口权限边界测试。
 * 独立配置名避免读取运行时 Nacos import 和本机私有引导，业务服务由 MockitoBean 提供。
 */
@WebMvcTest(controllers = {RagDocumentController.class, RagIngestionController.class, RagRetrievalController.class,
        RagKnowledgeGraphController.class}, properties = {
        "spring.config.name=rag-controller-isolated",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.config.import-check.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "spring.security.oauth2.resourceserver.jwt.issuer-uri=https://keycloak.invalid/realms/github-dev"
})
@Import({ResourceServerTestConfiguration.class, GlobalExceptionHandler.class})
@ContextConfiguration(classes = {
        RagDocumentController.class,
        RagIngestionController.class,
        RagRetrievalController.class,
        RagKnowledgeGraphController.class,
        ResourceServerTestConfiguration.class,
        GlobalExceptionHandler.class,
        RagControllerSecurityTest.TestApplication.class
})
class RagControllerSecurityTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private RagDocumentService ragDocumentService;

    @MockitoBean
    private RagIngestionService ragIngestionService;

    @MockitoBean
    private RagRetrievalService ragRetrievalService;

    @MockitoBean
    private RagKnowledgeGraphService ragKnowledgeGraphService;

    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class TestApplication {
    }

    @Test
    void shouldAllowDocumentListWithRagDocumentPermission() throws Exception {
        when(ragDocumentService.list(null)).thenReturn(List.of());

        mockMvc.perform(get("/api/rag/documents")
                        .with(authority("rag:document:manage")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
    }

    @Test
    void shouldRejectDocumentListWithOnlyUserManagePermission() throws Exception {
        mockMvc.perform(get("/api/rag/documents")
                        .with(authority("user:auth:manage")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value("A0312"));

        verifyNoInteractions(ragDocumentService);
    }

    @Test
    void shouldReturnStructuredBadGatewayWhenQdrantRequestFails() throws Exception {
        when(ragDocumentService.list(null))
                .thenThrow(ExternalServiceException.httpFailure("Qdrant", 404));

        mockMvc.perform(get("/api/rag/documents")
                        .with(authority("rag:document:manage")))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value("C0100"))
                .andExpect(jsonPath("$.errorMessage")
                        .value("Qdrant collection 不存在或配置不匹配"));
    }

    @Test
    void shouldProtectChunkPreviewWithDocumentPermission() throws Exception {
        // 没带访问令牌：资源服务器在进控制器之前拒绝（401，A0220）；带令牌但缺权限才是 403。
        mockMvc.perform(get("/api/rag/documents/doc-1/chunks"))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("A0220"));
        mockMvc.perform(get("/api/rag/documents/doc-1/chunks")
                        .with(authority("rag:retrieval:use")))
                .andExpect(status().isForbidden());
        verifyNoInteractions(ragDocumentService);
        when(ragDocumentService.chunks("doc-1",20,null)).thenReturn(
                new com.kellen.rag.entity.vo.RagChunkPageVO("doc-1",List.of(),null));
        mockMvc.perform(get("/api/rag/documents/doc-1/chunks")
                        .with(authority("rag:document:manage")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.documentId").value("doc-1"));
    }

    @Test
    void anUploadReturnsItsTaskBeforeTheFileIsProcessed() throws Exception {
        when(ragIngestionService.submit(any(), eq("kb"), isNull(), eq("指南"))).thenReturn(waitingTask());

        mockMvc.perform(multipart("/api/rag/documents")
                        .file(new MockMultipartFile("file", "量表.xlsx", null, new byte[]{1}))
                        .param("knowledgeBase", "kb").param("title", "指南")
                        .with(authority("rag:document:manage")))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.id").value("task-1"))
                .andExpect(jsonPath("$.data.status").value("WAITING"))
                .andExpect(jsonPath("$.data.stage").value("EMBED"))
                .andExpect(jsonPath("$.data.waitReason").value("RATE_LIMITED"))
                .andExpect(jsonPath("$.data.nextRunAt").value("2026-12-29T07:01:00Z"));
    }

    @Test
    void ingestionTasksNeedTheDocumentPermission() throws Exception {
        String path = "/api/rag/documents/ingestions";
        mockMvc.perform(get(path)).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("A0220"));
        for (var request : List.of(get(path), get(path + "/task-1"), post(path + "/task-1/retries"), delete(path + "/task-1"))) {
            mockMvc.perform(request.with(authority("rag:graph:view")))
                    .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("A0312"));
        }
        verifyNoInteractions(ragIngestionService);

        when(ragIngestionService.list("kb", null)).thenReturn(List.of(waitingTask()));
        when(ragIngestionService.dismiss("task-1")).thenReturn(true);
        mockMvc.perform(get(path).param("knowledgeBase", "kb").with(authority("rag:document:manage")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].sourceName").value("量表.xlsx"));
        mockMvc.perform(delete(path + "/task-1").with(authority("rag:document:manage")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").value(true));
    }

    @Test
    void ingestionProblemsReachThePageAsTheyAre() throws Exception {
        when(ragIngestionService.submit(any(), any(), any(), any())).thenThrow(new DocumentRejectedException("上传文件为空"));
        when(ragIngestionService.get("gone")).thenThrow(new IngestionTaskNotFoundException());
        when(ragIngestionService.retry("busy")).thenThrow(new IngestionTaskConflictException());

        mockMvc.perform(multipart("/api/rag/documents").file(new MockMultipartFile("file", "a.xlsx", null, new byte[]{1}))
                        .with(authority("rag:document:manage")))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("A0400"))
                .andExpect(jsonPath("$.errorMessage").value("上传文件为空"));
        mockMvc.perform(get("/api/rag/documents/ingestions/gone").with(authority("rag:document:manage")))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("A0400"))
                .andExpect(jsonPath("$.errorMessage").value("找不到这条上传任务，可能已经放弃或过期清理"));
        mockMvc.perform(post("/api/rag/documents/ingestions/busy/retries").with(authority("rag:document:manage")))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("A0400"))
                .andExpect(jsonPath("$.errorMessage").value("这条任务现在不能重试，请刷新后再看"));
    }

    private static RagIngestionTaskVO waitingTask() {
        return new RagIngestionTaskVO("task-1", "kb", "量表.xlsx", 1, "a".repeat(64), "指南", "guide", "doc-1", 1,
                RagIngestionStatus.WAITING, RagIngestionStage.EMBED, false, false, 10, 25, RagIngestionWaitReason.RATE_LIMITED,
                "2026-12-29T07:01:00Z", null, null, false, "2026-12-29T07:00:00Z", "2026-12-29T07:00:10Z", null);
    }

    @Test
    void shouldAllowRetrievalWithRagRetrievalPermission() throws Exception {
        when(ragRetrievalService.retrieve(org.mockito.ArgumentMatchers.any()))
                .thenReturn(new RagRetrievalRpcDTO());

        mockMvc.perform(post("/api/rag/retrievals")
                        .with(authority("rag:retrieval:use"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "query": "结构化知识查询"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
    }

    @Test
    void shouldRejectRetrievalWithoutRagRetrievalPermission() throws Exception {
        mockMvc.perform(post("/api/rag/retrievals")
                        .with(authority("rag:document:manage"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "query": "结构化知识查询"
                                }
                                """))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value("A0312"));

        verifyNoInteractions(ragRetrievalService);
    }

    /** 真实 MVC/Jackson 绑定失败必须在进入检索服务前返回固定、脱敏的客户端错误。 */
    @ParameterizedTest
    @ValueSource(strings = {"{\"query\":\"SYNTHETIC_JSON_BODY_NOT_FOR_LOGS", "{\"query\":", "[]"})
    void shouldReturnBadRequestForUnreadableRetrievalJsonWithoutCallingService(String body) throws Exception {
        // utils 1.6.8 起由公共 ApiExceptionHandler 统一处理请求体解析失败，日志来自它。
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(com.kellen.utils.exception.ApiExceptionHandler.class);
        var captured = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        captured.start();
        logger.addAppender(captured);
        try {
            var result = mockMvc.perform(post("/api/rag/retrievals")
                            .with(authority("rag:retrieval:use"))
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andReturn();
            // 先确认生产MVC实际抛出的外层异常，不能只根据最深层JSON解析cause猜映射。
            assertThat(result.getResolvedException()).isExactlyInstanceOf(HttpMessageNotReadableException.class);
            assertThat(result.getResponse().getStatus()).isEqualTo(400);
            var json = tools.jackson.databind.json.JsonMapper.builder().build()
                    .readTree(result.getResponse().getContentAsString());
            assertThat(json.path("success").asBoolean()).isFalse();
            assertThat(json.path("code").asString()).isEqualTo("A0400");
            assertThat(json.path("errorMessage").asString()).isEqualTo("请求体 JSON 格式不正确");
            assertThat(result.getResponse().getContentAsString())
                    .doesNotContain("SYNTHETIC_JSON_BODY", "UnexpectedEndOfInputException", "HttpMessageNotReadableException");
            assertThat(captured.list).isNotEmpty().allSatisfy(event -> {
                assertThat(event.getThrowableProxy()).isNull();
                assertThat(event.getFormattedMessage()).doesNotContain("SYNTHETIC_JSON_BODY", body);
                // 日志参数只有接口路径、状态码与异常类名，不能带出请求体。
                assertThat(event.getArgumentArray()).isNotNull()
                        .noneSatisfy(argument -> assertThat(String.valueOf(argument)).contains("SYNTHETIC_JSON_BODY"));
            });
            verifyNoInteractions(ragRetrievalService);
        } finally {
            logger.detachAppender(captured);
            captured.stop();
        }
    }

    @Test
    void shouldKeepUnexpectedRetrievalFailuresAsSafeServerErrors() throws Exception {
        when(ragRetrievalService.retrieve(org.mockito.ArgumentMatchers.any()))
                .thenThrow(new IllegalStateException("SYNTHETIC_INTERNAL_ONLY"));
        var result = mockMvc.perform(post("/api/rag/retrievals")
                        .with(authority("rag:retrieval:use"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"query\":\"synthetic\"}"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorMessage").value("系统处理失败，请查看服务日志"))
                .andReturn();
        assertThat(result.getResponse().getContentAsString()).doesNotContain("SYNTHETIC_INTERNAL_ONLY");
    }

    @Test
    void shouldAllowGraphQueryWithViewPermission() throws Exception {
        when(ragKnowledgeGraphService.query(null, null, null, null, null))
                .thenReturn(new com.kellen.rag.entity.vo.RagKnowledgeGraphVO(
                        "general-knowledge", "OVERVIEW", 0, 0, false,
                        java.util.Map.of(), java.util.Map.of(), List.of(), List.of()));

        mockMvc.perform(get("/api/rag/graphs")
                        .with(authority("rag:graph:view")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
    }

    @Test
    void shouldRejectGraphQueryWithOnlyDocumentPermission() throws Exception {
        mockMvc.perform(get("/api/rag/graphs")
                        .with(authority("rag:document:manage")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("A0312"));

        verifyNoInteractions(ragKnowledgeGraphService);
    }

    @Test
    void shouldRequireManagePermissionForGraphSync() throws Exception {
        mockMvc.perform(post("/api/rag/graphs/sync")
                        .with(authority("rag:graph:view")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("A0312"));

        verifyNoInteractions(ragKnowledgeGraphService);
    }

    @Test
    void shouldAllowGraphSyncWithManagePermission() throws Exception {
        when(ragKnowledgeGraphService.sync(null))
                .thenReturn(new com.kellen.rag.entity.vo.RagGraphSyncVO("general-knowledge", 1, 12, 18));

        mockMvc.perform(post("/api/rag/graphs/sync")
                        .with(authority("rag:graph:manage")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.documentCount").value(1));
    }
}
