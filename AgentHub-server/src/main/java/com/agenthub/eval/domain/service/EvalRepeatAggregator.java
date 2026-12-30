package com.agenthub.eval.domain.service;

import com.agenthub.eval.domain.model.EvalVerdict;

import java.util.List;

/**
 * 同一条用例多次重复后的汇总。所属域：eval 的 domain。
 * <p>口径钉死：
 * <ul>
 *   <li>各次都是 {@link EvalVerdict#PASS} → {@link #ALWAYS_PASS}（每次都过）；</li>
 *   <li>有的次数通过、有的次数没有通过 → {@link #PARTIAL_PASS}（部分通过，不算稳定通过）；</li>
 *   <li>各次都没有通过 → {@link #NEVER_PASS}（每次都不过）；</li>
 *   <li>没有断言时各次都是 {@link EvalVerdict#PENDING_ASSERT}，汇总仍是待补断言，不能写成每次都过。</li>
 * </ul>
 * 通过只认 PASS。待补断言、失败、出错、跳过都不算通过。线程：无状态。
 */
public final class EvalRepeatAggregator {

    /** 每次都过 */
    public static final String ALWAYS_PASS = "ALWAYS_PASS";
    /** 部分通过：有通过也有未通过，不能当成稳定通过 */
    public static final String PARTIAL_PASS = "PARTIAL_PASS";
    /** 每次都不过 */
    public static final String NEVER_PASS = "NEVER_PASS";
    /** 没有断言，待补齐 */
    public static final String PENDING_ASSERT = "PENDING_ASSERT";

    private EvalRepeatAggregator() {
    }

    /**
     * 按各次判定汇总。空列表返回 null（尚未跑完）。
     *
     * @param verdicts 每一次重复的判定，顺序与执行序一致
     * @return 汇总码；尚未有任何判定时为 null
     */
    public static String summarize(List<EvalVerdict> verdicts) {
        if (verdicts == null || verdicts.isEmpty()) {
            return null;
        }
        int total = 0;
        int passed = 0;
        int pending = 0;
        for (EvalVerdict one : verdicts) {
            if (one == null) {
                continue;
            }
            total++;
            if (one == EvalVerdict.PASS) {
                passed++;
            } else if (one == EvalVerdict.PENDING_ASSERT) {
                pending++;
            }
        }
        if (total == 0) {
            return null;
        }
        // 没有断言：各次都是待补断言。即使产物跑出来了也不能写成每次都过
        if (pending == total) {
            return PENDING_ASSERT;
        }
        if (passed == total) {
            return ALWAYS_PASS;
        }
        if (passed == 0) {
            return NEVER_PASS;
        }
        return PARTIAL_PASS;
    }

    /**
     * 把汇总落到结果行的门禁判定。部分通过写成 FAIL，避免被算成通过。
     * 单次运行保持该次自己的判定，和现在一样。
     *
     * @param repeatCount 本跑批重复次数
     * @param summary     汇总码
     * @param attempts    各次判定
     * @return 结果行 verdict
     */
    public static EvalVerdict caseVerdict(int repeatCount, String summary, List<EvalVerdict> attempts) {
        if (repeatCount <= 1) {
            if (attempts == null || attempts.isEmpty()) {
                return null;
            }
            return attempts.get(attempts.size() - 1);
        }
        if (ALWAYS_PASS.equals(summary)) {
            return EvalVerdict.PASS;
        }
        if (PENDING_ASSERT.equals(summary)) {
            return EvalVerdict.PENDING_ASSERT;
        }
        if (NEVER_PASS.equals(summary) && allError(attempts)) {
            return EvalVerdict.ERROR;
        }
        // 部分通过与每次都不过都不能进通过桶
        return EvalVerdict.FAIL;
    }

    /**
     * 是否算稳定通过。部分通过返回 false。
     *
     * @param summary 汇总码
     * @return true 仅当每次都过
     */
    public static boolean stablePass(String summary) {
        return ALWAYS_PASS.equals(summary);
    }

    private static boolean allError(List<EvalVerdict> attempts) {
        if (attempts == null || attempts.isEmpty()) {
            return false;
        }
        for (EvalVerdict one : attempts) {
            if (one != EvalVerdict.ERROR) {
                return false;
            }
        }
        return true;
    }
}
