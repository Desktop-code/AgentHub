package com.agenthub.eval.domain.service;

import com.agenthub.eval.domain.model.EvalVerdict;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * 重复运行汇总口径。所属域：eval。
 * <p>部分通过不能写成每次都过；没有断言不能写成每次都过。
 */
class EvalRepeatAggregatorTest {

    /**
     * 各次都通过 → 每次都过。
     */
    @Test
    void allPassIsAlwaysPass() {
        assertEquals(EvalRepeatAggregator.ALWAYS_PASS,
                EvalRepeatAggregator.summarize(List.of(EvalVerdict.PASS, EvalVerdict.PASS, EvalVerdict.PASS)));
        assertEquals(EvalVerdict.PASS, EvalRepeatAggregator.caseVerdict(3, EvalRepeatAggregator.ALWAYS_PASS,
                List.of(EvalVerdict.PASS, EvalVerdict.PASS, EvalVerdict.PASS)));
    }

    /**
     * 有通过也有未通过 → 部分通过，门禁判定不是 PASS。
     */
    @Test
    void mixedPassAndFailIsPartialNotAlwaysPass() {
        String summary = EvalRepeatAggregator.summarize(
                List.of(EvalVerdict.PASS, EvalVerdict.FAIL, EvalVerdict.PASS));
        assertEquals(EvalRepeatAggregator.PARTIAL_PASS, summary);
        assertNotEquals(EvalRepeatAggregator.ALWAYS_PASS, summary);
        assertFalse(EvalRepeatAggregator.stablePass(summary));
        assertEquals(EvalVerdict.FAIL, EvalRepeatAggregator.caseVerdict(3, summary,
                List.of(EvalVerdict.PASS, EvalVerdict.FAIL, EvalVerdict.PASS)));
    }

    /**
     * 各次都未通过 → 每次都不过。
     */
    @Test
    void allFailIsNeverPass() {
        assertEquals(EvalRepeatAggregator.NEVER_PASS,
                EvalRepeatAggregator.summarize(List.of(EvalVerdict.FAIL, EvalVerdict.FAIL)));
        assertEquals(EvalVerdict.FAIL, EvalRepeatAggregator.caseVerdict(2, EvalRepeatAggregator.NEVER_PASS,
                List.of(EvalVerdict.FAIL, EvalVerdict.FAIL)));
    }

    /**
     * 没有断言：汇总仍是待补断言，不能写成每次都过。
     */
    @Test
    void pendingAssertNeverBecomesAlwaysPass() {
        String summary = EvalRepeatAggregator.summarize(
                List.of(EvalVerdict.PENDING_ASSERT, EvalVerdict.PENDING_ASSERT));
        assertEquals(EvalRepeatAggregator.PENDING_ASSERT, summary);
        assertNotEquals(EvalRepeatAggregator.ALWAYS_PASS, summary);
        assertEquals(EvalVerdict.PENDING_ASSERT, EvalRepeatAggregator.caseVerdict(2, summary,
                List.of(EvalVerdict.PENDING_ASSERT, EvalVerdict.PENDING_ASSERT)));
    }
}
