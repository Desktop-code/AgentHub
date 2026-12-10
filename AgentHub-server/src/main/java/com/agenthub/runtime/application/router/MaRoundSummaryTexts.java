package com.agenthub.runtime.application.router;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Iterator;
import java.util.Optional;

/**
 * 「模型综述」的提示词、结构化输入与输出解析。所属域：runtime 的 application（MA 专用）。
 *
 * <p>本类只放文案与契约，不调用模型、不读库。硬约束：
 * <ul>
 *   <li>输入<b>只</b>来自平台收口 JSON 的结构化字段：线路标签、成员展示名、结论句 / 检查句、
 *       产物文件名 / 大小 / 写出者；绝不读取思考、工具轨迹、成员全文或原始对话；</li>
 *   <li>平台汇总的组装规则、线路门槛与闸门语义不在这里改写；综述成功时前端只展示
 *       「模型思考 → 综述正文 → 产物」，模型不可用时才回落到平台拼接；</li>
 *   <li>提示词要求模型只回一个 JSON：{@code {"summary":"..."}}；平台直接解析，不从正文猜；
 *       解析失败或空回复按「未生成」降级，不用模型正文冒充结构化结果。</li>
 * </ul>
 */
public final class MaRoundSummaryTexts {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** 综述正文硬顶：只求一段短说明，超长截断，不把模型写成第二篇长文。 */
    static final int SUMMARY_LIMIT = 600;

    /** 产物清单最多列出的条数；超出的只报总数，避免一次收口把提示词撑大。 */
    private static final int ARTIFACT_LIMIT = 40;

    private MaRoundSummaryTexts() {
    }

    /**
     * 综述模型的系统提示：角色、只读结构化结论的门槛与唯一输出契约。
     *
     * @return 系统提示词
     */
    public static String systemPrompt() {
        return """
                你是本轮多智能体协作的方案主。平台已经给出一张本轮收口：成员结论、检查结论与产物清单。
                你只做一件事：根据这些结构化结论写一段简短综述，帮用户快速看懂这一轮做成了什么、检查是否通过。

                规则：
                - 只依据下面列出的结论与产物；不发明名单上没有的成员、结论、文件或验收项。
                - 不改写检查通过 / 不通过的事实：不把「不通过」写成通过，也不补写未出现的验收。
                - 不复述思考过程，不输出工具调用，不评价成员能力，不写长篇审稿。
                - 中文，120 字以内，最多 3 句；不要 Markdown 标题、列表或代码块。
                - 只输出一个 JSON 对象，不要前后解释：
                {"summary":"综述正文"}
                """;
    }

    /**
     * 综述模型的用户侧输入：只拼收口 JSON 里已有的结构化字段。
     *
     * <p>线路优先；旧扁平收口没有 {@code lanes} 时退回同一份 JSON 的 {@code text}
     * （平台已按成员结论排好的纯文本，不是成员全文）。无法解析的 JSON 直接返回空串，
     * 调用方据此跳过本次综述，绝不能把原始 JSON 或对话内容灌给模型。
     *
     * @param closingJson 平台收口 JSON（{@code RoundPlanClosing.Document#bodyJson()}）
     * @return 结构化输入；没有可用字段时为空串
     */
    public static String summaryInput(String closingJson) {
        JsonNode root = readObject(closingJson);
        if (root == null) {
            return "";
        }
        StringBuilder out = new StringBuilder("本轮结构的平台汇总（仅结论与产物，无思考、无工具轨迹、无成员全文）：\n");
        boolean wrote = appendLanes(out, root.path("lanes"));
        if (!wrote) {
            // 旧扁平收口：text 本身就是平台按名单排好的结论行，仍属结构化汇总
            String text = textOf(root.path("text"));
            if (!text.isEmpty()) {
                out.append("\n").append(text).append('\n');
                wrote = true;
            }
        }
        wrote |= appendArtifacts(out, root.path("artifacts"));
        return wrote ? out.toString().trim() : "";
    }

    /**
     * 解析模型回复为一段可展示的综述。
     *
     * <p>优先读 {@code {"summary":"..."}}；不是 JSON 但也不是机器对象时，按纯文本兜底
     * （模型偶尔漏掉契约）；以左花括号开头却解析失败时判为无效，避免把坏 JSON 露到卡片上。
     *
     * @param reply 模型原文；可空
     * @return 综述正文；空回复或不可用时为空
     */
    public static Optional<String> parse(String reply) {
        String raw = stripFence(reply);
        if (raw.isEmpty()) {
            return Optional.empty();
        }
        JsonNode root = readObject(raw);
        if (root != null) {
            return clip(textOf(root.path("summary")));
        }
        if (raw.startsWith("{")) {
            return Optional.empty();
        }
        return clip(raw);
    }

    /**
     * 把线路与成员结论写进输入。空线路 / 缺名称或缺结论的成员不写。
     *
     * @param out   目标
     * @param lanes 收口 JSON 的 lanes 字段
     * @return true 表示至少写了成员行
     */
    private static boolean appendLanes(StringBuilder out, JsonNode lanes) {
        if (!lanes.isArray() || lanes.isEmpty()) {
            return false;
        }
        boolean wrote = false;
        for (JsonNode lane : lanes) {
            String label = textOf(lane.path("label"));
            JsonNode members = lane.path("members");
            if (!members.isArray() || members.isEmpty()) {
                continue;
            }
            if (!label.isEmpty()) {
                out.append('\n').append(label).append('\n');
            }
            for (JsonNode member : members) {
                String name = textOf(member.path("name"));
                String conclusion = textOf(member.path("conclusion"));
                if (name.isEmpty() || conclusion.isEmpty()) {
                    continue;
                }
                out.append("- ").append(name).append("：").append(conclusion).append('\n');
                wrote = true;
            }
        }
        return wrote;
    }

    /**
     * 把产物指针写进输入：文件名、大小与写出者，不写文件内容。
     *
     * @param out       目标
     * @param artifacts 收口 JSON 的 artifacts 字段
     * @return true 表示至少写了一条
     */
    private static boolean appendArtifacts(StringBuilder out, JsonNode artifacts) {
        if (!artifacts.isArray() || artifacts.isEmpty()) {
            return false;
        }
        out.append("\n产物清单：\n");
        int written = 0;
        for (Iterator<JsonNode> it = artifacts.elements(); it.hasNext(); ) {
            JsonNode node = it.next();
            String fileName = textOf(node.path("fileName"));
            if (fileName.isEmpty()) {
                continue;
            }
            if (written >= ARTIFACT_LIMIT) {
                break;
            }
            String producer = textOf(node.path("participantName"));
            out.append("- ").append(fileName).append("（").append(sizeText(node.path("size").asLong(0)));
            if (!producer.isEmpty()) {
                out.append("，").append(producer);
            }
            out.append("）\n");
            written++;
        }
        int total = artifacts.size();
        if (total > ARTIFACT_LIMIT) {
            out.append("- 另有 ").append(total - ARTIFACT_LIMIT).append(" 个文件未列出\n");
        }
        return written > 0;
    }

    /** 字节数转人读大小；0 / 负数不假装有值。 */
    private static String sizeText(long size) {
        if (size <= 0) {
            return "大小未知";
        }
        if (size < 1024) {
            return size + " B";
        }
        double kb = size / 1024.0;
        if (kb < 1024) {
            return String.format("%.1f KB", kb);
        }
        return String.format("%.1f MB", kb / 1024.0);
    }

    /** 去掉模型偶尔包上的 ``` 代码围栏。 */
    private static String stripFence(String raw) {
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

    /** 解析 JSON 对象；空 / 非法 / 非对象都返回 null。 */
    private static JsonNode readObject(String raw) {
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

    private static String textOf(JsonNode node) {
        return node == null || !node.isTextual() ? "" : node.asText().trim();
    }

    private static Optional<String> clip(String raw) {
        String text = raw == null ? "" : raw.trim();
        if (text.isEmpty()) {
            return Optional.empty();
        }
        if (text.length() <= SUMMARY_LIMIT) {
            return Optional.of(text);
        }
        return Optional.of(text.substring(0, SUMMARY_LIMIT) + "…");
    }
}
