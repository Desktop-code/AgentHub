package com.agenthub.runtime.domain.model;

import java.util.List;

/**
 * 计划执行模式下的一份计划快照。所属域：runtime。
 * 同时用于：SSE 出站（前端渲染结构化步骤列表）、PLAN 事件正文（落库 JSON）、
 * 以及待批准计划的内存登记项。步骤顺序是名单 / 计划位置，执行顺序由
 * {@link MaRoundPlan#members()} 的 dependsOn 决定，禁止把数组下标当执行进度。
 *
 * <p>planId 是本次计划的稳定标识，随计划一起下发并落进 JSON。计划状态变化时
 * 会再写一条同 planId 的 PLAN 事件（不再重复 steps），前端按 planId 原位更新那张计划卡，
 * 避免时间线上堆出多张互相矛盾的「计划」。
 *
 * <p>{@link #maPlan} 只在业务方案的本轮计划里非空：它是「方案主给一组子 Agent 排人」
 * 的完整模型（成员 / 闸门 / join / 光标），单 Agent 的 PLAN_AND_EXECUTE 仍只填前三列。
 *
 * <p>{@link #replannedRoute} 与 {@link #addedKeys} 只服务动态补人的展示：
 * 前者是「重排后的路线」（成员顺序按展示重排，执行仍只看 dependsOn），
 * 后者标出本次补进来的成员。第一轮规划条只读计划成员减去这些键，补上的人不画进那一条；
 * 两个字段都留空时（未补人 / 旧事件）形状与改前完全一致。
 *
 * @param planId          本次计划标识；由规划步骤生成，同一轮内稳定
 * @param state           计划所处阶段
 * @param steps           按 seq 升序的步骤；状态更新事件里为空表示「沿用已有步骤」
 * @param maPlan          业务方案本轮计划；单 Agent 计划为空
 * @param replannedRoute  重排后的路线（完整成员，展示顺序）；空表示与计划原顺序一致
 * @param addedKeys       动态补上的成员路由键；空表示这一版没有补人
 */
public record PlanView(String planId, PlanState state, List<PlanStep> steps, MaRoundPlan maPlan,
                       List<MaPlanMember> replannedRoute, List<String> addedKeys) {

    /** 单 Agent 计划 / 旧事件兼容构造：没有方案级本轮计划，也没有补人路线。 */
    public PlanView(String planId, PlanState state, List<PlanStep> steps) {
        this(planId, state, steps, null, List.of(), List.of());
    }

    /** 方案本轮计划兼容构造：没有动态补人路线时按计划原顺序展示。 */
    public PlanView(String planId, PlanState state, List<PlanStep> steps, MaRoundPlan maPlan) {
        this(planId, state, steps, maPlan, List.of(), List.of());
    }

    /** 防御性归一：容器不可变；缺省路线 / 补人键按空处理，旧事件形状不变。 */
    public PlanView {
        steps = steps == null ? List.of() : List.copyOf(steps);
        replannedRoute = replannedRoute == null ? List.of() : List.copyOf(replannedRoute);
        addedKeys = addedKeys == null ? List.of() : List.copyOf(addedKeys);
    }

    /**
     * @param state 新状态
     * @return 同一 planId、同一步骤换状态后的视图
     */
    public PlanView withState(PlanState state) {
        return new PlanView(planId, state, steps, maPlan, replannedRoute, addedKeys);
    }

    /**
     * @param state 新状态
     * @return 只带状态的视图，供「批准 / 执行完 / 失败 / 取消」这类状态更新使用
     */
    public PlanView stateOnly(PlanState state) {
        return new PlanView(planId, state, List.of(), maPlan, replannedRoute, addedKeys);
    }

    /**
     * @return 步骤数与状态的中文说明，供时间线摘要
     */
    public String summary() {
        if (maPlan != null) {
            return maPlanSummary();
        }
        return "计划共 " + steps.size() + " 步 · " + stateText();
    }

    /**
     * @return 状态的中文说明，不含步数
     */
    public String stateText() {
        return switch (state) {
            case PENDING -> "待批准";
            case EXECUTING -> "执行中";
            case REJECTED -> "已取消";
            case DONE -> "已完成";
            case FAILED -> "执行失败";
            // 中断不是失败：计划卡停在「已结束」，不把未执行成员伪装成完成
            case CANCELLED -> "已结束";
        };
    }

    /**
     * 方案本轮计划的摘要：只报轮次与状态，不拿单个光标当「第 n/m 步」的一条龙进度。
     *
     * <p>并行派工后同一时刻可能有多位成员在跑，单个 stepIndex 已不能代表执行进度；
     * 计划卡内部按 dependsOn 画多路并逐路标状态，标题只保留轮次与整体状态。
     *
     * @return 例如「本轮计划 · 第 1 轮 · 执行中」
     */
    private String maPlanSummary() {
        MaPlanCursor cursor = maPlan.cursor();
        String stateText = cursor == null ? stateText() : cursor.stateText();
        int round = cursor == null ? 1 : cursor.round();
        return "本轮计划 · 第 " + round + " 轮 · " + stateText;
    }
}
