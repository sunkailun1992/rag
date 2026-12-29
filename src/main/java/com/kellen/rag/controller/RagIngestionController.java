package com.kellen.rag.controller;

import com.kellen.rag.entity.vo.RagIngestionTaskVO;
import com.kellen.rag.service.RagIngestionService;
import com.kellen.utils.response.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 上传之后的处理进度、重试与放弃。
 */
@RestController
@RequestMapping("/api/rag/documents/ingestions")
@PreAuthorize("hasAuthority('rag:document:manage')")
@Tag(name = "RAG 文档处理进度", description = "上传的文件在后台处理，这里查进度、重试或放弃，仅限当前租户")
public class RagIngestionController {

    private final RagIngestionService ragIngestionService;

    public RagIngestionController(RagIngestionService ragIngestionService) {
        this.ragIngestionService = ragIngestionService;
    }

    @GetMapping
    @Operation(summary = "查询处理任务", description = "新的在前。不带文件指纹时返回处理中的、失败的，以及做完了但图谱缺行、还没收起的，不带知识库就是全部知识库的；带了文件指纹返回这份文件最近的一条，已完成的也算")
    public ApiResponse<List<RagIngestionTaskVO>> list(@RequestParam(required = false) String knowledgeBase,
                                                      @RequestParam(required = false) String fileSha256) {
        return ApiResponse.success(ragIngestionService.list(knowledgeBase, fileSha256));
    }

    @GetMapping("/{id}")
    @Operation(summary = "查询一条处理任务", description = "不存在或已放弃返回 404")
    public ApiResponse<RagIngestionTaskVO> get(@PathVariable String id) {
        return ApiResponse.success(ragIngestionService.get(id));
    }

    @PostMapping("/{id}/retries")
    @Operation(summary = "重试失败的任务", description = "从断点接着做；只有图谱没建成的只重做图谱。现在不能重试返回 409")
    public ApiResponse<RagIngestionTaskVO> retry(@PathVariable String id) {
        return ApiResponse.success(ragIngestionService.retry(id));
    }

    @DeleteMapping("/{id}")
    @Operation(summary = "放弃处理任务", description = "停止处理并清掉没启用的切片；已启用的文档不受影响，已完成的任务只是不再列出")
    public ApiResponse<Boolean> dismiss(@PathVariable String id) {
        return ApiResponse.success(ragIngestionService.dismiss(id));
    }
}
