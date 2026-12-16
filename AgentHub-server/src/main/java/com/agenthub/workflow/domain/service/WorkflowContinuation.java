package com.agenthub.workflow.domain.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 再次进入同一工作流时，把上一轮可复用的结果并进本次运行的输入。所属域：workflow 的 domain。
 *
 * <p>适用范围：同一会话里这个工作流上一轮已经收口，且智能网关的结构化意图结论判定本次是接着
 * 上一轮已有结果继续做（{@code RoutedIntent.continuesPrevious}）。此时需要沿用两类东西：
 * <ol>
 *   <li><b>已确认的选择</b>：上一轮用户回答询问时写进 {@code input.reply} 的那句。
 *       把它作为本轮 {@code input.reply}，并标 {@code replyCarried}，
 *       等待回复的节点据此不再停下来问同一个问题；</li>
 *   <li><b>相关文件</b>：上一轮真正交出去的那几份，列出逻辑路径供播种回填，
 *       并在本轮请求正文里说明「在原文件上改，不要另起一份」。</li>
 * </ol>
 *
 * <p>为什么把确认结果也写进 {@code input.query}：条件边读的是运行输入，不读平台内部状态。
 * 只把确认结果藏在别的字段里，条件节点仍然只看当前这句话的字面内容，同一个问题会被再问一次。
 *
 * <p>不相干时本类不参与：调用方直接按全新运行建输入，不写任何沿用字段。
 *
 * <p>纯函数、无外部依赖；不读库、不出站。
 */
public final class WorkflowContinuation {

    /** 本轮输入里「上一轮已确认答复」的正文键；与条件边 / 入参映射读的键一致 */
    public static final String REPLY_KEY = "reply";

    /** 本轮输入里的标记：这份 reply 是上一轮沿用的，询问节点不再重问同一个问题 */
    public static final String CARRIED_FLAG_KEY = "replyCarried";

    /** 本轮输入里沿用文件清单的键；播种据此回填，节点不必声明 */
    public static final String FILES_KEY = "carriedFiles";

    /** 本轮输入里沿用来的答复属于哪几步询问（节点原始编码） */
    public static final String REPLY_NODES_KEY = "replyNodes";

    /**
     * 本轮输入里用户那一句的原文（不带平台补的沿用说明）。
     *
     * <p>历史展示与排障读原话；是否沿用不通过比较两轮原话判断，而由智能网关的结构化意图结论决定。
     */
    public static final String REQUEST_KEY = "request";

    /** 本轮输入里沿用来源的运行主键；只用于排障与卡片说明 */
    public static final String SOURCE_RUN_KEY = "carriedFromRunId";

    private WorkflowContinuation() {
    }

    /**
     * 组装本轮运行的输入。
     *
     * @param json          全站 ObjectMapper
     * @param query         用户这一句原文（非空）
     * @param previousReply 上一轮已确认的答复；可空
     * @param carriedFiles  本次要回填的上一轮文件逻辑路径；可空
     * @param previousRunId 上一轮运行主键；可空
     * @return 运行输入 JSON 文本
     */
    public static String compose(ObjectMapper json, String query, String previousReply,
                                 List<String> replyNodes, List<String> carriedFiles, Long previousRunId) {
        ObjectNode input = json.createObjectNode();
        String spoken = query == null ? "" : query.trim();
        String reply = previousReply == null ? "" : previousReply.trim();
        List<String> nodes = cleanFiles(replyNodes);
        List<String> files = cleanFiles(carriedFiles);
        input.put("query", withCarriedNote(spoken, reply, files));
        // 原话单独记一份供历史展示 / 排障；是否沿用由网关意图结论决定，不再拿两轮原话比对
        input.put(REQUEST_KEY, spoken);
        if (!reply.isEmpty()) {
            // 沿用答复与用户当场作答走同一个字段：条件边与后续节点的入参映射不必区分来源
            input.put(REPLY_KEY, reply);
            input.put(CARRIED_FLAG_KEY, true);
            ArrayNode list = input.putArray(REPLY_NODES_KEY);
            nodes.forEach(list::add);
        }
        if (!files.isEmpty()) {
            ArrayNode list = input.putArray(FILES_KEY);
            files.forEach(list::add);
        }
        if (previousRunId != null) {
            input.put(SOURCE_RUN_KEY, previousRunId);
        }
        return input.toString();
    }

    /**
     * 本轮请求正文：用户原话后面补一句平台说明，让条件边与参与节点都看得见沿用结果。
     *
     * <p>补的内容只由「上一轮确认了什么、交付了哪些文件」决定，与本项目任何具体文件名无关。
     *
     * @param query 用户原话
     * @param reply 上一轮确认的答复；可空
     * @param files 上一轮相关文件；可空
     * @return 可用于条件判断与模型入参的正文
     */
    public static String withCarriedNote(String query, String reply, List<String> files) {
        String spoken = query == null ? "" : query.trim();
        List<String> carried = cleanFiles(files);
        String confirmed = reply == null ? "" : reply.trim();
        StringBuilder note = new StringBuilder();
        if (!confirmed.isEmpty()) {
            note.append("接着上一轮已确认：").append(confirmed);
        }
        if (!carried.isEmpty()) {
            if (note.length() > 0) {
                note.append("；");
            }
            note.append("工作区已有上一轮交付的文件：").append(String.join("、", carried))
                    .append("；这次在这些文件上改，不要另起一份");
        }
        if (note.length() == 0) {
            return spoken;
        }
        if (spoken.isEmpty()) {
            return "（" + note + "）";
        }
        return spoken + "\n\n（" + note + "）";
    }

    /**
     * 从运行输入里取上一轮确认的答复（下一轮再用它继续沿用）。
     *
     * @param json     全站 ObjectMapper
     * @param rawInput 运行输入 JSON；可空
     * @return 答复原文；没有为空串
     */
    public static String replyOf(ObjectMapper json, String rawInput) {
        if (json == null || rawInput == null || rawInput.isBlank()) {
            return "";
        }
        try {
            return json.readTree(rawInput).path(REPLY_KEY).asText("").trim();
        } catch (Exception ex) {
            // 脏输入按「上一轮没有确认结果」处理：退回全新运行，不影响主链
            return "";
        }
    }

    /**
     * 从运行输入里取用户那一句原文（历史展示 / 排障用，不参与沿用判断）。
     *
     * @param json     全站 ObjectMapper
     * @param rawInput 运行输入 JSON；可空
     * @return 原话；没有时回落到 {@code query}
     */
    public static String requestOf(ObjectMapper json, String rawInput) {
        if (json == null || rawInput == null || rawInput.isBlank()) {
            return "";
        }
        try {
            var root = json.readTree(rawInput);
            String spoken = root.path(REQUEST_KEY).asText("").trim();
            return spoken.isEmpty() ? root.path("query").asText("").trim() : spoken;
        } catch (Exception ex) {
            return "";
        }
    }

    /**
     * 去空白、去重并保持顺序。
     *
     * @param files 逻辑路径；可空
     * @return 清洗后的列表
     */
    private static List<String> cleanFiles(List<String> files) {
        if (files == null || files.isEmpty()) {
            return List.of();
        }
        Set<String> kept = new LinkedHashSet<>();
        for (String file : files) {
            if (file != null && !file.isBlank()) {
                kept.add(file.trim());
            }
        }
        return List.copyOf(kept);
    }
}
