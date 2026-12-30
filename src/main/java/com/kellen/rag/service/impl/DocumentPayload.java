package com.kellen.rag.service.impl;

import com.kellen.rag.exception.DocumentRejectedException;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/** 切片 payload 的状态值、取值方法和标识算法。文档管理与后台摄取共用这一份：算法一变，已入库的切片就对不上。 */
final class DocumentPayload {

    static final String STAGING = "STAGING";
    static final String ACTIVE = "ACTIVE";
    static final String SUPERSEDED = "SUPERSEDED";
    static final String DELETED = "DELETED";

    private static final Pattern SAFE_CODE = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    private DocumentPayload() {
    }

    static String text(Map<String, Object> payload, String key) {
        Object value = payload.get(key);
        return value == null ? "" : String.valueOf(value);
    }

    static int number(Map<String, Object> payload, String key) {
        Object value = payload.get(key);
        return value instanceof Number number ? number.intValue() : Integer.parseInt(String.valueOf(value));
    }

    static long longNumber(Map<String, Object> payload, String key) {
        Object value = payload.get(key);
        return value instanceof Number number ? number.longValue() : Long.parseLong(String.valueOf(value));
    }

    static String safeCode(String value, String fallback, String label) {
        String code = StringUtils.hasText(value) ? value.trim() : fallback;
        if (!StringUtils.hasText(code) || !SAFE_CODE.matcher(code).matches()) {
            throw new DocumentRejectedException(label + "仅允许 1-64 位字母、数字、下划线和连字符");
        }
        return code;
    }

    /** 没填文档编码时由标题生成：前面是标题里的字母、数字，方便认；后面是标题摘要，标题不同编码就不同。 */
    static String generatedCode(String title) {
        String latin = latin(title);
        return (latin.isEmpty() ? "doc" : latin) + "-" + sha256(title.getBytes(StandardCharsets.UTF_8)).substring(0, 12);
    }

    /** 1.8.1 及以前生成的编码：标题里有字母、数字就只留它们，所以标题不同也可能一样。 */
    static String legacyCode(String title) {
        String latin = latin(title);
        return latin.isEmpty() ? generatedCode(title) : latin;
    }

    private static String latin(String title) {
        String latin = Normalizer.normalize(title, Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", "-")
                .replaceAll("(^-+|-+$)", "");
        return latin.substring(0, Math.min(48, latin.length()));
    }

    static String documentId(String tenantId, String knowledgeBase, String fileHash) {
        return deterministicId(tenantId + "|" + knowledgeBase + "|" + fileHash);
    }

    static String chunkId(String documentId, String contentHash) {
        return deterministicId(documentId + "|" + contentHash);
    }

    /** 切片内容的摘要；行号、序号这类只表示位置的字段不算内容。 */
    static String contentHash(String content) {
        String normalized = Normalizer.normalize(content == null ? "" : content, Normalizer.Form.NFKC)
                .replace("\r\n", "\n")
                .replaceAll("(?m)^位置: (.+?) / 第\\d+行(?: / 片段\\d+)?$", "位置: $1")
                .replaceAll("(?m)^- (序号|行号|记录编号):\\s*[^\\n]*(?:\\n|$)", "")
                .replaceAll("[\\t ]+", " ")
                .trim();
        return sha256(normalized.getBytes(StandardCharsets.UTF_8));
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 不可用", exception);
        }
    }

    private static String deterministicId(String value) {
        return UUID.nameUUIDFromBytes(value.getBytes(StandardCharsets.UTF_8)).toString();
    }
}
