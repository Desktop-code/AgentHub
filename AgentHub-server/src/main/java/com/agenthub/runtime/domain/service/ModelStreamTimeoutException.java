package com.agenthub.runtime.domain.service;

import com.agenthub.runtime.domain.service.limit.LimitHitReasons;

/**
 * 模型流式响应空闲超时。所属域：runtime（模型出站与引擎侧共用的失败类型）。
 *
 * <p>为什么单独一个类型：流式超时在出站层只是一句固定文案，经 AgentScope 的
 * {@code ModelException} 再包一层后，上层按类名再也认不出来，最终被降级成
 * 「模型调用失败」。这里给「流式响应超时」一个可识别的类型，执行器据此映射
 * {@link LimitHitReasons#TIMEOUT}，失败卡才能写真实原因，串行链也才能按时限停链。
 *
 * <p>线程安全：不可变异常，可跨线程传递。文案已脱敏，不含 URL / Key / 响应体。
 */
public class ModelStreamTimeoutException extends RuntimeException {

    /** 用户可见口径：与出站层 error 事件的固定话术保持逐字一致 */
    public static final String SUMMARY = "模型流式响应超时";

    /**
     * @param cause 出站层原因（上游原始摘要只挂在 cause 上，不进用户可见文案）；可空
     */
    public ModelStreamTimeoutException(Throwable cause) {
        super(SUMMARY, cause);
    }

    /**
     * 沿 cause 链判断是否属于流式响应超时。
     *
     * @param error 待判断的异常；可空
     * @return true 表示链上出现过 {@link ModelStreamTimeoutException}
     */
    public static boolean isStreamTimeout(Throwable error) {
        Throwable cursor = error;
        int guard = 0;
        while (cursor != null && guard++ < 16) {
            if (cursor instanceof ModelStreamTimeoutException) {
                return true;
            }
            cursor = cursor.getCause() == cursor ? null : cursor.getCause();
        }
        return false;
    }
}
