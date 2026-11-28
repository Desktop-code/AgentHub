package com.agenthub.runtime.application.router;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 等待卡判定提示词与模型输出解析。所属域：runtime 的 application（MA 专用）。
 *
 * <p>锁定：模型只回机器 JSON；解析优先读 decision 字段；
 * 输出为空 / 只有 ANSWER 时绝不判成停止（避免误杀正常答复）。
 */
class MaWaitStopTextsTest {

    /** 提示词只许判定，不许写交接句 / 规划下一步。 */
    @Test
    void systemPromptOnlyAsksStopOrAnswer() {
        String prompt = MaWaitStopTexts.systemPrompt();
        assertTrue(prompt.contains("{\"decision\":\"STOP\"}"));
        assertTrue(prompt.contains("{\"decision\":\"ANSWER\"}"));
        assertTrue(prompt.contains("不要写交接句"));
    }

    /** 判定输入带上问题、选项与用户原话。 */
    @Test
    void judgeInputCarriesQuestionOptionsAndReply() {
        String input = MaWaitStopTexts.judgeInput("要不要加音效？", List.of("加音效", "不要音效"), "先不做音效，加悔棋");
        assertTrue(input.contains("要不要加音效？"));
        assertTrue(input.contains("加音效 / 不要音效"));
        assertTrue(input.contains("先不做音效，加悔棋"));
    }

    /** decision 字段优先；ANSWER / 空输出一律不判停止。 */
    @Test
    void decisionFieldWinsAndEmptyIsNotStop() {
        assertTrue(MaWaitStopTexts.isStop("{\"decision\":\"STOP\"}"));
        assertFalse(MaWaitStopTexts.isStop("{\"decision\":\"ANSWER\"}"));
        assertFalse(MaWaitStopTexts.isStop(""));
        assertFalse(MaWaitStopTexts.isStop(null));
        // 没有 JSON 契约时的兜底：明确答继续不判停止
        assertFalse(MaWaitStopTexts.isStop("ANSWER：用户在回答实现语言"));
    }
}
