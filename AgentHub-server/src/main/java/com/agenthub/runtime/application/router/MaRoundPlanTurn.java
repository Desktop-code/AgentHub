package com.agenthub.runtime.application.router;

/**
 * 当前请求的「轮次键」，只用于拼本轮计划 id。所属域：runtime 的 application。
 *
 * <p>为什么放在线程上下文：planId 的末段要稳定且同轮唯一，但拓扑执行入口的公开签名
 * 已被多套调用方共用；为一个只影响方案计划的键改签名会牵动所有既有调用点。
 * 入口在调用前放置本轮事件序号，拓扑只读一次，退出即清，不跨请求泄漏。
 */
public final class MaRoundPlanTurn {

    private static final ThreadLocal<String> CURRENT = new ThreadLocal<>();

    private MaRoundPlanTurn() {
    }

    /**
     * @param turnKey 本轮稳定键（生产路径用本轮首条事件的 seq）
     */
    public static void begin(String turnKey) {
        if (turnKey == null || turnKey.isBlank()) {
            CURRENT.remove();
            return;
        }
        CURRENT.set(turnKey.trim());
    }

    /**
     * @return 当前轮次键；未放置时为空串
     */
    static String current() {
        String value = CURRENT.get();
        return value == null ? "" : value;
    }

    /** 清理线程上下文；入口 finally 必调。 */
    public static void clear() {
        CURRENT.remove();
    }
}
