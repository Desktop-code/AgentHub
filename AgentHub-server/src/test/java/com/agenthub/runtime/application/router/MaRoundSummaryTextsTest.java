package com.agenthub.runtime.application.router;

import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 模型综述的结构化输入与输出解析。所属域：runtime。
 *
 * <p>锁住三件事：只喂收口 JSON 的结构化字段、不喂成员全文 / 思考 / 工具轨迹；
 * 正常 JSON 回复能解析；坏 JSON 或空回复按未生成降级。
 */
class MaRoundSummaryTextsTest {

    @Test
    void inputContainsOnlyStructuredClosingFields() {
        String closingJson = "{\"roundClosing\":true,\"planId\":\"p1\","
                + "\"text\":\"游戏实现：已写好\","
                + "\"lanes\":[{\"label\":\"线路 1\",\"members\":["
                + "{\"name\":\"游戏实现\",\"conclusion\":\"已写好\"},"
                + "{\"name\":\"验收检查\",\"conclusion\":\"通过：可以下载\"}]}],"
                + "\"artifacts\":[{\"fileName\":\"game.html\",\"size\":2048,"
                + "\"participantId\":\"a1\",\"participantName\":\"游戏实现\"}]}";

        String input = MaRoundSummaryTexts.summaryInput(closingJson);

        assertTrue(input.contains("线路 1"), input);
        assertTrue(input.contains("游戏实现：已写好"), input);
        assertTrue(input.contains("验收检查：通过：可以下载"), input);
        assertTrue(input.contains("game.html"), input);
        assertTrue(input.contains("2.0 KB"), input);
        assertTrue(input.contains("游戏实现"), input);
        // 成员全文、思考、工具轨迹都不在收口 JSON 里，输入里也不允许出现
        assertFalse(input.contains("assistantText"), input);
        assertFalse(input.contains("tool"), input);
        assertFalse(input.contains("thinking"), input);
    }

    @Test
    void inputSkipsUnstructuredText() {
        // 不是合法 JSON：宁可不综述，也不把原始串灌给模型
        assertEquals("", MaRoundSummaryTexts.summaryInput("游戏实现：已写好"));
        assertEquals("", MaRoundSummaryTexts.summaryInput(""));
    }

    @Test
    void parsesJsonSummary() {
        Optional<String> summary = MaRoundSummaryTexts.parse("{\"summary\":\"  本轮已完成实现。  \"}");
        assertTrue(summary.isPresent());
        assertEquals("本轮已完成实现。", summary.get());
    }

    @Test
    void parsesFencedJsonSummary() {
        Optional<String> summary = MaRoundSummaryTexts.parse("```json\n{\"summary\":\"检查通过\"}\n```");
        assertTrue(summary.isPresent());
        assertEquals("检查通过", summary.get());
    }

    @Test
    void dropsBrokenJsonButKeepsPlainText() {
        // 机器 JSON 坏了：不能把半截 JSON 露到卡片上
        assertTrue(MaRoundSummaryTexts.parse("{\"summary\":").isEmpty());
        // 模型漏掉契约、直接给一句中文：按纯文本兜底
        assertEquals(Optional.of("本轮已完成实现。"), MaRoundSummaryTexts.parse("本轮已完成实现。"));
    }

    @Test
    void emptyReplyIsNotASummary() {
        assertTrue(MaRoundSummaryTexts.parse("").isEmpty());
        assertTrue(MaRoundSummaryTexts.parse(null).isEmpty());
        assertTrue(MaRoundSummaryTexts.parse("{\"summary\":\"   \"}").isEmpty());
    }
}
