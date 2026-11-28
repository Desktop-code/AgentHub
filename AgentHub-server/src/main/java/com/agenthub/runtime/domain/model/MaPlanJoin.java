package com.agenthub.runtime.domain.model;

/**
 * 计划中多路汇合的约定。所属域：runtime。
 *
 * <p>本刀只跑单路串行，默认 {@link #WAIT_ALL}；并行调度、超时降级与部分成功
 * 的判定在下一刀接执行器。字段先定好，避免以后把计划结构推翻重做。
 *
 * @param policy        汇合策略：WAIT_ALL / WAIT_ANY
 * @param timeoutPolicy 超时策略：TIMEOUT_DEGRADE（降级继续）/ TIMEOUT_FAIL（整轮失败）
 * @param partialPolicy 部分成功策略：PARTIAL_SUCCESS（保留成功路）/ ALL_OR_FAIL（任一路失败即失败）
 */
public record MaPlanJoin(String policy, String timeoutPolicy, String partialPolicy) {

    /** 等所有并行路完成后再汇合（默认）。 */
    public static final String WAIT_ALL = "WAIT_ALL";

    /** 任一路成功即可汇合；其余路仍可继续收尾。 */
    public static final String WAIT_ANY = "WAIT_ANY";

    /** 超时后降级：用已成功的路继续，不整轮失败。 */
    public static final String TIMEOUT_DEGRADE = "TIMEOUT_DEGRADE";

    /** 超时按失败处理：不拿半份结果冒充完整结果。 */
    public static final String TIMEOUT_FAIL = "TIMEOUT_FAIL";

    /** 部分成功可接受：保留已成功路并说明缺口。 */
    public static final String PARTIAL_SUCCESS = "PARTIAL_SUCCESS";

    /** 任一路失败即整轮失败。 */
    public static final String ALL_OR_FAIL = "ALL_OR_FAIL";

    /** 单路串行默认：等齐、超时降级、允许部分成功（现有串行「失败继续」口径）。 */
    public static final MaPlanJoin DEFAULT = new MaPlanJoin(WAIT_ALL, TIMEOUT_DEGRADE, PARTIAL_SUCCESS);

    /** 防御性归一：未知策略回落默认值。 */
    public MaPlanJoin {
        policy = WAIT_ANY.equals(policy) ? WAIT_ANY : WAIT_ALL;
        timeoutPolicy = TIMEOUT_FAIL.equals(timeoutPolicy) ? TIMEOUT_FAIL : TIMEOUT_DEGRADE;
        partialPolicy = ALL_OR_FAIL.equals(partialPolicy) ? ALL_OR_FAIL : PARTIAL_SUCCESS;
    }
}
