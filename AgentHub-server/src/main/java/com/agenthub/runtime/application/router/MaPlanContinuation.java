package com.agenthub.runtime.application.router;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 动态加人后的计划续跑种子。所属域：runtime 的 application。
 *
 * <p>为什么需要它：补人发生在停等边界（闸门打回到顶 / 主纠错到顶），此时
 * {@link SchemeRoundPlanTracker} 已经换到新版本，但 {@link ChildRunner#runPlanSteps}
 * 需要知道「谁已经交卷、他们的结果在哪、补进来的人没跑完前哪些步骤不能先派」。
 * 不把这份状态塞回计划模型：计划只描述名单与依赖，续跑种子是本次执行的现场事实。
 *
 * @param doneKeys     已真正完成的成员键（含停等前已交卷、本轮不重跑的成员）
 * @param outcomes     这些成员的执行结果（按计划顺序或发生顺序均可，消费侧按成员键取最后一份）
 * @param blockedUntil 成员键 → 必须先跑完的成员键；用于「闸门等补进来的人交卷后再复检」
 */
public record MaPlanContinuation(Set<String> doneKeys, List<ChildOutcome> outcomes,
                                 Map<String, Set<String>> blockedUntil) {

    /** 防御性归一：null → 空容器；成员键 / 等待键去空白。 */
    public MaPlanContinuation {
        Set<String> keys = new LinkedHashSet<>();
        if (doneKeys != null) {
            for (String key : doneKeys) {
                if (key != null && !key.isBlank()) {
                    keys.add(key.trim());
                }
            }
        }
        doneKeys = Set.copyOf(keys);
        outcomes = outcomes == null ? List.of() : List.copyOf(outcomes);
        Map<String, Set<String>> waits = new LinkedHashMap<>();
        if (blockedUntil != null) {
            for (Map.Entry<String, Set<String>> entry : blockedUntil.entrySet()) {
                if (entry.getKey() == null || entry.getKey().isBlank() || entry.getValue() == null) {
                    continue;
                }
                Set<String> targets = new LinkedHashSet<>();
                for (String target : entry.getValue()) {
                    if (target != null && !target.isBlank()) {
                        targets.add(target.trim());
                    }
                }
                if (!targets.isEmpty()) {
                    waits.put(entry.getKey().trim(), Set.copyOf(targets));
                }
            }
        }
        blockedUntil = Map.copyOf(waits);
    }

    /**
     * 只带已完成成员与结果、没有额外等待的续跑种子。
     *
     * @param doneKeys 已完成成员键
     * @param outcomes 已完成结果
     * @return 续跑种子
     */
    public static MaPlanContinuation of(Set<String> doneKeys, List<ChildOutcome> outcomes) {
        return new MaPlanContinuation(doneKeys, outcomes, Map.of());
    }

    /**
     * 该成员此刻是否还必须等别人先跑完。
     *
     * @param key  成员路由键
     * @param done 当前已完成成员键
     * @return true 表示前置补人尚未交卷，不能先派它（例如闸门不能先于补进来的交付者复检）
     */
    public boolean blocked(String key, Set<String> done) {
        if (key == null || key.isBlank() || blockedUntil.isEmpty()) {
            return false;
        }
        Set<String> waits = blockedUntil.get(key.trim());
        return waits != null && (done == null || !done.containsAll(waits));
    }

    /**
     * 计划里已完成成员的键（按成员表顺序过滤掉计划外的 key）。
     *
     * @param members 计划成员
     * @return 顺序稳定、只含计划成员的完成键
     */
    public Set<String> doneInPlan(List<com.agenthub.runtime.domain.model.MaPlanMember> members) {
        Set<String> ordered = new LinkedHashSet<>();
        if (members == null || members.isEmpty()) {
            return ordered;
        }
        for (com.agenthub.runtime.domain.model.MaPlanMember member : members) {
            if (member != null && doneKeys.contains(member.key())) {
                ordered.add(member.key());
            }
        }
        return ordered;
    }

    /**
     * @return 去掉空结果后的成员结果列表
     */
    public List<ChildOutcome> safeOutcomes() {
        List<ChildOutcome> safe = new ArrayList<>(outcomes.size());
        for (ChildOutcome outcome : outcomes) {
            if (outcome != null) {
                safe.add(outcome);
            }
        }
        return safe;
    }
}
