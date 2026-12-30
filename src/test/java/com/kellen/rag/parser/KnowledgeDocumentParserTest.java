package com.kellen.rag.parser;

import com.kellen.rag.client.RagEngineClient;
import com.kellen.rag.config.RagVectorProperties;
import com.kellen.rag.exception.DocumentRejectedException;
import com.kellen.rag.model.KnowledgeChunkDraft;
import com.kellen.rag.model.ParsedKnowledgeDocument;
import org.apache.poi.ss.usermodel.SheetVisibility;
import org.apache.poi.xssf.usermodel.XSSFCell;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTRow;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTbl;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTc;

import java.io.ByteArrayOutputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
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

    /** 冒号不拆：“序号：1，…”拆开会被当成只有序号不同的重复行，时间、网址也会断开。 */
    @Test
    void keepsEveryRowOfASheetWithOnlyOneColumn() throws Exception {
        assertThat(contents("a.xlsx", sheet(List.of("序号：1，每天测血压"), List.of(), List.of("08:30 交班")))).containsExactly(
                "文档: 护理\n位置: 清单 / 第1行\n段落语义与内容:\n- 内容: 序号：1，每天测血压",
                "文档: 护理\n位置: 清单 / 第3行\n段落语义与内容:\n- 内容: 08:30 交班");
    }

    /** 下面没有记录的就不是表头：清单末尾的落款、Word 里只有一行的表。 */
    @Test
    void keepsAHeaderThatHasNothingBelowIt() throws Exception {
        assertThat(contents("a.xlsx", sheet(List.of("每天测血压"), List.of("审核人", "", "李四"), List.of("")))).containsExactly(
                "文档: 护理\n位置: 清单 / 第1行\n段落语义与内容:\n- 内容: 每天测血压",
                "文档: 护理\n位置: 清单 / 第2行\n表头语义与记录:\n- 列1: 审核人\n- 列3: 李四");
        assertThat(contents("a.docx", word(document -> {
            document.createParagraph().createRun().setText("排班说明");
            nest(document.getDocument().getBody().addNewTbl(), List.of(List.of("编制：张三", "审核：李四")));
        }))).endsWith("文档: 护理\n位置: 正文 / 表1第1行\n表头语义与记录:\n- 列1: 编制：张三\n- 列2: 审核：李四");
    }

    @Test
    void aFileWithNothingButHeadersIsEmpty() throws Exception {
        byte[] workbook = sheet(List.of("名称", "数量"));
        byte[] document = word(content -> nest(content.getDocument().getBody().addNewTbl(), List.of(List.of("名称", "数量"))));

        for (byte[] file : List.of(workbook, document)) {
            assertThatThrownBy(() -> contents(file == workbook ? "a.xlsx" : "a.docx", file))
                    .isInstanceOf(DocumentRejectedException.class).hasMessage("文档没有可向量化的有效内容");
        }
    }

    @Test
    void readsEachSheetOnItsOwn() throws Exception {
        RagVectorProperties properties = new RagVectorProperties();
        properties.setMaxRows(2);
        KnowledgeDocumentParser small = new KnowledgeDocumentParser(properties, mock(RagEngineClient.class));

        List<KnowledgeChunkDraft> chunks = small.parse("a.xlsx", "护理", book(workbook -> {
            fill(workbook.createSheet("量表"), List.of(List.of("名称", "数量"), List.of("甲", "1"), List.of("乙", "2")));
            fill(workbook.createSheet("人员"), List.of(List.of("姓名", "班次"), List.of("丙", "早"), List.of("丁", "晚")));
            workbook.createSheet("Sheet3"); // 新建工作簿常带的空表
        })).chunks();

        assertThat(chunks).as("各自不超限就都收").hasSize(4);
        assertThat(chunks.getLast().content()).as("表头各用各的")
                .isEqualTo("文档: 护理\n位置: 人员 / 第3行\n表头语义与记录:\n- 姓名: 丁\n- 班次: 晚");
    }

    /** 藏起来的工作表常常是下拉框的选项，一行一个词，收进来只会混进检索结果。 */
    @Test
    void leavesOutTheDropDownOptionsKeptInHiddenSheets() throws Exception {
        assertThat(contents("a.xlsx", book(workbook -> {
            fill(workbook.createSheet("清单"), List.of(List.of("每天测血压")));
            fill(workbook.createSheet("选项"), List.of(List.of("内科"), List.of("外科")));
            fill(workbook.createSheet("字典"), List.of(List.of("说明"), List.of("名称", "数量"), List.of("甲", "2"), List.of("乙")));
            workbook.setSheetHidden(1, true);
            workbook.setSheetVisibility(2, SheetVisibility.VERY_HIDDEN);
        }))).containsExactly(
                "文档: 护理\n位置: 清单 / 第1行\n段落语义与内容:\n- 内容: 每天测血压",
                "文档: 护理\n位置: 字典 / 第3行\n表头语义与记录:\n- 名称: 甲\n- 数量: 2",
                "文档: 护理\n位置: 字典 / 第4行\n表头语义与记录:\n- 名称: 乙");
    }

    @Test
    void keepsTheNotesAboveTheHeaderHoweverManyThereAre() throws Exception {
        List<List<String>> rows = new ArrayList<>();
        for (int line = 1; line <= 30; line++) {
            rows.add(List.of("说明" + line));
        }
        rows.add(List.of("名称", "数量"));
        rows.add(List.of("甲", "2"));

        List<String> contents = contents("a.xlsx", sheet(rows));

        assertThat(contents).hasSize(31);
        assertThat(contents.getFirst()).endsWith("- 内容: 说明1");
        assertThat(contents.getLast()).isEqualTo("文档: 护理\n位置: 清单 / 第32行\n表头语义与记录:\n- 名称: 甲\n- 数量: 2");
    }

    @Test
    void keepsCellsThatStandOutsideTheHeader() throws Exception {
        assertThat(contents("a.xlsx", sheet(List.of("名称", "", "数量"), List.of("甲", "备用", "2", "", "旁注")))).containsExactly(
                "文档: 护理\n位置: 清单 / 第2行\n表头语义与记录:\n- 名称: 甲\n- 列2: 备用\n- 数量: 2\n- 列5: 旁注");
    }

    /** 超出上限的整份不收：只收前面一部分，用户会以为全在里面。 */
    @Test
    void refusesASheetWithTooManyRowsInsteadOfCuttingItOff() throws Exception {
        RagVectorProperties properties = new RagVectorProperties();
        properties.setMaxRows(3);
        KnowledgeDocumentParser small = new KnowledgeDocumentParser(properties, mock(RagEngineClient.class));
        List<List<String>> rows = new ArrayList<>(List.of(List.of("名称", "数量"), List.of("甲", "1"),
                List.of(), List.of(), List.of(), List.of("乙", "2"), List.of("丙", "3"), List.of("", "")));
        assertThat(small.parse("a.xlsx", null, sheet(rows)).chunks()).as("空行不算").hasSize(3);

        rows.add(List.of("丁", "4"));

        assertThatThrownBy(() -> small.parse("a.xlsx", null, sheet(rows))).isInstanceOf(DocumentRejectedException.class)
                .hasMessage("工作表“清单”有字的行超过 3 行，请拆成几份再传");
        assertThatThrownBy(() -> small.parse("a.xlsx", null, book(workbook -> {
            workbook.createSheet("封面");
            fill(workbook.createSheet("字典"), rows);
            workbook.setSheetHidden(1, true);
        }))).as("用户在 Excel 里看不到它，要说明").hasMessage("隐藏的工作表“字典”有字的行超过 3 行，请拆成几份再传");
    }

    @Test
    void refusesASheetWithTooManyColumnsInsteadOfCuttingItOff() throws Exception {
        List<String> widest = new ArrayList<>(Collections.nCopies(99, ""));
        widest.addFirst("甲");
        widest.set(99, "最后一列");
        List<String> formatted = new ArrayList<>(widest);
        formatted.addAll(Collections.nCopies(50, ""));
        assertThat(contents("a.xlsx", sheet(List.of("名称", "数量"), formatted)).getFirst()).as("只有格式的空格子不算")
                .endsWith("- 列100: 最后一列");

        List<String> tooWide = new ArrayList<>(widest);
        tooWide.add("放不下");

        assertThatThrownBy(() -> contents("a.xlsx", sheet(List.of("名称", "数量"), tooWide)))
                .isInstanceOf(DocumentRejectedException.class).hasMessage("工作表“清单”的 CW2 超出了 100 列，请拆成几张表再传");
        assertThat(contents("a.docx", word(document -> table(document, 2, 100)))).hasSize(1);
        assertThatThrownBy(() -> contents("a.docx", word(document -> table(document, 2, 101))))
                .isInstanceOf(DocumentRejectedException.class).hasMessage("表1第1行超过 100 列，请拆成几张表再传");
    }

    private static void table(XWPFDocument document, int rows, int columns) {
        nest(document.getDocument().getBody().addNewTbl(), Collections.nCopies(rows, Collections.nCopies(columns, "值")));
    }

    @Test
    void keepsWordTablesTheSameWay() throws Exception {
        try (XWPFDocument word = new XWPFDocument(); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            word.createTable(1, 1).getRow(0).getCell(0).setText("注意：每两小时翻身一次");
            var table = word.createTable(2, 2);
            table.getRow(0).getCell(0).setText("名称");
            table.getRow(0).getCell(1).setText("用途");
            table.getRow(1).getCell(0).setText("气垫");
            table.getRow(1).getCell(1).setText("减压");
            table.getRow(1).createCell().setText("备用");
            word.write(output);

            assertThat(contents("a.docx", output.toByteArray())).containsExactly(
                    "文档: 护理\n位置: 正文 / 表1第1行\n段落语义与内容:\n- 内容: 注意：每两小时翻身一次",
                    "文档: 护理\n位置: 正文 / 表2第2行\n表头语义与记录:\n- 名称: 气垫\n- 用途: 减压\n- 列3: 备用");
        }
    }

    /** 整篇套在一个外框表里很常见，套着的表要接着读；一格里分几段写的，段与段要分得开。 */
    @Test
    void readsTheTablesInsideWordCellsToo() throws Exception {
        assertThat(contents("a.docx", word(document -> {
            CTTc frame = document.createTable(1, 1).getRow(0).getCell(0).getCTTc();
            frame.getPArray(0).addNewR().addNewT().setStringValue("每两小时翻身");
            frame.addNewP().addNewR().addNewT().setStringValue("保持床单平整");
            CTTbl inner = frame.addNewTbl();
            nest(inner, List.of(List.of("名称", "用途"), List.of("气垫", "减压")));
            nest(inner.getTrArray(1).getTcArray(1).addNewTbl(), List.of(List.of("充气时间")));
        }))).containsExactly(
                "文档: 护理\n位置: 正文 / 表1第1行\n段落语义与内容:\n- 内容: 每两小时翻身；保持床单平整",
                "文档: 护理\n位置: 正文 / 表2第2行\n表头语义与记录:\n- 名称: 气垫\n- 用途: 减压",
                "文档: 护理\n位置: 正文 / 表3第1行\n段落语义与内容:\n- 内容: 充气时间");
    }

    @Test
    void refusesWordFilesWithTooManyRecords() throws Exception {
        RagVectorProperties properties = new RagVectorProperties();
        properties.setMaxRows(2);
        KnowledgeDocumentParser small = new KnowledgeDocumentParser(properties, mock(RagEngineClient.class));
        assertThat(small.parse("a.docx", null, word(1, 1)).chunks()).hasSize(2);

        for (byte[] file : List.of(word(3, 0), word(1, 2))) {
            assertThatThrownBy(() -> small.parse("a.docx", null, file)).isInstanceOf(DocumentRejectedException.class)
                    .hasMessage("Word 文档超过 2 段（表格每行算一段），请拆成几份再传");
        }
    }

    /** 若干个段落，后面跟一张只有一列的表。 */
    private static byte[] word(int paragraphs, int rows) throws Exception {
        try (XWPFDocument word = new XWPFDocument(); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            for (int number = 1; number <= paragraphs; number++) {
                word.createParagraph().createRun().setText("第" + number + "段");
            }
            var table = word.createTable(rows + 1, 1); // 第一行空着，不算
            for (int number = 1; number <= rows; number++) {
                table.getRow(number).getCell(0).setText("第" + number + "行");
            }
            word.write(output);
            return output.toByteArray();
        }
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
                .isInstanceOf(DocumentRejectedException.class).hasMessage("工作表“表”的 B2 是算不出来的公式，请把公式粘贴成数值再传")
                .hasCauseInstanceOf(Exception.class);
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

    private List<String> contents(String name, byte[] file) {
        return parser.parse(name, "护理", file).chunks().stream().map(KnowledgeChunkDraft::content).toList();
    }

    @SafeVarargs
    private static byte[] sheet(List<String>... rows) throws Exception {
        return sheet(List.of(rows));
    }

    /** 名叫“清单”的一张表。 */
    private static byte[] sheet(List<List<String>> rows) throws Exception {
        return book(workbook -> fill(workbook.createSheet("清单"), rows));
    }

    private static byte[] book(Consumer<XSSFWorkbook> content) throws Exception {
        try (XSSFWorkbook workbook = new XSSFWorkbook(); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            content.accept(workbook);
            workbook.write(output);
            return output.toByteArray();
        }
    }

    /** 空串也建格子，就像只设了格式。 */
    private static void fill(XSSFSheet sheet, List<List<String>> rows) {
        for (int number = 0; number < rows.size(); number++) {
            var row = sheet.createRow(number);
            for (int column = 0; column < rows.get(number).size(); column++) {
                row.createCell(column).setCellValue(rows.get(number).get(column));
            }
        }
    }

    private static byte[] word(Consumer<XWPFDocument> content) throws Exception {
        try (XWPFDocument document = new XWPFDocument(); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            content.accept(document);
            document.write(output);
            return output.toByteArray();
        }
    }

    private static void nest(CTTbl table, List<List<String>> rows) {
        for (List<String> texts : rows) {
            CTRow row = table.addNewTr();
            texts.forEach(text -> row.addNewTc().addNewP().addNewR().addNewT().setStringValue(text));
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
