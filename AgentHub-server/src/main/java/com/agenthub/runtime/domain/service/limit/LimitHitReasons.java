package com.agenthub.runtime.domain.service.limit;

/**
 * 撞限 finish_reason 常量。所属域：runtime。
 * 写入 session.error_summary / obs.finish_reason，不存配置本身。
 */
public final class LimitHitReasons {

    public static final String TIMEOUT = "timeout";
    public static final String MAX_ROUNDS = "max_rounds";
    public static final String MAX_TOOL_CALLS = "max_tool_calls";
    public static final String MAX_LLM_CALLS = "max_llm_calls";
    public static final String CONSECUTIVE_FAIL = "consecutive_fail_abort";
    public static final String ERROR = "error";
    /** 用户主动中断：不是撞限，也不是失败，串行编排看到它必须停链 */
    public static final String CANCELLED = "cancelled";

    private LimitHitReasons() {
    }
}
