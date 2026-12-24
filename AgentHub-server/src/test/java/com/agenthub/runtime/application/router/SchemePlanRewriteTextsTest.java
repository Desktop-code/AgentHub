package com.agenthub.runtime.application.router;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 计划 / 动态加人重写输入拼装的窄测。所属域：runtime（方案主规划）。
 *
 * <p>锁住：有上一次输出时原稿和错误原因都在；没有输出时只带原因；超长原稿按既有前文上限截断。
 */
class SchemePlanRewriteTextsTest {

    /**
     * 有上一次输出时，完整输入仍在最前，后面带原稿和错误原因。
     */
    @Test
    void rewriteKeepsBaseThenPreviousOutputAndErrors() {
        String previous = "{\"members\":[{\"key\":\"ghost\",\"task\":\"平台外任务\"}]}";
        String payload = SchemePlanRewriteTexts.rewritePayload("用户输入", previous,
                List.of("成员 ghost 不在本轮启用候选内"));

        assertTrue(payload.startsWith("用户输入"), payload);
        assertTrue(payload.contains("【上一次的计划】"), payload);
        assertTrue(payload.contains(previous), payload);
        assertTrue(payload.contains("成员 ghost 不在本轮启用候选内"), payload);
        assertTrue(payload.contains("在上一次计划的基础上修正"), payload);
    }

    /**
     * 上一次没有输出时，仍按原来的方式只带错误原因。
     */
    @Test
    void rewriteWithoutPreviousOutputKeepsErrorsOnly() {
        String payload = SchemePlanRewriteTexts.rewritePayload("用户输入", "  ",
                List.of("计划不能为空，必须输出 members 数组"));

        assertEquals("用户输入\n\n【上一次计划不合法，请整份重写】\n- 计划不能为空，必须输出 members 数组\n只输出完整 JSON，不要解释。",
                payload);
        assertFalse(payload.contains("上一次的计划"), payload);
    }

    /**
     * 超长上一次输出按方案规划前文同一上限截断，不另造一套上限。
     */
    @Test
    void previousOutputUsesExistingHistoryCap() {
        String previous = "x".repeat(SchemePlanRewriteTexts.PREVIOUS_OUTPUT_LIMIT + 20);
        String payload = SchemePlanRewriteTexts.rewritePayload("用户输入", previous, List.of("不合法"));

        assertEquals(SchemePlanPromptFactory.MAX_HISTORY_CHARS, SchemePlanRewriteTexts.PREVIOUS_OUTPUT_LIMIT);
        assertTrue(payload.contains("x".repeat(SchemePlanRewriteTexts.PREVIOUS_OUTPUT_LIMIT - 1) + "…"), payload);
        assertFalse(payload.contains(previous), payload);
    }
}
