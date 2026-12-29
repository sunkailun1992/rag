package com.kellen.rag.parser;

import com.kellen.rag.config.RagVectorProperties;
import com.kellen.rag.client.RagEngineClient;
import com.kellen.rag.exception.DocumentRejectedException;
import com.kellen.rag.exception.ExternalServiceException;
import com.kellen.rag.model.KnowledgeChunkDraft;
import com.kellen.rag.model.ParsedKnowledgeDocument;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.FormulaEvaluator;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.xssf.usermodel.XSSFCell;
import org.apache.poi.xwpf.usermodel.IBodyElement;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFStyle;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.io.ByteArrayInputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 保持 Office 结构化规则，并将 PDF/图片交给有鉴权与资源限制的引擎。
 *
 * <p>XLSX 和 DOCX 表格按“表头 + 单行记录”切片，避免排班、量表、层级和措施失去列语义。
 * DOCX 正文按标题层级和段落切片；过长记录只按字段边界拆分，并为每个子片重复文档、
 * 章节和定位上下文。</p>
 */
@Component
public class KnowledgeDocumentParser {

    private static final int MAX_ZIP_ENTRIES = 10000;
    private static final int MAX_COLUMNS = 100;
    private static final long FORMULA_LIMIT_NANOS = Duration.ofMinutes(2).toNanos();
    private static final Pattern HEADING_STYLE = Pattern.compile("(?i)^(heading|标题)\\s*[1-9].*$");
    private static final int MAX_FIELD_NAME_CHARACTERS = 40;
    private static final int MAX_NAME_CHARACTERS = 255;
    private static final byte[] PDF_HEADER = {'%', 'P', 'D', 'F', '-'};
    private static final byte[] PNG_HEADER = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};
    private static final byte[] JPEG_HEADER = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF};

    private final RagVectorProperties properties;
    private final RagEngineClient engineClient;
    private final LongSupplier nanoTime;

    @Autowired
    public KnowledgeDocumentParser(RagVectorProperties properties, RagEngineClient engineClient) {
        this(properties, engineClient, System::nanoTime);
    }

    KnowledgeDocumentParser(RagVectorProperties properties, RagEngineClient engineClient, LongSupplier nanoTime) {
        this.engineClient = engineClient;
        this.properties = properties;
        this.nanoTime = nanoTime;
    }

    /** 文件大小能不能收；上传时先看这一条，再把内容读进内存。 */
    public void checkSize(long size) {
        if (size <= 0) {
            throw new DocumentRejectedException("上传文件为空");
        }
        if (size > properties.getMaxFileBytes()) {
            throw new DocumentRejectedException("上传文件超过大小限制");
        }
    }

    /**
     * 不解析内容，只核对文件能不能收，明显不能用的上传时就能当场说明。
     *
     * @param originalName 原始文件名
     * @param requestedTitle 页面指定标题，没填就用文件名
     * @param bytes 文件内容
     * @return 去掉路径的文件名、扩展名与定下来的标题
     */
    public AcceptedFile check(String originalName, String requestedTitle, byte[] bytes) {
        checkSize(bytes == null ? 0 : bytes.length);
        String sourceName = safeFileName(originalName);
        String extension = extension(sourceName);
        switch (extension) {
            case "xlsx" -> validateOfficeArchive(bytes, "xl/workbook.xml");
            case "docx" -> validateOfficeArchive(bytes, "word/document.xml");
            case "pdf" -> validateEngineFile(bytes, PDF_HEADER);
            case "png" -> validateEngineFile(bytes, PNG_HEADER);
            case "jpg", "jpeg" -> validateEngineFile(bytes, JPEG_HEADER);
            default -> throw new DocumentRejectedException("RAG 知识库接收 xlsx、docx、pdf、png、jpg 或 jpeg 文档");
        }
        String title = StringUtils.hasText(requestedTitle)
                ? requestedTitle.trim()
                : sourceName.substring(0, sourceName.length() - extension.length() - 1);
        if (!StringUtils.hasText(title) || title.length() > MAX_NAME_CHARACTERS || title.indexOf('\0') >= 0) {
            throw new DocumentRejectedException("文档标题不能为空，最多 " + MAX_NAME_CHARACTERS + " 个字");
        }
        return new AcceptedFile(sourceName, extension, title);
    }

    /**
     * 解析上传文档。
     *
     * @param originalName 原始文件名
     * @param requestedTitle 页面指定标题
     * @param bytes 文件内容
     * @return 结构化文档
     */
    public ParsedKnowledgeDocument parse(String originalName, String requestedTitle, byte[] bytes) {
        AcceptedFile file = check(originalName, requestedTitle, bytes);
        try {
            return switch (file.extension()) {
                case "xlsx" -> parseWorkbook(file.title(), file.sourceName(), bytes);
                case "docx" -> parseWordDocument(file.title(), file.sourceName(), bytes);
                default -> engineClient.parse(file.sourceName(), file.title(), file.extension(), bytes);
            };
        } catch (DocumentRejectedException | ExternalServiceException exception) {
            throw exception;
        } catch (Exception exception) {
            throw unreadable(exception);
        }
    }

    private static DocumentRejectedException unreadable(Exception cause) {
        return new DocumentRejectedException("文档结构无法解析，请检查文件是否损坏", cause);
    }

    private ParsedKnowledgeDocument parseWorkbook(String title, String sourceName, byte[] bytes) throws Exception {
        List<KnowledgeChunkDraft> chunks = new ArrayList<>();
        try (Workbook workbook = WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
            WorkbookCells cells = new WorkbookCells(workbook);
            for (int sheetIndex = 0; sheetIndex < workbook.getNumberOfSheets(); sheetIndex++) {
                Sheet sheet = workbook.getSheetAt(sheetIndex);
                int headerIndex = findHeaderRow(sheet, cells);
                if (headerIndex < 0) {
                    continue;
                }
                Row headerRow = sheet.getRow(headerIndex);
                int columnCount = Math.min(Math.max(headerRow.getLastCellNum(), 0), MAX_COLUMNS);
                List<String> headers = new ArrayList<>(columnCount);
                for (int column = 0; column < columnCount; column++) {
                    String header = cells.text(headerRow.getCell(column));
                    headers.add(StringUtils.hasText(header) ? header : "列" + (column + 1));
                }
                int lastRow = Math.min(sheet.getLastRowNum(), headerIndex + properties.getMaxRows());
                for (int rowIndex = headerIndex + 1; rowIndex <= lastRow; rowIndex++) {
                    Row row = sheet.getRow(rowIndex);
                    if (row == null) {
                        continue;
                    }
                    List<String> values = new ArrayList<>(columnCount);
                    boolean nonBlank = false;
                    for (int column = 0; column < columnCount; column++) {
                        String value = cells.text(row.getCell(column));
                        values.add(value);
                        nonBlank = nonBlank || StringUtils.hasText(value);
                    }
                    if (nonBlank) {
                        chunks.addAll(tableRowChunks(title, sheet.getSheetName(),
                                "第" + (rowIndex + 1) + "行", headers, values, "xlsx-row"));
                    }
                }
            }
        }
        return requireChunks(new ParsedKnowledgeDocument(title, sourceName, "xlsx", List.copyOf(chunks)));
    }

    private ParsedKnowledgeDocument parseWordDocument(String title, String sourceName, byte[] bytes)
            throws Exception {
        List<KnowledgeChunkDraft> chunks = new ArrayList<>();
        try (XWPFDocument document = new XWPFDocument(new ByteArrayInputStream(bytes))) {
            String section = "正文";
            int paragraphNumber = 0;
            int tableNumber = 0;
            int recordCount = 0;
            for (IBodyElement element : document.getBodyElements()) {
                if (element instanceof XWPFParagraph paragraph) {
                    String text = normalizeFieldText(paragraph.getText());
                    if (!StringUtils.hasText(text)) {
                        continue;
                    }
                    if (isHeading(document, paragraph)) {
                        section = text;
                        continue;
                    }
                    if (++recordCount > properties.getMaxRows()) {
                        throw new DocumentRejectedException("Word 文档超过最大可解析记录数");
                    }
                    paragraphNumber++;
                    String locator = "第" + paragraphNumber + "段";
                    Field field = paragraphField(text);
                    chunks.addAll(structuredFieldChunks(title, section, locator,
                            List.of(field), "docx-paragraph", "段落语义与内容"));
                    continue;
                }
                if (element instanceof XWPFTable table) {
                    tableNumber++;
                    List<XWPFTableRow> rows = table.getRows();
                    int headerIndex = findHeaderRow(rows);
                    if (headerIndex < 0) {
                        continue;
                    }
                    List<String> headers = wordHeaders(rows.get(headerIndex));
                    for (int rowIndex = headerIndex + 1; rowIndex < rows.size(); rowIndex++) {
                        List<String> values = wordValues(rows.get(rowIndex), headers.size());
                        if (values.stream().noneMatch(StringUtils::hasText)) {
                            continue;
                        }
                        if (++recordCount > properties.getMaxRows()) {
                            throw new DocumentRejectedException("Word 文档超过最大可解析记录数");
                        }
                        chunks.addAll(tableRowChunks(title, section,
                                "表" + tableNumber + "第" + (rowIndex + 1) + "行",
                                headers, values, "docx-table-row"));
                    }
                }
            }
        }
        return requireChunks(new ParsedKnowledgeDocument(title, sourceName, "docx", List.copyOf(chunks)));
    }

    private List<KnowledgeChunkDraft> tableRowChunks(String title, String section, String locator,
                                                     List<String> headers, List<String> values, String type) {
        List<Field> fields = new ArrayList<>();
        int count = Math.min(headers.size(), values.size());
        for (int index = 0; index < count; index++) {
            if (StringUtils.hasText(values.get(index))) {
                fields.add(new Field(normalizeFieldText(headers.get(index)),
                        normalizeFieldText(values.get(index))));
            }
        }
        return structuredFieldChunks(title, section, locator, fields, type, "表头语义与记录");
    }

    private List<KnowledgeChunkDraft> structuredFieldChunks(String title, String section,
                                                             String locator, List<Field> fields,
                                                             String type, String contentLabel) {
        String prefix = "文档: " + title + "\n位置: " + section + " / " + locator + "\n"
                + contentLabel + ":\n";
        List<KnowledgeChunkDraft> chunks = new ArrayList<>();
        StringBuilder current = new StringBuilder(prefix);
        int part = 1;
        for (Field item : fields) {
            String field = "- " + normalizeFieldName(item.name()) + ": " + item.value();
            if (current.length() + field.length() + 1 > properties.getMaxChunkCharacters()
                    && current.length() > prefix.length()) {
                chunks.add(new KnowledgeChunkDraft(type, section, locator + " / 片段" + part++, current.toString()));
                current = new StringBuilder(prefix);
            }
            if (field.length() + prefix.length() > properties.getMaxChunkCharacters()) {
                int available = Math.max(500, properties.getMaxChunkCharacters() - prefix.length() - 50);
                for (int offset = 0; offset < field.length(); offset += available) {
                    int end = Math.min(field.length(), offset + available);
                    chunks.add(new KnowledgeChunkDraft(type, section, locator + " / 片段" + part++,
                            prefix + field.substring(offset, end)));
                }
            } else {
                current.append(field).append('\n');
            }
        }
        if (current.length() > prefix.length()) {
            chunks.add(new KnowledgeChunkDraft(type, section, locator + " / 片段" + part, current.toString().trim()));
        }
        return chunks;
    }

    private boolean isHeading(XWPFDocument document, XWPFParagraph paragraph) {
        String styleId = paragraph.getStyle();
        if (!StringUtils.hasText(styleId)) {
            return false;
        }
        if (HEADING_STYLE.matcher(styleId.trim()).matches()) {
            return true;
        }
        if (document.getStyles() == null) {
            return false;
        }
        XWPFStyle style = document.getStyles().getStyle(styleId);
        return style != null && StringUtils.hasText(style.getName())
                && HEADING_STYLE.matcher(style.getName().trim()).matches();
    }

    private Field paragraphField(String text) {
        int chineseColon = text.indexOf('：');
        int asciiColon = text.indexOf(':');
        int colon = chineseColon < 0 ? asciiColon
                : asciiColon < 0 ? chineseColon : Math.min(chineseColon, asciiColon);
        if (colon > 0 && colon <= MAX_FIELD_NAME_CHARACTERS) {
            String name = text.substring(0, colon).trim();
            String value = text.substring(colon + 1).trim();
            if (StringUtils.hasText(name) && StringUtils.hasText(value)) {
                return new Field(name, value);
            }
        }
        return new Field("内容", text);
    }

    private int findHeaderRow(List<XWPFTableRow> rows) {
        int limit = Math.min(rows.size(), 20);
        for (int index = 0; index < limit; index++) {
            long values = rows.get(index).getTableCells().stream()
                    .map(this::cellText)
                    .filter(StringUtils::hasText)
                    .count();
            if (values >= 2) {
                return index;
            }
        }
        return -1;
    }

    private List<String> wordHeaders(XWPFTableRow row) {
        int columnCount = Math.min(row.getTableCells().size(), MAX_COLUMNS);
        List<String> headers = new ArrayList<>(columnCount);
        for (int column = 0; column < columnCount; column++) {
            String header = cellText(row.getCell(column));
            headers.add(StringUtils.hasText(header) ? header : "列" + (column + 1));
        }
        return headers;
    }

    private List<String> wordValues(XWPFTableRow row, int columnCount) {
        List<String> values = new ArrayList<>(columnCount);
        for (int column = 0; column < columnCount; column++) {
            XWPFTableCell cell = column < row.getTableCells().size() ? row.getCell(column) : null;
            values.add(cellText(cell));
        }
        return values;
    }

    private String cellText(XWPFTableCell cell) {
        return cell == null ? "" : normalizeFieldText(cell.getText());
    }

    private void validateOfficeArchive(byte[] bytes, String requiredEntry) {
        if (bytes.length < 4 || bytes[0] != 'P' || bytes[1] != 'K') {
            throw new DocumentRejectedException("Office 文档文件头不正确");
        }
        long total = 0;
        int entries = 0;
        boolean found = false;
        byte[] buffer = new byte[8192];
        try (ZipInputStream input = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry entry;
            while ((entry = input.getNextEntry()) != null) {
                entries++;
                String name = entry.getName();
                if (entries > MAX_ZIP_ENTRIES || name.startsWith("/") || name.contains("../")) {
                    throw new DocumentRejectedException("Office 文档压缩结构不安全");
                }
                found = found || requiredEntry.equals(name);
                int read;
                while ((read = input.read(buffer)) >= 0) {
                    total += read;
                    if (total > properties.getMaxUncompressedBytes()) {
                        throw new DocumentRejectedException("Office 文档解压后超过大小限制");
                    }
                }
            }
        } catch (DocumentRejectedException exception) {
            throw exception;
        } catch (Exception exception) {
            throw unreadable(exception); // 压缩包损坏，或条目名不是合法编码
        }
        if (!found) {
            throw new DocumentRejectedException("文件扩展名与 Office 文档类型不一致");
        }
    }

    /** PDF 与图片由引擎解析，内容是否合法由引擎判断；这里只看引擎有没有启用，以及文件头是不是这个类型。 */
    private void validateEngineFile(byte[] bytes, byte[] header) {
        engineClient.requireParseEnabled();
        if (bytes.length < header.length || !Arrays.equals(bytes, 0, header.length, header, 0, header.length)) {
            throw new DocumentRejectedException("文件内容与扩展名不一致，请检查是不是改过扩展名");
        }
    }

    private int findHeaderRow(Sheet sheet, WorkbookCells cells) {
        int limit = Math.min(sheet.getLastRowNum(), 20);
        for (int index = sheet.getFirstRowNum(); index <= limit; index++) {
            Row row = sheet.getRow(index);
            if (row != null && row.cellIterator().hasNext()) {
                int values = 0;
                for (Cell cell : row) {
                    if (StringUtils.hasText(cells.text(cell))) {
                        values++;
                    }
                }
                if (values >= 2) {
                    return index;
                }
            }
        }
        return -1;
    }

    private ParsedKnowledgeDocument requireChunks(ParsedKnowledgeDocument document) {
        if (document.chunks().isEmpty()) {
            throw new DocumentRejectedException("文档没有可向量化的有效内容");
        }
        return document;
    }

    private String safeFileName(String originalName) {
        if (!StringUtils.hasText(originalName)) {
            throw new DocumentRejectedException("缺少文件名");
        }
        // 含空字符的名字 Path 会直接抛错；只有斜杠的名字取不出文件名。
        Path file = originalName.indexOf('\0') >= 0 ? null : Path.of(originalName).getFileName();
        String name = file == null ? "" : file.toString().trim();
        if (name.isEmpty() || name.length() > MAX_NAME_CHARACTERS) {
            throw new DocumentRejectedException("文件名不合法");
        }
        return name;
    }

    private String extension(String name) {
        int index = name.lastIndexOf('.');
        return index < 0 ? "" : name.substring(index + 1).toLowerCase(Locale.ROOT);
    }

    private String normalizeText(String value) {
        if (value == null) {
            return "";
        }
        return Arrays.stream(value.replace('\u00A0', ' ').replace("\r\n", "\n").split("\n"))
                .map(line -> line.trim().replaceAll("[\\t ]+", " "))
                .filter(StringUtils::hasText)
                .reduce((left, right) -> left + "\n" + right)
                .orElse("");
    }

    private String normalizeFieldText(String value) {
        return normalizeText(value).replace("\n", "；");
    }

    private String normalizeFieldName(String value) {
        return normalizeFieldText(value).replaceAll("\\s*[/／]\\s*", "/");
    }

    private record Field(String name, String value) {
    }

    /**
     * 读一份表格的单元格。公式取文件里存着的结果，和用户打开时看到的一样；没有存结果的才现算，整份表格最多算两分钟。
     */
    private final class WorkbookCells {

        private final DataFormatter formatter = new DataFormatter(Locale.SIMPLIFIED_CHINESE);
        private final FormulaEvaluator evaluator;
        private final boolean recalculate;
        private final long startedAt = nanoTime.getAsLong();

        private WorkbookCells(Workbook workbook) {
            formatter.setUseCachedValuesForFormulaCells(true);
            evaluator = workbook.getCreationHelper().createFormulaEvaluator();
            recalculate = workbook.getForceFormulaRecalculation(); // 文件标明打开时要重算，存着的结果不作数
        }

        private String text(Cell cell) {
            if (cell == null) {
                return "";
            }
            boolean stored = cell.getCellType() != CellType.FORMULA || !recalculate && hasStoredResult(cell);
            return normalizeText(stored ? formatter.formatCellValue(cell) : calculated(cell));
        }

        /** 程序写公式时常常不写结果，或者像 POI 流式导出那样先占一个 0.0（Excel 自己存的零写作 0）。 */
        private static boolean hasStoredResult(Cell cell) {
            String value = cell instanceof XSSFCell xlsx ? xlsx.getRawValue() : null;
            return value != null && !"0.0".equals(value);
        }

        private String calculated(Cell cell) {
            if (nanoTime.getAsLong() - startedAt > FORMULA_LIMIT_NANOS) {
                throw new DocumentRejectedException("表格里的公式 2 分钟还没算完，请把公式粘贴成数值再传");
            }
            try {
                return formatter.formatCellValue(cell, evaluator);
            } catch (RuntimeException exception) { // 不支持的函数、引用了别的文件等
                throw new DocumentRejectedException("表格里有算不出来的公式，请把公式粘贴成数值再传", exception);
            }
        }
    }

    /** 核对过、可以收的文件。 */
    public record AcceptedFile(String sourceName, String extension, String title) {
    }
}
