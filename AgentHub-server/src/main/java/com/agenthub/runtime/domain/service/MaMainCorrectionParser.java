package com.agenthub.runtime.domain.service;

import com.agenthub.runtime.domain.model.MaMainVerdict;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Locale;
import java.util.Optional;

/**
 * 解析方案主「主及时纠错」的结构化结论。所属域：runtime，纯逻辑。
 *
 * <p>契约：模型只回一个 JSON 对象，平台直接读，不再从正文猜。
 * 为兼容真实模型的随机性，额外容忍：
 * <ul>
 *   <li>包 markdown 代码块、带前后解释文字；</li>
 *   <li>字段名写成 verdict / result / conclusion；原因写成 reason / why / detail；</li>
 *   <li>结论值大小写 / 下划线写法不一致（NO_DEVIATION / no-deviation / aligned 等）。</li>
 * </ul>
 *
 * <p>解析不出时返回空，由调用方按「没有严重偏离」继续交给检查角色：
 * 判定失败不能把主链打断，也不能伪装成打回。
 */
public final class MaMainCorrectionParser {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** 原因只进短交接下方与停等问题，超长截断。 */
    private static final int REASON_LIMIT = 120;

    private MaMainCorrectionParser() {
    }

    /**
     * 从模型原文抽出结构化结论。
     *
     * @param reply    模型原文；可空
     * @param thinking 判定模型思考；原样带回
     * @return 有效结论；没有合法 JSON 时为空
     */
    public static Optional<MaMainVerdict> parse(String reply, String thinking) {
        if (reply == null || reply.isBlank()) {
            return Optional.empty();
        }
        Optional<JsonNode> root = extractJsonNode(reply);
        if (root.isEmpty() || !root.get().isObject()) {
            return Optional.empty();
        }
        JsonNode node = root.get();
        String rawVerdict = firstText(node, "verdict", "result", "conclusion", "status");
        MaMainVerdict.Kind kind = kindOf(rawVerdict);
        if (kind == null) {
            return Optional.empty();
        }
        String reason = brief(firstText(node, "reason", "why", "detail", "deviation"));
        return Optional.of(new MaMainVerdict(kind, reason, thinking));
    }

    /**
     * 结论词归一：只认三档，空 / 未知返回 null（调用方降级为「对齐」）。
     */
    private static MaMainVerdict.Kind kindOf(String raw) {
        String value = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT)
                .replace('-', '_').replace(' ', '_');
        if (value.isEmpty()) {
            return null;
        }
        return switch (value) {
            case "NO_DEVIATION", "NONE", "ALIGNED", "OK", "ON_TASK" -> MaMainVerdict.Kind.ALIGNED;
            case "SEVERE_DEVIATION", "DEVIATED", "DEVIATION", "OFF_TASK" -> MaMainVerdict.Kind.DEVIATED;
            case "TASK_MISUNDERSTOOD", "MISUNDERSTOOD", "NEED_USER", "UNCLEAR" ->
                    MaMainVerdict.Kind.NEED_USER;
            default -> null;
        };
    }

    private static Optional<JsonNode> extractJsonNode(String reply) {
        String text = reply.trim();
        // 容忍模型包一层 markdown 代码块
        if (text.startsWith("```")) {
            int firstNl = text.indexOf('\n');
            int lastFence = text.lastIndexOf("```");
            if (firstNl > 0 && lastFence > firstNl) {
                text = text.substring(firstNl + 1, lastFence).trim();
            }
        }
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

    private static String firstText(JsonNode node, String... fields) {
        for (String field : fields) {
            JsonNode child = node.get(field);
            if (child == null || child.isNull()) {
                continue;
            }
            String text = child.asText();
            if (text != null && !text.isBlank()) {
                return text.trim();
            }
        }
        return "";
    }

    /**
     * 原因清洗：去换行、压空白、截断；只保留能放进一句短交接口径的长度。
     */
    private static String brief(String raw) {
        String text = raw == null ? "" : raw.replaceAll("\\s+", " ").trim();
        if (text.isEmpty()) {
            return null;
        }
        if (text.length() <= REASON_LIMIT) {
            return text;
        }
        return text.substring(0, REASON_LIMIT) + "…";
    }
}
