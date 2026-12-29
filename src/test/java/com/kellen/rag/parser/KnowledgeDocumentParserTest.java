package com.kellen.rag.parser;

import com.kellen.rag.client.RagEngineClient;
import com.kellen.rag.config.RagVectorProperties;
import com.kellen.rag.exception.DocumentRejectedException;
import com.kellen.rag.model.ParsedKnowledgeDocument;
import org.apache.poi.xssf.usermodel.XSSFCell;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.ByteArrayOutputStream;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

/**
 * XLSX 结构化切片契约测试。
 */
class KnowledgeDocumentParserTest {

    private final KnowledgeDocumentParser parser =
            new KnowledgeDocumentParser(new RagVectorProperties(), mock(RagEngineClient.class));

    @Test
    void shouldRepeatCompleteHeaderSemanticsForEveryDataRow() throws Exception {
        byte[] workbook = workbook();

        ParsedKnowledgeDocument document =
                parser.parse("structured-knowledge.xlsx", "结构化知识", workbook);

        assertThat(document.sourceType()).isEqualTo("xlsx");
        assertThat(document.chunks()).hasSize(2);
        assertThat(document.chunks())
                .allSatisfy(chunk -> assertThat(chunk.content())
                        .contains("表头语义与记录:")
                        .contains("- 分类:")
                        .contains("- 等级:")
                        .contains("- 建议:"));
        assertThat(document.chunks().get(0).content()).contains("- 分类: A", "- 建议: 建议一");
        assertThat(document.chunks().get(1).content()).contains("- 分类: B", "- 建议: 建议二");
    }

    @Test
    void shouldRejectUnsupportedExtensionEvenWhenContentIsAnOfficeArchive() throws Exception {
        assertThatThrownBy(() -> parser.parse("structured-knowledge.txt", null, workbook()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("xlsx");
    }

    @Test
    void shouldParseDocxParagraphsAndTablesWithSourceLocations() throws Exception {
        byte[] bytes;
        try (XWPFDocument word = new XWPFDocument();
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            var heading = word.createParagraph();
            heading.setStyle("Heading1");
            heading.createRun().setText("部署指南");
            word.createParagraph().createRun().setText("重试策略：使用指数退避");
            var table = word.createTable(2, 2);
            table.getRow(0).getCell(0).setText("名称");
            table.getRow(0).getCell(1).setText("用途");
            table.getRow(1).getCell(0).setText("索引");
            table.getRow(1).getCell(1).setText("可重建派生数据");
            word.write(output);
            bytes = output.toByteArray();
        }
        var parsed = parser.parse("guide.docx", "技术指南", bytes);
        assertThat(parsed.sourceType()).isEqualTo("docx");
        assertThat(parsed.chunks()).hasSize(2);
        assertThat(parsed.chunks().get(0).content()).contains("部署指南", "重试策略: 使用指数退避");
        assertThat(parsed.chunks().get(1).content()).contains("表1第2行", "名称: 索引", "用途: 可重建派生数据");
    }

    @Test
    void shouldRejectSpreadsheetMasqueradingAsWord() throws Exception {
        assertThatThrownBy(() -> parser.parse("guide.docx", null, workbook()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void tellsWhatTheFileWillBeCalledWithoutParsingIt() throws Exception {
        assertThat(parser.check("某目录/量表.XLSX", " ", workbook()))
                .isEqualTo(new KnowledgeDocumentParser.AcceptedFile("量表.XLSX", "xlsx", "量表"));
        assertThat(parser.check("量表.xlsx", " 护理指南 ", workbook()).title()).isEqualTo("护理指南");
        assertThat(parser.check("scan.pdf", null, "%PDF-1.7".getBytes()).extension()).isEqualTo("pdf");
        assertThat(parser.check("photo.jpeg", null, new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 0}).extension())
                .isEqualTo("jpeg");
    }

    @ParameterizedTest
    @CsvSource({
            "'', 缺少文件名",
            "/, 文件名不合法",
            ".xlsx, '文档标题不能为空，最多 255 个字'",
            "量表.pdf, 文件内容与扩展名不一致，请检查是不是改过扩展名",
            "量表.png, 文件内容与扩展名不一致，请检查是不是改过扩展名",
            "量表.jpg, 文件内容与扩展名不一致，请检查是不是改过扩展名",
            "量表.xls, 'RAG 知识库接收 xlsx、docx、pdf、png、jpg 或 jpeg 文档'"})
    void saysWhyAFileCannotBeAccepted(String name, String reason) throws Exception {
        byte[] workbook = workbook();
        assertThatThrownBy(() -> parser.check(name, null, workbook)).isInstanceOf(DocumentRejectedException.class)
                .hasMessage(reason);
    }

    /** 名字和标题要存进表里，存不下、存不进的当场拒绝。 */
    @Test
    void refusesNamesAndTitlesThatCannotBeStored() throws Exception {
        byte[] workbook = workbook();
        for (String name : List.of("名".repeat(251) + ".xlsx", "量\0表.xlsx")) {
            assertThatThrownBy(() -> parser.check(name, null, workbook)).isInstanceOf(DocumentRejectedException.class)
                    .hasMessage("文件名不合法");
        }
        for (String title : List.of("题".repeat(256), "标\0题")) {
            assertThatThrownBy(() -> parser.check("a.xlsx", title, workbook)).isInstanceOf(DocumentRejectedException.class)
                    .hasMessageStartingWith("文档标题不能为空");
        }
    }

    @Test
    void refusesWhatNeedsTheEngineWhenTheEngineIsOff() {
        RagEngineClient engine = mock(RagEngineClient.class);
        doThrow(new DocumentRejectedException("没有启用")).when(engine).requireParseEnabled();
        KnowledgeDocumentParser withoutEngine = new KnowledgeDocumentParser(new RagVectorProperties(), engine);

        assertThatThrownBy(() -> withoutEngine.check("scan.pdf", null, "%PDF-1.7".getBytes()))
                .isInstanceOf(DocumentRejectedException.class).hasMessage("没有启用");
    }

    @Test
    void refusesEmptyOversizedAndBrokenFiles() throws Exception {
        byte[] workbook = workbook();
        assertThatThrownBy(() -> parser.check("a.xlsx", null, new byte[0])).isInstanceOf(DocumentRejectedException.class)
                .hasMessage("上传文件为空");
        assertThatThrownBy(() -> parser.check("a.xlsx", null, "名称,建议".getBytes()))
                .isInstanceOf(DocumentRejectedException.class).hasMessage("Office 文档文件头不正确");
        byte[] cutOff = Arrays.copyOf(archive("xl/workbook.xml", "不是工作簿"), 50); // 条目头 45 字节，正文刚开始就断了
        assertThatThrownBy(() -> parser.check("a.xlsx", null, cutOff)).isInstanceOf(DocumentRejectedException.class)
                .hasMessage("文档结构无法解析，请检查文件是否损坏");
        // 名字和头都对，里面坏了：上传时看不出来，处理时要给出能看懂的原因
        assertThatThrownBy(() -> parser.parse("a.xlsx", null, archive("xl/workbook.xml", "不是工作簿")))
                .isInstanceOf(DocumentRejectedException.class).hasMessage("文档结构无法解析，请检查文件是否损坏");

        RagVectorProperties small = new RagVectorProperties();
        small.setMaxFileBytes(workbook.length - 1);
        assertThatThrownBy(() -> new KnowledgeDocumentParser(small, null).check("a.xlsx", null, workbook))
                .isInstanceOf(DocumentRejectedException.class).hasMessage("上传文件超过大小限制");
    }

    /** 用户在 Excel 里看到的就是存着的结果；现算慢，还可能算得不一样。 */
    @Test
    void readsTheResultTheFileStoresForAFormula() throws Exception {
        assertThat(quantity(parser, cell -> cell.getCTCell().setV("7"))).isEqualTo("7");
        assertThat(quantity(parser, cell -> {
            cell.setCellFormula("IF(TRUE,\"\",1)");
            cell.getCTCell().setT(org.openxmlformats.schemas.spreadsheetml.x2006.main.STCellType.STR);
            cell.getCTCell().setV("");
        })).as("存着的结果就是空的").isNull();
    }

    /** 程序导出的表格常常只写公式不写结果，或者先占一个 0 再标明打开时重算；照着读就全成了 0。 */
    @Test
    void worksOutFormulasTheFileHasNoResultFor() throws Exception {
        assertThat(quantity(parser, cell -> { })).as("只写了公式").isEqualTo("2");
        assertThat(quantity(parser, cell -> cell.getCTCell().setV("0.0"))).as("POI 流式导出时先占的 0.0").isEqualTo("2");
        assertThat(quantity(parser, cell -> {
            cell.getCTCell().setV("0");
            cell.getSheet().getWorkbook().setForceFormulaRecalculation(true);
        })).as("标明了打开时要重算").isEqualTo("2");
    }

    @Test
    void refusesFormulasItCannotWorkOutAndSaysWhatToDo() {
        assertThatThrownBy(() -> quantity(parser, cell -> cell.getCTCell().getF().setStringValue("NOSUCHFUNCTION(1)")))
                .isInstanceOf(DocumentRejectedException.class).hasMessage("表格里有算不出来的公式，请把公式粘贴成数值再传").hasCauseInstanceOf(Exception.class);
    }

    /** 公式互相引用时可能要算几个小时，后面排着的文件都得等。 */
    @Test
    void givesUpOnFormulasThatTakeTooLong() throws Exception {
        long[] now = {0};
        LongSupplier jumping = () -> now[0] += Duration.ofSeconds(121).toNanos();
        KnowledgeDocumentParser slow = new KnowledgeDocumentParser(new RagVectorProperties(), mock(RagEngineClient.class), jumping);

        assertThatThrownBy(() -> quantity(slow, cell -> { })).isInstanceOf(DocumentRejectedException.class)
                .hasMessage("表格里的公式 2 分钟还没算完，请把公式粘贴成数值再传");
        assertThat(quantity(slow, cell -> cell.getCTCell().setV("7"))).as("不用算的不受影响").isEqualTo("7");
    }

    /** 一行数据，“数量”一栏是公式 1+1，存着的结果由用例定；返回解析出来的数量，这一栏是空的就返回空。 */
    private static String quantity(KnowledgeDocumentParser parser, Consumer<XSSFCell> stored) throws Exception {
        try (XSSFWorkbook workbook = new XSSFWorkbook(); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            var sheet = workbook.createSheet("表");
            var header = sheet.createRow(0);
            header.createCell(0).setCellValue("名称");
            header.createCell(1).setCellValue("数量");
            var row = sheet.createRow(1);
            row.createCell(0).setCellValue("甲");
            XSSFCell cell = row.createCell(1);
            cell.setCellFormula("1+1");
            stored.accept(cell);
            workbook.write(output);
            String content = parser.parse("a.xlsx", null, output.toByteArray()).chunks().getFirst().content();
            return content.lines().filter(line -> line.startsWith("- 数量: ")).map(line -> line.substring("- 数量: ".length()))
                    .findFirst().orElse(null);
        }
    }

    private static byte[] archive(String entry, String content) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(output)) {
            zip.putNextEntry(new ZipEntry(entry));
            zip.write(content.getBytes());
        }
        return output.toByteArray();
    }

    private byte[] workbook() throws Exception {
        try (XSSFWorkbook workbook = new XSSFWorkbook();
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            var sheet = workbook.createSheet("知识记录");
            var header = sheet.createRow(0);
            header.createCell(0).setCellValue("分类");
            header.createCell(1).setCellValue("等级");
            header.createCell(2).setCellValue("建议");

            var first = sheet.createRow(1);
            first.createCell(0).setCellValue("A");
            first.createCell(1).setCellValue("高");
            first.createCell(2).setCellValue("建议一");

            var second = sheet.createRow(2);
            second.createCell(0).setCellValue("B");
            second.createCell(1).setCellValue("中");
            second.createCell(2).setCellValue("建议二");

            workbook.write(output);
            return output.toByteArray();
        }
    }
}
