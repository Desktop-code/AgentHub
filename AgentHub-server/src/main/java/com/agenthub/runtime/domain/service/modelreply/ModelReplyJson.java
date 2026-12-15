package com.agenthub.runtime.domain.service.modelreply;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Optional;

/**
 * 从模型原文取出 JSON 的共用入口。所属域：runtime，纯逻辑，不查库、不调用模型。
 *
 * <p>模型经常在 JSON 外包一层 markdown 围栏，或在前后写说明；这里只负责「取出 JSON」，
 * verdict、route_key、计划成员等字段解释仍留在各解析器。
 *
 * <p>四种取法按行为分开保留，不能互相替代：
 * <ol>
 *   <li>{@link #firstValue(String)}：先剥开头围栏，再取最先出现的 {@code {} 或 {@code [} 到对应末尾；</li>
 *   <li>{@link #firstObject(String)}：同样剥开头围栏，但只从第一个 {@code {} 取到最后一个 {@code }}；</li>
 *   <li>{@link #wholeJson(String)}：只剥开头围栏后整段解析，不从说明文字里截括号；</li>
 *   <li>{@link #fencedObject(String)}：只剥开头围栏，且剩下文本必须以 {@code {} 开头，不中间截取对象。</li>
 * </ol>
 */
public final class ModelReplyJson {

    private static final ObjectMapper JSON = new ObjectMapper();

    private ModelReplyJson() {
    }

    /**
     * 取法一：先剥开头围栏，再取最先出现的 {@code [} 或 {@code {}，直到对应的最后一个 {@code ]} / {@code }}。
     * 数组和对象谁先出现要谁。
     *
     * @param reply 模型原文，可空
     * @return 解析成功的 JSON 根节点；空、无 JSON 或解析失败时为空
     */
    public static Optional<JsonNode> firstValue(String reply) {
        if (reply == null || reply.isBlank()) {
            return Optional.empty();
        }
        String text = stripOpeningFence(reply.trim());
        int arrayStart = text.indexOf('[');
        int objStart = text.indexOf('{');
        int start;
        char endChar;
        // 对象与数组按最先出现的位置决定截取目标，不能固定优先某一种
        if (arrayStart >= 0 && (objStart < 0 || arrayStart < objStart)) {
            start = arrayStart;
            endChar = ']';
        } else if (objStart >= 0) {
            start = objStart;
            endChar = '}';
        } else {
            return Optional.empty();
        }
        int end = text.lastIndexOf(endChar);
        if (end <= start) {
            return Optional.empty();
        }
        try {
            return Optional.of(JSON.readTree(text.substring(start, end + 1)));
        } catch (Exception ex) {
            return Optional.empty();
        }
    }

    /**
     * 取法二：先剥开头围栏，只从第一个 {@code {} 取到最后一个 {@code }}；前面即使有 {@code [} 也从对象开始。
     *
     * @param reply 模型原文，可空
     * @return 解析成功的 JSON 根节点；没有对象或解析失败时为空
     */
    public static Optional<JsonNode> firstObject(String reply) {
        if (reply == null || reply.isBlank()) {
            return Optional.empty();
        }
        String text = stripOpeningFence(reply.trim());
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return Optional.empty();
        }
        try {
            return Optional.of(JSON.readTree(text.substring(start, end + 1)));
        } catch (Exception ex) {
            return Optional.empty();
        }
    }

    /**
     * 取法三：只剥开头围栏，然后整段解析，不从说明文字里截括号。
     * 结果区分空文本、解析失败、根不是对象或数组，便于调用方保留各自原有的错误文案。
     *
     * @param reply 模型原文，可空
     * @return 整段读取结果；不会为 null
     */
    public static WholeJson wholeJson(String reply) {
        String text = reply == null ? "" : reply.trim();
        text = stripOpeningFence(text);
        if (text.isEmpty()) {
            return new WholeJson(null, WholeOutcome.EMPTY, "");
        }
        try {
            JsonNode root = JSON.readTree(text);
            if (root == null || (!root.isObject() && !root.isArray())) {
                return new WholeJson(null, WholeOutcome.NOT_STRUCTURED, "");
            }
            return new WholeJson(root, WholeOutcome.PARSED, "");
        } catch (Exception ex) {
            return new WholeJson(null, WholeOutcome.MALFORMED, ex.getClass().getSimpleName());
        }
    }

    /**
     * 取法四：只剥开头围栏，剩下文本必须以 {@code {} 开头，再从整段解析出 JSON 对象。
     * 返回剥完围栏后的文本，供调用方在解析不到对象时保留纯文本兜底判断。
     *
     * @param reply 模型原文，可空
     * @return 剥围栏后的文本与对象节点；对象解析失败时 node 为 null
     */
    public static FencedObject fencedObject(String reply) {
        String text = stripFenceForSummary(reply);
        if (text.isEmpty()) {
            return new FencedObject(text, null);
        }
        return new FencedObject(text, strictObject(text));
    }

    /**
     * 读取整段文本里的 JSON 对象：不剥围栏、不从中间截取，要求文本以 {@code {} 开头。
     * 供已经确认是平台 JSON（如综述输入）的文本复用同一严格对象规则。
     *
     * @param raw 原始文本，可空
     * @return JSON 对象；空、非对象或以非 {@code {} 开头时为空
     */
    public static JsonNode strictObject(String raw) {
        String text = raw == null ? "" : raw.trim();
        if (!text.startsWith("{")) {
            return null;
        }
        try {
            JsonNode node = JSON.readTree(text);
            return node != null && node.isObject() ? node : null;
        } catch (Exception ex) {
            return null;
        }
    }

    /**
     * 剥掉模型包在一开头的一层 markdown 代码围栏（取法一 / 二 / 三共用）。
     * 必须同时找到开头换行与结尾围栏才剥，否则保留原文交给后续解析失败。
     *
     * @param text 已 trim 的文本
     * @return 剥围栏后的文本
     */
    private static String stripOpeningFence(String text) {
        if (!text.startsWith("```")) {
            return text;
        }
        int firstNl = text.indexOf('\n');
        int lastFence = text.lastIndexOf("```");
        if (firstNl > 0 && lastFence > firstNl) {
            return text.substring(firstNl + 1, lastFence).trim();
        }
        return text;
    }

    /**
     * 综述取法专用的开头围栏剥离：有开头围栏且无换行时视为空；有换行时去掉开头围栏，
     * 结尾若带围栏再去掉，保持综述原有口径。
     *
     * @param raw 模型原文，可空
     * @return 剥围栏并 trim 后的文本
     */
    private static String stripFenceForSummary(String raw) {
        String text = raw == null ? "" : raw.trim();
        if (!text.startsWith("```")) {
            return text;
        }
        int firstBreak = text.indexOf('\n');
        if (firstBreak < 0) {
            return "";
        }
        String body = text.substring(firstBreak + 1).trim();
        if (body.endsWith("```")) {
            body = body.substring(0, body.length() - 3).trim();
        }
        return body;
    }

    /**
     * 整段解析的结果。
     *
     * @param node       解析成功时的 JSON 根节点；其它结果为 null
     * @param outcome    读取结果分类
     * @param parseError 解析失败时异常类简名；其它情况为空串
     */
    public record WholeJson(JsonNode node, WholeOutcome outcome, String parseError) {
    }

    /**
     * 整段解析的结果分类，供各调用方映射为原有失败表现。
     */
    public enum WholeOutcome {
        /** 剥完开头围栏后文本为空 */
        EMPTY,
        /** 整段文本不是合法 JSON */
        MALFORMED,
        /** JSON 合法但根节点不是对象或数组 */
        NOT_STRUCTURED,
        /** 解析成功 */
        PARSED
    }

    /**
     * 综述取法的结果：同时保留剥围栏后的原文，供纯文本兜底使用。
     *
     * @param text   剥开头围栏并 trim 后的文本
     * @param object 以 {@code {} 开头且解析成功时的 JSON 对象；否则为 null
     */
    public record FencedObject(String text, JsonNode object) {
    }
}
