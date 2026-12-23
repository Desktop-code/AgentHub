package com.agenthub.runtime.domain.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 方案会话各环节短版前文。所属域：runtime。
 * 判路由 / 规划只留最近一轮；继承成员留最近两轮；当前用户与摘要必须还在。
 */
class SchemeHistoryTextsTest {

    private static final String HISTORY = """
            【会话摘要】
            已答复询问：实现语言？ → HTML

            【最近对话】
            用户：最早先定需求
            助手：需求已记下
            用户：先做登录页
            助手：登录页已完成
            用户：上一轮问了什么技术栈
            助手：成员结论：使用 Vue
            助手：本轮已完成。

            【当前用户】
            继续加上音效""";

    /**
     * 判路由：摘要 + 最近一轮，更早的「登录页」不得再送进去。
     */
    @Test
    void judgeKeepsSummaryAndLastRoundOnly() {
        String shortened = SchemeHistoryTexts.forJudge(HISTORY);

        assertTrue(shortened.contains("【会话摘要】"), shortened);
        assertTrue(shortened.contains("实现语言"), shortened);
        assertTrue(shortened.contains("上一轮问了什么技术栈"), shortened);
        assertTrue(shortened.contains("成员结论：使用 Vue"), shortened);
        assertTrue(shortened.contains("【当前用户】\n继续加上音效"), shortened);
        assertFalse(shortened.contains("先做登录页"), shortened);
        assertFalse(shortened.contains("登录页已完成"), shortened);
        assertFalse(shortened.contains("最早先定需求"), shortened);
    }

    /**
     * 继承父历史的成员：最近两轮都在，但仍不是更早整段。
     */
    @Test
    void inheritMemberKeepsLastTwoRounds() {
        String shortened = SchemeHistoryTexts.forInheritMember(HISTORY);

        assertTrue(shortened.contains("先做登录页"), shortened);
        assertTrue(shortened.contains("上一轮问了什么技术栈"), shortened);
        assertTrue(shortened.contains("【当前用户】\n继续加上音效"), shortened);
        assertFalse(shortened.contains("最早先定需求"), shortened);
    }

    /**
     * 规划短版与判路由同一轮数：前文比整段历史短。
     */
    @Test
    void plannerHistoryIsShorterThanFullPreview() {
        String shortened = SchemeHistoryTexts.forPlanner(HISTORY);

        assertTrue(shortened.length() < HISTORY.length(), shortened);
        assertTrue(shortened.contains("上一轮问了什么技术栈"), shortened);
        assertFalse(shortened.contains("先做登录页"), shortened);
    }

    /**
     * 没有段标记的纯文本不能按轮切，避免把降级原文或单 Agent 短句切坏。
     */
    @Test
    void plainTextPassesThrough() {
        assertEquals("做个井字棋", SchemeHistoryTexts.forJudge("做个井字棋"));
        assertEquals("做个井字棋", SchemeHistoryTexts.forInheritMember("做个井字棋"));
    }
}
