package com.agenthub.runtime.application.router;

import java.util.ArrayList;
import java.util.List;

/**
 * 方案串行续跑「已跑完成员」的落库旁路。所属域：runtime 的 application。
 *
 * <p>为什么需要它：{@link ChildRunner#runFixedSequence} 只有正常返回才把 outcomes 交给调用方。
 * 续跑中途一旦抛错（撞限、超时、计划错位），前面已经跑完的设计 / 实现 / 检查结果会随异常一起丢失，
 * 续跑入口只能写一条失败说明，刷新后后半段卡片全没——这正是「直播里有、回放只剩询问卡」的直接原因。
 * 本类在串行循环里逐位抄下已完成的结果，异常或提前终止时由续跑入口取走补写事件。
 *
 * <p>与 {@link MaRoundPlanJournal} 的分工：那个只抄 PLAN / STEP 帧，本类只抄成员回合；
 * 两者都在入口统一落库，失败路径可以分别 drain。
 *
 * <p>线程模型：只在请求线程内 begin / record / drain / clear，不跨请求、不跨线程。
 * 只有续跑入口 begin；首轮与并行路径不 begin，{@link #record(ChildOutcome)} 是空操作，行为不变。
 */
public final class MaRoundOutcomeJournal {

    /**
     * 一条续跑串行的记录：所属嵌套深度 + 已跑完成员 + 提前终止原因。
     *
     * <p>深度只在 begin 时锁定：嵌套方案内部再进一层串行时深度不同，
     * 不会被外层那条链误抄进来，落库时也就不会把子方案的成员挂到父方案上。
     */
    private static final class State {

        /** 本链所处的嵌套深度（{@link MaNestedContext#depth()}）。 */
        private final int depth;

        /** 已跑完成的成员结果，按执行顺序。 */
        private final List<ChildOutcome> outcomes = new ArrayList<>();

        /** 提前终止原因；正常跑完为空串。 */
        private String stopReason = "";

        private State(int depth) {
            this.depth = depth;
        }
    }

    /** 当前续跑链的记录；不在续跑中时为 null。 */
    private static final ThreadLocal<State> CURRENT = new ThreadLocal<>();

    private MaRoundOutcomeJournal() {
    }

    /**
     * 开始记录一条续跑串行链。
     *
     * @param depth 本链所处的嵌套深度；与 {@link MaNestedContext#depth()} 同口径
     */
    public static void begin(int depth) {
        CURRENT.set(new State(Math.max(0, depth)));
    }

    /**
     * 抄下一位已跑完的成员。
     *
     * <p>不做任何业务判断：失败 / 跳过也照抄，入口按 outcome 自己的 error 落成可见失败段。
     *
     * @param outcome 该步结果；为空或深度不符时忽略
     */
    static void record(ChildOutcome outcome) {
        State state = CURRENT.get();
        if (state == null || outcome == null || state.depth != MaNestedContext.depth()) {
            return;
        }
        state.outcomes.add(outcome);
    }

    /**
     * 标记本链因某一步失败而提前终止（后面不再执行）。
     *
     * <p>只记原因，不改已抄下的结果：调用方仍要把这些成员落库，再写失败收口。
     *
     * @param reason 用户可读的停止原因；空则忽略
     */
    public static void stop(String reason) {
        State state = CURRENT.get();
        if (state == null || reason == null || reason.isBlank()) {
            return;
        }
        state.stopReason = reason.trim();
    }

    /**
     * 取走已抄下的成员结果；不清 begin 状态，便于失败路径在补写正文后再统一收口。
     *
     * @return 按执行顺序的结果副本；未开始或已取空时为空列表
     */
    public static List<ChildOutcome> drain() {
        State state = CURRENT.get();
        if (state == null || state.outcomes.isEmpty()) {
            return List.of();
        }
        List<ChildOutcome> out = List.copyOf(state.outcomes);
        state.outcomes.clear();
        return out;
    }

    /**
     * @return 本链提前终止的原因；正常跑完或未记录时为空串
     */
    public static String stopReason() {
        State state = CURRENT.get();
        return state == null ? "" : state.stopReason;
    }

    /** 本轮结束：丢弃旁路，避免线程复用把上一轮结果带进下一轮。 */
    public static void clear() {
        CURRENT.remove();
    }
}
