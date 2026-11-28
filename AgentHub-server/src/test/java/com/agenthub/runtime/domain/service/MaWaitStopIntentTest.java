package com.agenthub.runtime.domain.service;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 等待卡「停 / 答」规则的判定口径。所属域：runtime 的 domain service。
 *
 * <p>重点锁定：整句都是停用句才判停止；带具体改动的句子（「先不做音效，加悔棋」）
 * 必须判答复，避免用户正常提改动被误杀。
 */
class MaWaitStopIntentTest {

    private static final List<String> OPTIONS = List.of("加音效", "不要音效", "先停在这里");

    /** 整句停用：直接结束本轮，不交给模型。 */
    @Test
    void wholeSentenceStopIntentIsStop() {
        assertEquals(MaWaitStopIntent.Verdict.STOP, MaWaitStopIntent.rule("不做了，停止吧", OPTIONS));
        assertEquals(MaWaitStopIntent.Verdict.STOP, MaWaitStopIntent.rule("停止", OPTIONS));
        assertEquals(MaWaitStopIntent.Verdict.STOP, MaWaitStopIntent.rule("算了", OPTIONS));
        assertEquals(MaWaitStopIntent.Verdict.STOP, MaWaitStopIntent.rule("退出", OPTIONS));
        assertEquals(MaWaitStopIntent.Verdict.STOP, MaWaitStopIntent.rule("不用了", OPTIONS));
        assertEquals(MaWaitStopIntent.Verdict.STOP, MaWaitStopIntent.rule("就这样吧", OPTIONS));
        // 附一句礼貌语不改变「停止」语义
        assertEquals(MaWaitStopIntent.Verdict.STOP, MaWaitStopIntent.rule("谢谢，不用了", OPTIONS));
    }

    /** 明显在回答当前问题：直接按答复继续。 */
    @Test
    void clearAnswerIsAnswer() {
        assertEquals(MaWaitStopIntent.Verdict.ANSWER, MaWaitStopIntent.rule("TypeScript", OPTIONS));
        assertEquals(MaWaitStopIntent.Verdict.ANSWER, MaWaitStopIntent.rule("用 Python 实现", OPTIONS));
        // 带具体改动：虽然出现「不做」，但不是整句停止
        assertEquals(MaWaitStopIntent.Verdict.ANSWER, MaWaitStopIntent.rule("先不做音效，加悔棋", OPTIONS));
    }

    /** 点中已列选项的文案时，即使文案像停用句也按答复继续（由调用方按选项处理）。 */
    @Test
    void listedOptionLabelIsAnswer() {
        assertEquals(MaWaitStopIntent.Verdict.ANSWER, MaWaitStopIntent.rule("先停在这里", OPTIONS));
    }

    /** 简短含糊回复：规则吃不准，交给模型兜底。 */
    @Test
    void ambiguousShortReplyIsUnsure() {
        assertEquals(MaWaitStopIntent.Verdict.UNSURE, MaWaitStopIntent.rule("嗯", OPTIONS));
        assertEquals(MaWaitStopIntent.Verdict.UNSURE, MaWaitStopIntent.rule("随便", OPTIONS));
        // 明确肯定答复不浪费一次出站
        assertEquals(MaWaitStopIntent.Verdict.ANSWER, MaWaitStopIntent.rule("可以", OPTIONS));
    }

    /** 空回复不判停止。 */
    @Test
    void blankReplyIsAnswer() {
        assertEquals(MaWaitStopIntent.Verdict.ANSWER, MaWaitStopIntent.rule("", OPTIONS));
        assertEquals(MaWaitStopIntent.Verdict.ANSWER, MaWaitStopIntent.rule(null, OPTIONS));
    }
}
