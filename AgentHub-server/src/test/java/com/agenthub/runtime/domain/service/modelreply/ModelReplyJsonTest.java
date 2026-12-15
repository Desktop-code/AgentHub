package com.agenthub.runtime.domain.service.modelreply;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 模型回复取 JSON 四种取法的行为锁。所属域：runtime。
 */
class ModelReplyJsonTest {

    @Test
    void firstValueChoosesEarliestArrayOrObject() {
        assertEquals("[{\"a\":1}]", ModelReplyJson.firstValue("[{\"a\":1}] 说明 {\"x\":0}")
                .orElseThrow().toString());
        assertEquals("{\"x\":0}", ModelReplyJson.firstValue("{\"x\":0} 再给 [1,2]")
                .orElseThrow().toString());
        assertEquals("{\"a\":1}", ModelReplyJson.firstValue("```json\n{\"a\":1}\n```").orElseThrow().toString());
        assertTrue(ModelReplyJson.firstValue("没有 JSON").isEmpty());
        assertTrue(ModelReplyJson.firstValue(null).isEmpty());
    }

    @Test
    void firstObjectStartsAtFirstBraceEvenWhenArrayComesFirst() {
        assertEquals("{\"a\":1}", ModelReplyJson.firstObject("[{\"a\":1}]").orElseThrow().toString());
        assertEquals("{\"a\":1}", ModelReplyJson.firstObject("```json\n{\"a\":1}\n```").orElseThrow().toString());
        assertTrue(ModelReplyJson.firstObject("只有 [1,2]").isEmpty());
    }

    @Test
    void wholeJsonDoesNotExtractFromExplanationText() {
        ModelReplyJson.WholeJson fenced = ModelReplyJson.wholeJson("```json\n{\"a\":1}\n```");
        assertEquals(ModelReplyJson.WholeOutcome.PARSED, fenced.outcome());
        assertNotNull(fenced.node());

        ModelReplyJson.WholeJson leading = ModelReplyJson.wholeJson("说明 {\"a\":1}");
        assertEquals(ModelReplyJson.WholeOutcome.MALFORMED, leading.outcome());

        assertEquals(ModelReplyJson.WholeOutcome.NOT_STRUCTURED, ModelReplyJson.wholeJson("123").outcome());
        assertEquals(ModelReplyJson.WholeOutcome.EMPTY, ModelReplyJson.wholeJson("   ").outcome());
    }

    @Test
    void fencedObjectRequiresRemainingTextToStartWithBrace() {
        ModelReplyJson.FencedObject fenced = ModelReplyJson.fencedObject("```json\n{\"a\":1}\n```");
        assertEquals("{\"a\":1}", fenced.text());
        assertNotNull(fenced.object());

        // 不从说明文字里截对象：保留原文供调用方做纯文本兜底判断
        ModelReplyJson.FencedObject explanation = ModelReplyJson.fencedObject("说明 {\"a\":1}");
        assertEquals("说明 {\"a\":1}", explanation.text());
        assertNull(explanation.object());

        // 开头围栏没有换行时按空文本处理
        assertEquals("", ModelReplyJson.fencedObject("```json").text());
        // 已剥围栏文本上的严格对象读取不再剥围栏
        assertNull(ModelReplyJson.strictObject("```json\n{\"a\":1}\n```"));
        assertFalse(ModelReplyJson.fencedObject("   ").text().length() > 0);
    }
}
