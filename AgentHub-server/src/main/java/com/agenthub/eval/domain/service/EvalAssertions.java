package com.agenthub.eval.domain.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 用例断言是否齐备。所属域：eval 的 domain。
 * <p>没有断言的用例不能当成通过，也不能进门禁；页面标「待补断言」。
 * 线程：无状态。
 */
public final class EvalAssertions {

    private EvalAssertions() {
    }

    /**
     * 判断断言 JSON 文本是否缺失或空数组。
     *
     * @param assertionsJson 库内文本，可空
     * @param json           解析器
     * @return true 表示还没有可执行的断言
     */
    public static boolean missing(String assertionsJson, ObjectMapper json) {
        if (assertionsJson == null || assertionsJson.isBlank()) {
            return true;
        }
        try {
            return missing(json.readTree(assertionsJson));
        } catch (Exception ex) {
            // 脏 JSON 不当成「没断言」：交给 RuleScorer 按非法结构失败
            return false;
        }
    }

    /**
     * 判断断言节点是否缺失或空数组。
     *
     * @param assertions 节点，可空
     * @return true 表示还没有可执行的断言
     */
    public static boolean missing(JsonNode assertions) {
        if (assertions == null || assertions.isNull() || assertions.isMissingNode()) {
            return true;
        }
        return assertions.isArray() && assertions.isEmpty();
    }
}
