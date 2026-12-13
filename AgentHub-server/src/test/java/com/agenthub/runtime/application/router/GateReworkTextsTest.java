package com.agenthub.runtime.application.router;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 交回修复 / 复检的文案口径。所属域：runtime 的 application（测试）。
 *
 * <p>用户可见正文已统一为「修复」；若模型输入里还留着「补课」，模型会照抄进交付物，
 * 页面就会再次出现「在本轮补课中」这类说法。这里把口径钉住，防止后续改模板时回退。
 */
class GateReworkTextsTest {

    /**
     * 修复输入与复检输入都只说「修复」，不出现「补课」。
     */
    @Test
    void modelInputsUseFixWordingInsteadOfLessonWording() {
        String rework = GateReworkTexts.reworkInput(
                "做一个井字棋页面",
                "上一版缺平局判定",
                "游戏体验检查",
                List.of("补上平局判定"),
                List.of("index.html"));
        String recheck = GateReworkTexts.recheckInput(
                "做一个井字棋页面",
                "不通过：缺平局判定",
                List.of("补上平局判定"),
                "已加平局判定",
                "游戏实现",
                List.of("index.html"));

        assertThat(rework)
                .contains("本轮是检查未通过后的修复")
                .contains("只修复下面的缺口")
                .doesNotContain("补课");
        assertThat(recheck)
                .contains("已按缺口修复")
                .contains("本轮的修复产出")
                .doesNotContain("补课");
    }

    /**
     * 机械交接保持「修复完成，交给…复检」；再次严重偏离也只说「再修复一轮」。
     */
    @Test
    void mechanicalLinesUseFixWording() {
        assertThat(GateReworkTexts.recheckLine("游戏体验检查"))
                .isEqualTo("修复完成，交给游戏体验检查复检");
        assertThat(MaMainCorrectionTexts.deviationAgainLine("游戏玩法设计"))
                .isEqualTo("仍有严重偏离，请游戏玩法设计再修复一轮")
                .doesNotContain("补课");
    }
}
