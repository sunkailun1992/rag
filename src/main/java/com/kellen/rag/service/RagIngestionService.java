package com.kellen.rag.service;

import com.kellen.rag.entity.vo.RagIngestionTaskVO;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;

/**
 * 知识文档上传与后台处理进度。上传只把文件存成任务就返回，解析、写入向量和生成图谱都在后台做。
 */
public interface RagIngestionService {

    /**
     * 收下一份文件。同一知识库里同一份文件还没处理完的，返回那一条；上次失败的，从断点接着做；改了标题或编码的，从头来。
     *
     * @return 任务当前的样子
     */
    RagIngestionTaskVO submit(MultipartFile file, String knowledgeBase, String documentCode, String title);

    /**
     * 查任务，新的在前。
     *
     * @param knowledgeBase 知识库编码；没填时列任务不限知识库，按文件找用缺省库（上传时没填也是进缺省库）
     * @param fileSha256    文件的 SHA-256；填了就只给这份文件最近的一条，已完成的也算；没填给处理中的、失败的，以及做完了但图谱缺行、还没收起的
     */
    List<RagIngestionTaskVO> list(String knowledgeBase, String fileSha256);

    RagIngestionTaskVO get(String id);

    /** 失败的任务接着做；文档已启用、只是图谱没建成的，只重做图谱。 */
    RagIngestionTaskVO retry(String id);

    /** 放弃：停止处理，清掉没启用的切片。已启用的文档不受影响。 */
    boolean dismiss(String id);
}
