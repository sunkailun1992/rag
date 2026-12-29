package com.kellen.rag.service;

import com.kellen.rag.entity.vo.RagDocumentVO;
import com.kellen.rag.entity.vo.RagDocumentValidationVO;

import java.util.List;

/**
 * RAG 知识文档管理服务。上传见 {@link RagIngestionService}。
 */
public interface RagDocumentService {

    List<RagDocumentVO> list(String knowledgeBase);

    com.kellen.rag.entity.vo.RagChunkPageVO chunks(String documentId, int limit, String cursor);

    RagDocumentValidationVO validate(String documentId);

    boolean deactivate(String documentId);
}
