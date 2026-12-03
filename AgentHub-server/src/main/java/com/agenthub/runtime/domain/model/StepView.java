package com.agenthub.runtime.domain.model;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * 计划中单步的执行进度。所属域：runtime。
 *
 * <p>单 Agent 计划只填 seq / title / state / text；业务方案的本轮计划额外带
 * planId / memberKey / round / dispatchId / dependsOn，用于同一 planId 原位更新、
 * 稳定派工与前端展示「哪些步骤可以并行」。旧事件没有这些字段时按空值解析，
 * 页面仍按 seq 合并。
 *
 * @param seq        步序号（从 1 开始，计划顺序）
 * @param title      一句话标题
 * @param state      执行中 / 重试中 / 完成 / 失败
 * @param text       该步结果或失败原因；可为空
 * @param planId     所属本轮计划 id；单 Agent 计划为空
 * @param memberKey  成员路由键；单 Agent 计划为空
 * @param round      轮次；单 Agent 计划为空
 * @param dispatchId 稳定派工身份：同一计划步骤、同一轮重入时不变
 * @param dependsOn  前置成员 key；空表示无依赖
 */
public record StepView(int seq, String title, StepState state, String text,
                       String planId, String memberKey, Integer round, String dispatchId,
                       List<String> dependsOn) {

    /** 单 Agent 计划 / 旧事件兼容构造：不带方案级计划坐标。 */
    public StepView(int seq, String title, StepState state, String text) {
        this(seq, title, state, text, null, null, null, null, List.of());
    }

    /** 旧方案事件兼容构造：没有依赖字段。 */
    public StepView(int seq, String title, StepState state, String text,
                    String planId, String memberKey, Integer round, String dispatchId) {
        this(seq, title, state, text, planId, memberKey, round, dispatchId, List.of());
    }

    /**
     * 方案本轮计划的单步快照。
     *
     * @param seq        步序号
     * @param title      标题
     * @param state      状态
     * @param text       结果 / 失败原因
     * @param planId     计划 id
     * @param memberKey  成员路由键
     * @param round      轮次
     * @param dispatchId 稳定派工身份
     * @param dependsOn  前置成员 key
     */
    public StepView {
        title = title == null ? "" : title.trim();
        text = text == null ? "" : text;
        planId = planId == null || planId.isBlank() ? null : planId.trim();
        memberKey = memberKey == null || memberKey.isBlank() ? null : memberKey.trim();
        dispatchId = dispatchId == null || dispatchId.isBlank() ? null : dispatchId.trim();
        List<String> normalized = new ArrayList<>();
        if (dependsOn != null) {
            LinkedHashSet<String> seen = new LinkedHashSet<>();
            for (String dep : dependsOn) {
                if (dep != null && !dep.isBlank() && seen.add(dep.trim())) {
                    normalized.add(dep.trim());
                }
            }
        }
        dependsOn = List.copyOf(normalized);
    }

    /**
     * @return 时间线展示用的一行文案
     */
    public String displayLine() {
        String roundText = round == null || round <= 1 ? "" : " · 第 " + round + " 轮";
        return "第 " + seq + " 步" + roundText + " · " + (title.isEmpty() ? "未命名步骤" : title);
    }

    /**
     * @param newState 新状态
     * @param newText  新正文
     * @return 同一步、同一派工身份换状态后的视图
     */
    public StepView with(StepState newState, String newText) {
        return new StepView(seq, title, newState, newText, planId, memberKey, round, dispatchId, dependsOn);
    }
}
