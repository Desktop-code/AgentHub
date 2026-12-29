package com.agenthub.runtime.domain.service;

import com.agenthub.runtime.domain.model.AgentChoice;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 「可点选项」的 JSON 解析与序列化。所属域：runtime，纯逻辑。
 *
 * <p>形状（字段名即前后端契约，改名属协议变更）：
 * <pre>
 * {"question":"你希望用哪个技术栈？","options":[{"id":"vue3","label":"Vue3 + Vite + TS","arrival":"CONTENT"}]}
 * </pre>
 *
 * <p>两条来源共用本类：工具 {@code agenthub_choice} 的参数、后端整理模型输出的 JSON。
 * 历史会话里的 {@code agenthub-choice} 机器块仍由 {@link #parse(String)} 兼容读取
 * （新写入不再产生机器块）。
 *
 * <p>为什么由后端解析：断点续作必须校验「用户点的选项确实出现在上一轮回答里」，
 * 不能信任前端回传的 label；边界（id 唯一、2~6 个）也必须只有一份口径。
 *
 * <p>只做解析与校验，不负责渲染与落库动作（落库由 AppService 发起）。
 * 线程安全：纯静态方法，无状态。
 */
public final class WorkbenchChoiceJson {

    /** 围栏语言标记；前端只认这一种，避免普通代码块被误当选项 */
    public static final String FENCE_LANG = "agenthub-choice";

    private static final ObjectMapper JSON = new ObjectMapper();

    private WorkbenchChoiceJson() {
    }

    /**
     * 从一轮助手正文里摘出选项块。
     *
     * @param raw 助手正文（Markdown）
     * @return 命中且结构合法时：去掉机器块后的正文 + 选项；否则为空
     */
    public static Optional<Parsed> parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        int open = raw.indexOf("```" + FENCE_LANG);
        if (open < 0) {
            return Optional.empty();
        }
        // 语言标记后必须紧跟换行（允许尾随空白）：避免 ```` ```agenthub-choiceXYZ ```` 这类同前缀块被误认
        int bodyStart = raw.indexOf('\n', open);
        if (bodyStart < 0) {
            return Optional.empty();
        }
        String info = raw.substring(open + 3 + FENCE_LANG.length(), bodyStart);
        if (!info.trim().isEmpty()) {
            return Optional.empty();
        }
        int close = raw.indexOf("```", bodyStart + 1);
        if (close < 0) {
            // 半截块（还在流式 / 模型截断）：不当选项，正文保持原样，由前端按未闭合代码块渲染
            return Optional.empty();
        }
        AgentChoice choice = readJson(raw.substring(bodyStart + 1, close));
        if (choice == null) {
            return Optional.empty();
        }
        // 机器块从正文里摘掉：前端不再展示原始 JSON；块后若还有正文，按原顺序接上
        String text = (raw.substring(0, open) + raw.substring(close + 3)).trim();
        return Optional.of(new Parsed(text, choice));
    }

    /**
     * 只去掉机器块，保留正文（给会话列表预览这类「不能出现围栏」的地方用）。
     *
     * @param raw 助手正文；可空
     * @return 去掉机器块后的正文；没有块时原样返回（仅 trim）
     */
    public static String strip(String raw) {
        if (raw == null) {
            return "";
        }
        return parse(raw).map(Parsed::text).orElse(raw.trim());
    }

    /**
     * 读取已落库选项正文里携带的卡片主键（{@code eventId}）。
     *
     * <p>「已答复」事件是另一条 CHOICE 行，主键与被答复的等待卡不同；正文里的
     * {@code eventId} 才是原卡主键。再次点击旧卡时要把这个主键推回直播，页面才能
     * 合并到原来那张卡上，而不是新长出一张回执。
     *
     * @param raw 选项事件正文，可空
     * @return 正文携带的卡片主键；没有 / 非法时为空
     */
    public static Optional<Long> readEventId(String raw) {
        String text = raw == null ? "" : raw.trim();
        if (text.isEmpty()) {
            return Optional.empty();
        }
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return Optional.empty();
        }
        try {
            JsonNode root = JSON.readTree(text.substring(start, end + 1));
            if (root == null || !root.isObject()) {
                return Optional.empty();
            }
            JsonNode id = root.path("eventId");
            return id.canConvertToLong() ? Optional.of(id.asLong()) : Optional.empty();
        } catch (Exception ex) {
            // 历史脏数据 / 半截 JSON：当作没带主键，调用方回退到被点行主键
            return Optional.empty();
        }
    }

    /**
     * 解析一份结构化选项（工具参数 / 后端整理结果 / CHOICE 事件正文共用）。
     *
     * <p>只认 {@code {"question":…,"options":[{"id":…,"label":…,"arrival":…}]}}；
     * {@code arrival} 可缺省。可容忍前后包裹的
     * Markdown 围栏或说明文字（模型偶发不肯只吐 JSON），但 JSON 本体必须严格合法。
     *
     * @param raw JSON 原文，可空
     * @return 合法结构；不合规时为空（整份作废，绝不半信半疑放行）
     */
    public static Optional<AgentChoice> parseJson(String raw) {
        AgentChoice choice = readJson(raw);
        return choice == null ? Optional.empty() : Optional.of(choice);
    }

    /**
     * 把选项结构写成紧凑 JSON，用于 CHOICE 事件正文。
     *
     * @param choice 选项结构，可空
     * @return 紧凑 JSON；空结构返回空串（调用方据此跳过落库）
     */
    public static String write(AgentChoice choice) {
        return write(choice, null);
    }

    /**
     * 把选项结构收成出站 / 落库共用的字段集合。
     *
     * <p>为什么单列一份：SSE 出站必须交对象（与 {@code participant} / {@code workflow} 同一口径），
     * 先收成 JSON 字符串再交出站会被写入器再编码一次，前端一次解析只能拿到字符串，
     * 整帧被丢掉；落库仍要紧凑 JSON。这里只建一次字段表，两条出口读同一份，
     * 不允许各自拼字段后再次漂移。
     *
     * @param choice  选项结构；可空
     * @param eventId 该选项事件的落库主键；可空（仅直播已知主键时才带）
     * @return 字段表；空结构 / 不可用且没有回复时为空 Map
     */
    public static Map<String, Object> frame(AgentChoice choice, Long eventId) {
        if (choice == null) {
            return Map.of();
        }
        // 等待态必须有可点选项；回复态可以没有选项（选项已清掉），但必须有回复文案
        if (!choice.usable() && !choice.hasReply()) {
            return Map.of();
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("question", choice.question() == null ? "" : choice.question());
        List<Map<String, Object>> options = new ArrayList<>();
        for (AgentChoice.Option option : choice.options()) {
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("id", option.id());
            one.put("label", option.label());
            // 没有标记时不写这个键：旧前端与旧会话的 JSON 形状保持原样
            if (option.hasArrivalMark()) {
                one.put("arrival", option.arrival());
            }
            options.add(one);
        }
        body.put("options", options);
        // 直播推送「已答复」时带上落库主键：前端据此定位被点的那张卡，而不是命中同轮最早一块
        if (eventId != null) {
            body.put("eventId", eventId);
        }
        // 只有停等 / 已答复时才多出这两个字段：普通选项的 JSON 与旧协议逐字一致
        if (choice.hasReply()) {
            body.put("reply", choice.reply());
        }
        if (choice.waiting()) {
            body.put("waiting", true);
        }
        return body;
    }

    /**
     * 同 {@link #write(AgentChoice)}，额外带上这条选项落库后的主键。
     *
     * <p>为什么需要 eventId：直播里同一轮可能有多张选项卡，前端只靠「哪位专家」
     * 无法判断用户点的是哪一张；把落库主键随「已答复」帧一起推下去，页面才能精确
     * 收口被点的那张卡。旧前端忽略该字段，协议向后兼容。
     *
     * @param choice  选项结构，可空
     * @param eventId 该选项事件的落库主键；可空（仅直播已知主键时才带）
     * @return 紧凑 JSON；空结构返回空串
     */
    public static String write(AgentChoice choice, Long eventId) {
        Map<String, Object> body = frame(choice, eventId);
        if (body.isEmpty()) {
            return "";
        }
        try {
            return JSON.writeValueAsString(body);
        } catch (JsonProcessingException ex) {
            // 结构只含字符串，正常不会失败；失败时返回空串，宁可不落库也不抛进主链路
            return "";
        }
    }

    /**
     * 解析 JSON 并做边界校验。
     *
     * @param body 原文（围栏内的 JSON，或整理模型的输出）
     * @return 合法选项；任何一项不合格都返回 null（整块作废，不半信半疑地放行）
     */
    private static AgentChoice readJson(String body) {
        String text = body == null ? "" : body.trim();
        if (text.isEmpty()) {
            return null;
        }
        // 模型常把 JSON 包在围栏 / 解释文字里：只取最外层的一对花括号，避免因此整份作废
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return null;
        }
        text = text.substring(start, end + 1);
        try {
            JsonNode root = JSON.readTree(text);
            if (root == null || !root.isObject()) {
                return null;
            }
            String question = root.path("question").asText("");
            String reply = root.path("reply").asText("").trim();
            boolean waiting = root.path("waiting").asBoolean(false);
            JsonNode array = root.path("options");
            // 回复态允许没有 options（用户答复后选项已清掉）；没有 options 又没有 reply 才算非法
            if (!array.isArray()) {
                return reply.isEmpty() ? null : new AgentChoice(question, List.of(), reply, waiting);
            }
            List<AgentChoice.Option> options = new ArrayList<>();
            for (JsonNode one : array) {
                if (one == null || !one.isObject()) {
                    return reply.isEmpty() ? null : new AgentChoice(question, List.of(), reply, waiting);
                }
                options.add(new AgentChoice.Option(one.path("id").asText(""), one.path("label").asText(""),
                        one.path("arrival").asText("")));
            }
            // 统一走 AgentChoice.of：边界（非空 / id 唯一 / 2~6 项）与工具、整理结果同口径
            AgentChoice base = AgentChoice.of(question, options);
            if (base == null) {
                return reply.isEmpty() ? null : new AgentChoice(question, List.of(), reply, waiting);
            }
            if (waiting) {
                return new AgentChoice(base.question(), base.options(), reply, true);
            }
            return reply.isEmpty() ? base : new AgentChoice(base.question(), base.options(), reply, false);
        } catch (Exception ex) {
            // 模型偶发输出非法 JSON：整块忽略，正文照常展示，不抛进运行主链路
            return null;
        }
    }

    /**
     * 解析结果。
     *
     * @param text   去掉机器块后的助手正文（已 trim）
     * @param choice 选项结构
     */
    public record Parsed(String text, AgentChoice choice) {
    }
}
