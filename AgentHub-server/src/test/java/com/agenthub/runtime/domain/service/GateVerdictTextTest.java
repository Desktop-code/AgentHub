package com.agenthub.runtime.domain.service;

import com.agenthub.runtime.domain.model.MaGateResult;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 检查文本结论识别。所属域：runtime 的测试。
 *
 * <p>只覆盖闸门结算的识别口径：模型没调结论工具、但正文或结论字段以
 * 「通过：/不通过：」起头时，必须认成可执行结论；缺原因、正文中段、长文都不认。
 */
class GateVerdictTextTest {

    /**
     * 正文第一行「通过：原因」：认成 PASS，原因原样带出。
     */
    @Test
    void passLineIsExecutableVerdict() {
        MaGateResult result = GateVerdictText.parse(null, "通过：棋盘、落子、胜负判定都正常，可以收口。");

        assertNotNull(result);
        assertEquals(MaGateResult.PASS, result.verdict());
        assertEquals("棋盘、落子、胜负判定都正常，可以收口。", result.reason());
        assertEquals("通过：棋盘、落子、胜负判定都正常，可以收口。", result.displayLine());
    }

    /**
     * 半角冒号、行首缩进和 Markdown 强调都按同一结论识别。
     */
    @Test
    void punctuationAndMarkdownNoiseDoNotBlockVerdict() {
        MaGateResult result = GateVerdictText.parse(null, "  **通过: 规则都满足**");

        assertNotNull(result);
        assertEquals(MaGateResult.PASS, result.verdict());
        assertEquals("规则都满足", result.reason());
    }

    /**
     * 「不通过：原因」：认成 FAIL，原因同时作为唯一未满足条件，回修有目标。
     */
    @Test
    void failLineBecomesReworkableVerdict() {
        MaGateResult result = GateVerdictText.parse(null, "不通过：没有平局判定。");

        assertNotNull(result);
        assertEquals(MaGateResult.FAIL, result.verdict());
        assertEquals(List.of("没有平局判定。"), result.unmet());
        assertTrue(result.failedWithUnmet());
        assertEquals("不通过：没有平局判定。", result.displayLine());
    }

    /**
     * 结论字段优先：字段写通过、正文写不通过时，以字段为准。
     */
    @Test
    void conclusionFieldWinsOverBody() {
        MaGateResult result = GateVerdictText.parse("通过：字段结论", "不通过：正文结论");

        assertNotNull(result);
        assertEquals(MaGateResult.PASS, result.verdict());
        assertEquals("字段结论", result.reason());
    }

    /**
     * 结论字段自己带换行（说明 + 通过）：也要认，不能只认单行字段。
     */
    @Test
    void multiLineConclusionFieldAcceptsLeadingVerdict() {
        MaGateResult result = GateVerdictText.parse("已读取 gomoku.html。\n\n通过：落子声音已接入。", null);

        assertNotNull(result);
        assertEquals(MaGateResult.PASS, result.verdict());
        assertEquals("落子声音已接入。", result.reason());
    }

    /**
     * 结论不必是第一行，但必须仍在正文最前面的几条非空行里。
     */
    @Test
    void verdictAfterShortPreambleIsAccepted() {
        MaGateResult result = GateVerdictText.parse(null,
                "已读取 gomoku.html（407 行）。\n\n通过：落子声音已接入，交互正常。");

        assertNotNull(result);
        assertEquals(MaGateResult.PASS, result.verdict());
        assertEquals("落子声音已接入，交互正常。", result.reason());
    }

    /**
     * 原因写得长一点仍认结论：只截断展示，不因为长度重新停等。
     */
    @Test
    void longReasonIsTruncatedNotRejected() {
        String longReason = "规则都满足。".repeat(80);
        MaGateResult result = GateVerdictText.parse(null, "通过：" + longReason);

        assertNotNull(result);
        assertEquals(MaGateResult.PASS, result.verdict());
        assertTrue(result.reason().length() <= GateVerdictText.MAX_LINE_LENGTH);
        assertTrue(result.reason().endsWith("…"), "超长原因用省略号截断");
    }

    /**
     * 只写「通过：」没有原因：仍然缺结论，不能当通过。
     */
    @Test
    void verdictWithoutReasonIsNotExecutable() {
        assertNull(GateVerdictText.parse(null, "通过："));
        assertNull(GateVerdictText.parse(null, "不通过：   "));
    }

    /**
     * 任意长文、正文中段出现「通过」都不算：避免把总结里的引用当成验收结论。
     */
    @Test
    void longProseAndMidLineVerdictAreNotAccepted() {
        String longBody = "## 走查记录\n\n"
                + "我逐段看了棋盘绘制、落子逻辑、胜负判定和音效接入，整体没有明显阻塞。\n"
                + "另外，报告里引用了一句「通过：旧版本结论」，但这不是本轮验收。\n"
                + "通过：真正的结论藏在长文后面。";

        assertNull(GateVerdictText.parse(null, longBody));
        assertNull(GateVerdictText.parse(null, "结论是：通过：规则都满足"));
    }

    /**
     * 空输入 / 只有空白：不产生结论，调用方继续走缺结论停等。
     */
    @Test
    void blankInputHasNoVerdict() {
        assertNull(GateVerdictText.parse(null, null));
        assertNull(GateVerdictText.parse("", "   \n\n"));
    }
}
