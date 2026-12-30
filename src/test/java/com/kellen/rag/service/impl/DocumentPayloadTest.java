package com.kellen.rag.service.impl;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

/** 没填编码时生成的编码。同名文档靠它认出是同一份，算法一变，已经入库的就接不上了，所以期望值都写死。 */
class DocumentPayloadTest {

    @ParameterizedTest
    @CsvSource({
            "护理指南, doc-71f5e3f47e74",
            "护理指南 2024, 2024-4ea615860ff4",
            "营养指南 2024, 2024-8be714140f3c",
            "'ＣＧＡ 量表（V2）', cga-v2-6866ea1cea48",
            "Care-Guide, care-guide-f4ca3c0e2172",
            "care guide, care-guide-5737e21b7020"})
    void aGeneratedCodeIsReadableAndDiffersWheneverTheTitleDoes(String title, String code) {
        assertThat(DocumentPayload.generatedCode(title)).isEqualTo(code);
    }

    @ParameterizedTest
    @CsvSource({
            "护理指南, doc-71f5e3f47e74",
            "护理指南 2024, 2024",
            "营养指南 2024, 2024",
            "'ＣＧＡ 量表（V2）', cga-v2"})
    void theOldStyleOnlyKeptLettersAndDigits(String title, String code) {
        assertThat(DocumentPayload.legacyCode(title)).isEqualTo(code);
    }

    @Test
    void theLongestTitleStillGivesACodeThatFits() {
        String title = "x".repeat(255);

        String code = DocumentPayload.generatedCode(title);

        assertThat(DocumentPayload.safeCode(null, code, "文档编码")).isEqualTo(code).hasSize(61);
        assertThat(DocumentPayload.legacyCode(title)).isEqualTo("x".repeat(48));
        assertThat(DocumentPayload.generatedCode(title + "y")).as("前 48 位一样也分得开").isNotEqualTo(code);
    }
}
