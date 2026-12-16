package com.agenthub.workflow.domain.service;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 「上一轮已确认的答复」在本次运行输入里的读取口径。所属域：workflow 的 domain。
 *
 * <p>为什么需要单独一层：用户在上一轮回答过某一步的询问，下一轮接着同一份结果继续做时，
 * 这句话本身不会再写出那个选择。若只让条件边看当前这句话的字面内容、让询问节点照常出站，
 * 同一个已经确认过的问题就会被再问一遍。
 *
 * <p>口径：
 * <ul>
 *   <li>答复正文仍写进平台既有的 {@code input.reply}，并标 {@code replyCarried}；
 *       条件边与后续节点的入参映射本来就读它，不新增第二套取值路径；</li>
 *   <li>答复只对<b>上一轮真的问过并被回答的那几步</b>生效：{@code input.replyNodes} 记下节点编码，
 *       这些询问节点直接以沿用答复收口、不再出站重问；其它询问节点照常提问，
 *       不会被一次沿用把整张图的询问全部吞掉。</li>
 * </ul>
 *
 * <p>纯静态、无状态、零出站，可直接单测。
 */
public final class WorkflowCarriedAnswer {

    /** 输入里的标记：reply 是上一轮沿用来的 */
    public static final String FLAG_KEY = WorkflowContinuation.CARRIED_FLAG_KEY;

    /** 输入里沿用来的答复属于哪几步询问（节点原始编码数组） */
    public static final String NODES_KEY = WorkflowContinuation.REPLY_NODES_KEY;

    private WorkflowCarriedAnswer() {
    }

    /**
     * 本次运行是否带着上一轮沿用的答复，且这份答复属于给定节点。
     *
     * @param ctx      求值上下文（{@code {input, outputs, vars}}）；可空
     * @param nodeCode 当前节点的原始编码；可空
     * @return true 表示这个询问节点不必再出站重问
     */
    public static boolean carriedFor(JsonNode ctx, String nodeCode) {
        if (nodeCode == null || nodeCode.isBlank()) {
            return false;
        }
        JsonNode input = inputOf(ctx);
        if (input == null) {
            return false;
        }
        JsonNode flag = input.get(FLAG_KEY);
        if (flag == null || !flag.asBoolean(false)) {
            return false;
        }
        if (carriedText(ctx).isEmpty()) {
            return false;
        }
        JsonNode nodes = input.get(NODES_KEY);
        if (nodes == null || !nodes.isArray()) {
            return false;
        }
        String wanted = nodeCode.trim();
        for (JsonNode item : nodes) {
            if (item != null && item.isTextual() && wanted.equals(item.asText("").trim())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 沿用过来的答复正文。
     *
     * @param ctx 求值上下文；可空
     * @return 去空白后的答复；没有时为空串
     */
    public static String carriedText(JsonNode ctx) {
        JsonNode input = inputOf(ctx);
        return input == null ? "" : text(input.get(WorkflowContinuation.REPLY_KEY));
    }

    private static JsonNode inputOf(JsonNode ctx) {
        JsonNode input = ctx == null ? null : ctx.get("input");
        return input != null && input.isObject() ? input : null;
    }

    private static String text(JsonNode node) {
        return node == null || !node.isTextual() ? "" : node.asText("").trim();
    }
}
