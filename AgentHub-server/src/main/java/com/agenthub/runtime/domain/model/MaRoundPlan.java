package com.agenthub.runtime.domain.model;

import java.util.List;

/**
 * 业务方案「本轮计划」的完整模型。所属域：runtime。
 *
 * <p>与单 Agent 的 PLAN_AND_EXECUTE 不同：那份计划是某个 Agent 给自己拆步骤，
 * 本模型是方案主给一组子 Agent 排人、排顺序并记录执行光标。两者复用同一张计划卡，
 * 因此 {@link PlanView} 只多挂一个本对象，不另造前端看不懂的结构。
 *
 * <p>本刀只跑单路串行：{@link #gates} 为空，{@link #join} 固定等齐，{@link #cursor}
 * 按 STEP 推进。闸门回修、并行 join、动态加人打开态由下一刀接执行器；
 * 本模型已按全量字段定稿，后续只填值、不推翻结构。
 *
 * @param planId  本轮计划稳定标识：{@code ma-<maDefId>-<depth>-<parentKey|root>-<turnSeq>}
 * @param version 计划版本，从 1 开始；改规划 / 动态补人时同一 planId 递增并原位更新
 * @param members 本轮成员，顺序即执行顺序；key 必须来自本方案启用候选的 route_key
 * @param gates   闸门声明；本刀为空
 * @param join    多路汇合约定；本刀单路串行仍写默认值，给并行留位
 * @param cursor  当前执行光标；刷新后据此恢复第几步 / 第几轮
 */
public record MaRoundPlan(String planId, int version, List<MaPlanMember> members,
                          List<MaPlanGate> gates, MaPlanJoin join, MaPlanCursor cursor) {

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
        return new MaRoundPlan(planId, version, members, gates, join, newCursor);
    }

    /**
     * @param state 光标新状态
     * @return 光标换状态后的计划
     */
    public MaRoundPlan withCursorState(String state) {
        return withCursor(cursor.withState(state));
    }
}
