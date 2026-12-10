package com.agenthub.runtime.domain.model;

import java.util.List;

/**
 * 业务方案「本轮计划」的完整模型。所属域：runtime。
 *
 * <p>与单 Agent 的 PLAN_AND_EXECUTE 不同：那份计划是某个 Agent 给自己拆步骤，
 * 本模型是方案主给一组子 Agent 排人、排顺序并记录执行光标。两者复用同一张计划卡，
 * 因此 {@link PlanView} 只多挂一个本对象，不另造前端看不懂的结构。
 *
 * <p>执行顺序只由 {@link MaPlanMember#dependsOn()} 决定：依赖已满足的普通执行成员
 * 可以同时派工，询问 / 闸门 / 委托目标仍是串行屏障；{@link #cursor} 只记录最近一次
 * STEP 的展示坐标，不能拿它当「唯一正在跑的人」。
 *
 * @param planId              本轮计划稳定标识：{@code ma-<maDefId>-<depth>-<parentKey|root>-<turnSeq>}
 * @param version             计划版本，从 1 开始；改规划 / 动态补人时同一 planId 递增并原位更新
 * @param members             本轮成员，顺序是计划名单顺序，不是执行顺序；key 必须来自本方案启用候选的 route_key
 * @param gates               闸门声明
 * @param join                多路汇合约定
 * @param cursor              最近一次 STEP 的展示坐标；刷新后据此恢复轮次 / 状态
 * @param dependencyDispatch  true 表示本计划按依赖派工（新计划）；旧快照缺省 false，回放仍按当时的单列记录展示
 */
public record MaRoundPlan(String planId, int version, List<MaPlanMember> members,
                          List<MaPlanGate> gates, MaPlanJoin join, MaPlanCursor cursor,
                          boolean dependencyDispatch) {

    /** 旧形状 / 旧快照兼容构造：没有按依赖派工标记，回放按当时的单列计划展示。 */
    public MaRoundPlan(String planId, int version, List<MaPlanMember> members,
                       List<MaPlanGate> gates, MaPlanJoin join, MaPlanCursor cursor) {
        this(planId, version, members, gates, join, cursor, false);
    }

    /** 防御性归一：容器不可变、版本 / 轮次至少 1、光标缺省为执行中第一步。 */
    public MaRoundPlan {
        planId = planId == null ? "" : planId.trim();
        version = Math.max(1, version);
        members = members == null ? List.of() : List.copyOf(members);
        gates = gates == null ? List.of() : List.copyOf(gates);
        join = join == null ? MaPlanJoin.DEFAULT : join;
        if (cursor == null) {
            String first = members.isEmpty() ? "" : members.get(0).key();
            cursor = new MaPlanCursor(1, first, 1, MaPlanCursor.STATE_EXECUTING);
        }
    }

    /**
     * @return 本轮成员数
     */
    public int size() {
        return members.size();
    }

    /**
     * 按序号取成员（序号从 1 开始）。
     *
     * @param stepIndex 步序号
     * @return 成员；越界为空
     */
    public MaPlanMember memberAt(int stepIndex) {
        int index = stepIndex - 1;
        return index < 0 || index >= members.size() ? null : members.get(index);
    }

    /**
     * @param key 路由键
     * @return 成员在计划里的步序号（从 1 开始）；不在计划里返回 0
     */
    public int indexOf(String key) {
        if (key == null || key.isBlank()) {
            return 0;
        }
        for (int i = 0; i < members.size(); i++) {
            if (key.trim().equals(members.get(i).key())) {
                return i + 1;
            }
        }
        return 0;
    }

    /**
     * @param stepIndex 步序号
     * @param round     轮次
     * @return 稳定派工身份：同一计划、同一步、同一轮重入时保持不变
     */
    public String dispatchId(int stepIndex, int round) {
        return planId + "#" + Math.max(1, stepIndex) + "@" + Math.max(1, round);
    }

    /**
     * @param newCursor 新光标
     * @return 同一 planId / version / 成员，只推进光标
     */
    public MaRoundPlan withCursor(MaPlanCursor newCursor) {
        return new MaRoundPlan(planId, version, members, gates, join, newCursor, dependencyDispatch);
    }

    /**
     * 标记本计划是否按依赖派工；续跑 / 收口重建计划时必须原样带上。
     *
     * @param enabled true 表示执行只看 dependsOn，展示可画多路
     * @return 同一计划只改派工标记
     */
    public MaRoundPlan withDependencyDispatch(boolean enabled) {
        return new MaRoundPlan(planId, version, members, gates, join, cursor, enabled);
    }

    /**
     * 动态加人：同一 planId 升一版，成员与闸门原位替换，光标 / 汇合约定保持不变。
     *
     * <p>为什么只升版本、不换 planId：前端按 planId 认「同一张计划卡」，
     * 换 id 会另开一条时间线，历史成员与已完成步骤的游戏内进度就断了。
     *
     * @param nextMembers 新版本成员（原成员必须原样保留，只允许在末尾追加）
     * @param nextGates   新版本闸门声明
     * @return 版本 +1 的新计划；成员为空时返回自身（不允许把名单清空）
     */
    public MaRoundPlan withNextVersion(List<MaPlanMember> nextMembers, List<MaPlanGate> nextGates) {
        if (nextMembers == null || nextMembers.isEmpty()) {
            return this;
        }
        return new MaRoundPlan(planId, version + 1, nextMembers, nextGates, join, cursor, dependencyDispatch);
    }

    /**
     * @param state 光标新状态
     * @return 光标换状态后的计划
     */
    public MaRoundPlan withCursorState(String state) {
        return withCursor(cursor.withState(state));
    }
}
