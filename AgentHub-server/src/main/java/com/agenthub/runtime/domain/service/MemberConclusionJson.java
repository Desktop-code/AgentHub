package com.agenthub.runtime.domain.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 把成员结论写进已有助手事件的摘要列。所属域：runtime。
 *
 * <p>正文仍在 {@code content_text}。摘要在有结论时改存这份 JSON，刷新后能把「一句话」
 * 和全文分开。旧行的摘要是截断正文，解析失败就当没有这个字段，不从正文补。
 */
public final class MemberConclusionJson {

    /** 摘要里的字段名；改名视为契约变更 */
    public static final String FIELD = "memberConclusion";

    private static final ObjectMapper JSON = new ObjectMapper();

    private MemberConclusionJson() {
    }

    /**
     * @param conclusion 一句话；空白时返回空串（调用方继续用正文做摘要）
     * @return 可写入事件摘要的 JSON
     */
    public static String summary(String conclusion) {
        if (conclusion == null || conclusion.isBlank()) {
            return "";
        }
        Map<String, String> body = new LinkedHashMap<>();
        body.put(FIELD, conclusion.trim());
        try {
            return JSON.writeValueAsString(body);
        } catch (Exception ex) {
            return "";
        }
    }

    /**
     * 从助手事件摘要里读结论。
     *
     * @param summary 事件摘要；旧数据是截断正文
     * @return 一句话；不是这份 JSON 时为空串
     */
    public static String read(String summary) {
        if (summary == null) {
            return "";
        }
        String raw = summary.trim();
        if (raw.isEmpty() || raw.charAt(0) != '{') {
            return "";
        }
        try {
            JsonNode node = JSON.readTree(raw);
            JsonNode field = node.get(FIELD);
            if (field == null || !field.isTextual()) {
                return "";
            }
            return field.asText("").trim();
        } catch (Exception ex) {
            return "";
        }
    }
}
