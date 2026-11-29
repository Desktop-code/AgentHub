package com.agenthub.runtime.application.router;

/**
 * 当前线程正在执行的方案本轮计划。所属域：runtime 的 application。
 *
 * <p>为什么用线程上下文：{@link ChildRunner#runFixedSequence} 是固定串行、路由后串行、
 * 续跑共用的执行链，为「方案计划步骤」给公开签名加参数会牵动所有调用点。
 * 拓扑在进入串行前绑定跟踪器，退出即清；嵌套方案 / 并行链不绑定，行为与现网一致。
 */
public final class MaRoundPlanScope {

    private static final ThreadLocal<SchemeRoundPlanTracker> CURRENT = new ThreadLocal<>();

    private MaRoundPlanScope() {
    }

    /**
     * @param tracker 本轮方案计划跟踪器；可空
     */
    public static void bind(SchemeRoundPlanTracker tracker) {
        if (tracker == null) {
            CURRENT.remove();
            return;
        }
        CURRENT.set(tracker);
    }

    /**
     * @return 当前跟踪器；未绑定为空
     */
    public static SchemeRoundPlanTracker current() {
        return CURRENT.get();
    }

    /** 清理线程上下文；拓扑 finally 必调。 */
    public static void clear() {
        CURRENT.remove();
    }
}
