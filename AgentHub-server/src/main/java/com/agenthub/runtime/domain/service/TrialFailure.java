package com.agenthub.runtime.domain.service;

import com.agenthub.runtime.domain.service.limit.LimitHitReasons;

/**
 * 运行执行失败。所属域：runtime。文案会进 error_summary，禁止携带密钥和堆栈。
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
     * 起源日志与追踪就只能记到一句业务文案，「连通测成功、试跑失败」这类问题会看不出真正原因。
     * 注意：完整堆栈只在起源打一次；上层 catch 只写 {@code CauseDigest} 一行摘要，
     * 不要把本异常再当 Throwable 传给 {@code log.warn}，否则同一个 cause 栈会重复打印。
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
     * 失败异常的展示文案：已映射的 {@link TrialFailure} 用它自己的脱敏口径，
     * 其它引擎 / 网络异常再走一次边界清洗。
     *
     * <p>为什么不能一律走 {@code UserFacingText.safeMessage}：它会把「链上含超时类异常」
     * 判成基础设施故障并换成固定兜底句，{@code TrialFailure("模型流式响应超时")} 会被
     * 改写成「子 Agent 执行失败」，失败卡上就再也看不到真实原因。TrialFailure 的文案
     * 在构造时已经按「可进 error_summary」的纪律脱敏，这里直接采用。
     *
     * @param error    原始异常；可空
     * @param fallback 清洗后仍无实义时的兜底句
     * @return 可直接展示的一句中文说明
     */
    public static String userText(Throwable error, String fallback) {
        if (error instanceof TrialFailure failure
                && failure.getMessage() != null && !failure.getMessage().isBlank()) {
            return failure.getMessage().trim();
        }
        return com.agenthub.common.text.UserFacingText.safeMessage(error, fallback);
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
        int guard = 0;
        while (cause != null && guard++ < 16) {
            if (cause instanceof TrialFailure failure && failure.isCancelled()) {
                return true;
            }
            cause = cause.getCause() == cause ? null : cause.getCause();
        }
        return false;
    }

    /**
     * 沿 cause 链判断一个运行时异常是否是撞限超时。
     *
     * <p>与 {@link #isCancelled()} 同一套「中间可以再包一层」的口径：执行器把
     * 流式超时 / 墙钟超时映射成 {@code TrialFailure(..., timeout)}，串行编排据此停链，
     * 不能把没写完的终答当成「已完成」交给下一位成员。
     *
     * @param error 运行中抛出的异常；可空
     * @return true 表示这次异常源于时限
     */
    public static boolean isTimeout(Throwable error) {
        Throwable cause = error;
        int guard = 0;
        while (cause != null && guard++ < 16) {
            if (cause instanceof TrialFailure failure
                    && LimitHitReasons.TIMEOUT.equals(failure.finishReason)) {
                return true;
            }
            cause = cause.getCause();
        }
        return false;
    }
}
