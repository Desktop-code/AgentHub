package com.agenthub.eval.domain.service;

import com.agenthub.eval.domain.model.EvalTrialRequest;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.Locale;

/**
 * 用例里声明的工作流人工节点处理方式。所属域：eval 的 domain。
 * <p>只认标识：approve / reject，以及选项 option_id。不按选项展示文字判断。
 * 线程：无状态。
 */
public final class EvalHumanDecl {

    private EvalHumanDecl() {
    }

    /**
     * 从用例 input 读出人工处理声明，写入试跑请求。
     *
     * @param request 试跑请求，非空
     * @param input   用例 input 对象，可空
     */
    public static void fill(EvalTrialRequest request, JsonNode input) {
        if (request == null || input == null || !input.isObject()) {
            return;
        }
        request.setHumanAction(firstText(input, "human_action", "humanAction", "action"));
        request.setHumanOptionId(firstText(input, "human_option_id", "humanOptionId", "option_id", "optionId"));
        request.setHumanReply(firstText(input, "human_reply", "humanReply", "reply"));
        JsonNode nested = input.get("human");
        if (nested != null && nested.isObject()) {
            if (blank(request.getHumanAction())) {
                request.setHumanAction(firstText(nested, "action", "human_action"));
            }
            if (blank(request.getHumanOptionId())) {
                request.setHumanOptionId(firstText(nested, "option_id", "optionId", "human_option_id"));
            }
            if (blank(request.getHumanReply())) {
                request.setHumanReply(firstText(nested, "reply", "human_reply"));
            }
        }
        if (request.getHumanAction() != null) {
            request.setHumanAction(request.getHumanAction().trim().toLowerCase(Locale.ROOT));
        }
    }

    /**
     * 用例是否声明了人工节点怎么处理。
     *
     * @param request 试跑请求
     * @return true 表示声明了动作、选项标识或回复
     */
    public static boolean declared(EvalTrialRequest request) {
        if (request == null) {
            return false;
        }
        return !blank(request.getHumanAction())
                || !blank(request.getHumanOptionId())
                || !blank(request.getHumanReply());
    }

    /**
     * 把选项标识收成人工动作。approve / reject 本身就是标识。
     *
     * @param request 试跑请求
     * @return approve / reject；对不上时返回声明的原文小写
     */
    public static String actionOf(EvalTrialRequest request) {
        if (request == null) {
            return null;
        }
        if (!blank(request.getHumanAction())) {
            return request.getHumanAction().trim().toLowerCase(Locale.ROOT);
        }
        if (!blank(request.getHumanOptionId())) {
            return request.getHumanOptionId().trim().toLowerCase(Locale.ROOT);
        }
        return null;
    }

    private static String firstText(JsonNode node, String... keys) {
        if (node == null || keys == null) {
            return null;
        }
        for (String key : keys) {
            JsonNode value = node.get(key);
            if (value != null && value.isTextual() && !value.asText().isBlank()) {
                return value.asText().trim();
            }
        }
        return null;
    }

    private static boolean blank(String raw) {
        return raw == null || raw.isBlank();
    }
}
