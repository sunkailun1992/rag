package com.kellen.rag.entity.vo;

/**
 * 图谱里跳过的一条内容：抽了几次都不合格，图谱照常生成，只缺它的关系。
 *
 * @param sourceName    文件名
 * @param sourceLocator 在文件里的位置，如“第12行”
 * @param reason        固定原因码
 */
public record GraphSkippedSourceVO(String sourceName, String sourceLocator, String reason) {
}
