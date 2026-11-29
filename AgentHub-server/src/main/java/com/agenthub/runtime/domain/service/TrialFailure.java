package com.agenthub.runtime.domain.service;

/**
 * 试跑执行失败。所属域：runtime。文案会进 error_summary，禁止携带密钥和堆栈。
 * finishReason 供 obs 写入，撞限时用 timeout / max_rounds 等明确值。
 */
public class TrialFailure extends RuntimeException {

    private final String finishReason;

    /**
     * @param message 已脱敏的失败说明
     */
    public TrialFailure(String message) {
        this(message, LimitHitReasons.ERROR, null);
    }

    /**
     * @param message      已脱敏的失败说明
     * @param finishReason obs.finish_reason，如 timeout、max_rounds
     */
    public TrialFailure(String message, String finishReason) {
        this(message, finishReason, null);
    }

    /**
     * 带上原始异常，供日志打全栈与追踪写脱敏 cause。
     *
     * <p>为什么需要它：多数场景先把上游异常转成人话再抛，若不带 cause，
     * 上层 {@code log.warn(..., ex)} 就只能打到一句业务文案，
     * 「连通测成功、试跑失败」这类问题会看不出真正原因。
     *
     * @param message      已脱敏的失败说明，会进 error_summary
     * @param finishReason obs.finish_reason，如 timeout、max_rounds；空则按 error
     * @param cause        原始异常，可空；<b>只用于日志与追踪</b>，不写用户可见文案
     */
    public TrialFailure(String message, String finishReason, Throwable cause) {
        super(message, cause);
        this.finishReason = finishReason == null || finishReason.isBlank()
                ? LimitHitReasons.ERROR : finishReason.trim();
    }

    /**
     * @return 写入观测的结束原因
     */
    public String getFinishReason() {
        return finishReason;
    }

    /**
     * 是否是用户中断。
     *
     * <p>中断与超时 / 模型错误是两条终态：串行编排看到它必须立即停链，
     * 不能再把被中断的成员当成「失败继续」交给下一位。
     *
     * @return true 表示本轮由用户主动停止
     */
    public boolean isCancelled() {
        return LimitHitReasons.CANCELLED.equals(finishReason);
    }

    /**
     * 沿 cause 链判断一个运行时异常是否是用户中断。
     *
     * <p>执行器会把引擎异常包成 {@code TrialFailure("已中断","cancelled")}；
     * 中间层可能再包一层，因此按 cause 链找同一结束原因。
     *
     * @param error 运行中抛出的异常；可空
     * @return true 表示这次异常源于用户中断
     */
    public static boolean isCancelled(Throwable error) {
        Throwable cause = error;
        while (cause != null) {
            if (cause instanceof TrialFailure failure && failure.isCancelled()) {
                return true;
            }
            cause = cause.getCause();
        }
        return false;
    }
}
