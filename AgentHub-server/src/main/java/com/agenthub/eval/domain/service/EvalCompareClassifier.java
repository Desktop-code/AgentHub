package com.agenthub.eval.domain.service;

import com.agenthub.eval.domain.model.EvalVerdict;

/**
 * 两次跑批按用例对齐后的对比分类。所属域：eval 的 domain。
 * <p>口径：
 * <ul>
 *   <li>任一侧 ERROR，或一侧缺结果 → 出错；</li>
 *   <li>改前通过、改后未通过（含待补断言 / 失败 / 跳过）→ 变差；</li>
 *   <li>改前未通过、改后通过 → 修复；</li>
 *   <li>其余 → 不变。</li>
 * </ul>
 * 待补断言不算通过。线程：无状态。
 */
public final class EvalCompareClassifier {

    /** 变差 */
    public static final String WORSE = "WORSE";
    /** 修复 */
    public static final String FIXED = "FIXED";
    /** 不变 */
    public static final String SAME = "SAME";
    /** 出错 */
    public static final String ERROR = "ERROR";

    private EvalCompareClassifier() {
    }

    /**
     * 按两侧判定分类。
     *
     * @param before 改前判定，可空
     * @param after  改后判定，可空
     * @return WORSE / FIXED / SAME / ERROR
     */
    public static String classify(EvalVerdict before, EvalVerdict after) {
        if (before == EvalVerdict.ERROR || after == EvalVerdict.ERROR || before == null || after == null) {
            return ERROR;
        }
        boolean beforePass = before == EvalVerdict.PASS;
        boolean afterPass = after == EvalVerdict.PASS;
        if (beforePass && !afterPass) {
            return WORSE;
        }
        if (!beforePass && afterPass) {
            return FIXED;
        }
        return SAME;
    }

    /**
     * 是否算「通过」。待补断言、失败、出错、跳过都不算。
     *
     * @param verdict 判定
     * @return true 仅当 PASS
     */
    public static boolean passed(EvalVerdict verdict) {
        return verdict == EvalVerdict.PASS;
    }
}
