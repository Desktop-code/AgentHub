package com.agenthub.runtime.application.router;

import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.runtime.domain.model.MaPlanCursor;
import com.agenthub.runtime.domain.model.MaPlanGate;
import com.agenthub.runtime.domain.model.MaPlanJoin;
import com.agenthub.runtime.domain.model.MaPlanMember;
import com.agenthub.runtime.domain.model.MaRoundPlan;
import com.agenthub.runtime.domain.model.PlanState;
import com.agenthub.runtime.domain.model.PlanStep;
import com.agenthub.runtime.domain.model.PlanView;
import com.agenthub.runtime.domain.model.StepState;
import com.agenthub.runtime.domain.model.StepView;
import com.agenthub.runtime.domain.service.TrialFailure;
import com.agenthub.runtime.domain.service.TrialProgress;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 业务方案本轮计划的生成、落库出口与光标推进。所属域：runtime 的 application。
 *
 * <p>职责边界：
 * <ul>
 *   <li>只在业务方案（非智能网关、非嵌套层）打开本轮计划时创建；</li>
 *   <li>成员来自 {@link SchemePlanRoster} 按方案候选生成的第一版计划（先确认 → 交付，
 *       询问在前、实现在后）；判路由命中只作参考 / 兜底。key 恒为候选 route_key，
 *       不自由写 Agent 名字；</li>
 *   <li>计划卡与 STEP 走现有 {@link TrialProgress#plan} / {@link TrialProgress#step}，
 *       前端沿用同一张卡按 planId 原位更新，不另开时间线；</li>
 *   <li>成员按现有角色标记写成 WORK / GATE；闸门声明仍为空，回修 / 并行 / 动态加人只留字段。</li>
 * </ul>
 *
 * <p>派工身份：{@link MaRoundPlan#dispatchId(int, int)} 由 planId + 步序号 + 轮次组成，
 * 同一计划步骤、同一轮重入时不变；续跑只重跑停住的那一步，已完成步骤不会再次派工。
 */
public final class SchemeRoundPlanTracker {

    private static final Logger log = LoggerFactory.getLogger(SchemeRoundPlanTracker.class);

    /** 成员展示名上限：计划卡是执行坐标，不把长简介塞进 JSON。 */
    private static final int MEMBER_TITLE_LIMIT = 40;

    private final TrialProgress progress;
    private final int offset;
    /** 本跟踪器所属嵌套层级：只观察同层串行链，嵌套方案不得复用外层计划。 */
    private final int depth;
    private MaRoundPlan plan;
    /** 最近一次真正开始执行的步序号；停等 / 失败收口时用它落光标。 */
    private int lastStepIndex;
    /** 每个闸门已经发生的回修轮次；键为闸门 route_key，值从 1 开始。 */
    private final Map<String, Integer> reworkRounds = new HashMap<>();
    /**
     * 每位成员已被「主及时纠错」交回的轮次；键为成员 route_key，值从 1 开始。
     *
     * <p>与 {@link #reworkRounds} 分开计数：主纠错不是闸门打回，两者上限互不吞并，
     * 检查自己那一套打回次数也不因主纠错而减少。
     */
    private final Map<String, Integer> mainRounds = new HashMap<>();
    /**
     * 每个闸门因「缺结构化结论」已经重新检查的次数；与回修轮次分开。
     * 到顶后停等选项不再只剩会空转的「重新检查」。
     */
    private final Map<String, Integer> missingVerdictRetries = new HashMap<>();
    /**
     * 本轮「主及时纠错」是否生效。生成计划时读一次方案配置并锁定，
     * 停等续跑按快照恢复；运行中途改方案开关不改变本轮行为。
     */
    private boolean maMainCorrection;
    /** 某一步当前应展示的轮次；首轮为 1，交回补课与复检用回修轮次覆盖。 */
    private final Map<String, Integer> stepRounds = new HashMap<>();

    private SchemeRoundPlanTracker(TrialProgress progress, MaRoundPlan plan, int offset, int depth) {
        this.progress = progress;
        this.plan = plan;
        this.offset = Math.max(0, offset);
        this.depth = Math.max(0, depth);
    }

    /**
     * 首次执行：把已定稿的第一版计划成员落成计划卡。
     *
     * @param maDefId  方案 id
     * @param depth    嵌套层级（本刀只允许 0）
     * @param parentKey 当前层方案路由键；根层为空
     * @param turnKey  本轮稳定键（事件序号）
     * @param intents  已由 {@link SchemePlanRoster} 按方案候选排好的第一版计划成员（顺序即派工顺序）
     * @param progress 计划 / 步骤出口；可空（空则不展示，但落库包装器仍会收到）
     * @return 跟踪器；intents 为空时返回 null
     */
    public static SchemeRoundPlanTracker start(Long maDefId, int depth, String parentKey, String turnKey,
                                               List<RoutedIntent> intents, TrialProgress progress) {
        return start(maDefId, depth, parentKey, turnKey, intents, List.of(), progress);
    }

    /**
     * 首次执行，并带上本轮闸门声明（检查 / 验收等角色与回修目标）。
     *
     * @param maDefId   方案 id
     * @param depth     嵌套层级（本刀只允许 0）
     * @param parentKey 当前层方案路由键；根层为空
     * @param turnKey   本轮稳定键（事件序号）
     * @param intents   已由 {@link SchemePlanRoster} 按方案候选排好的第一版计划成员
     * @param gates     闸门声明；为空表示本轮没有闸门，行为与改前一致
     * @param progress  计划 / 步骤出口；可空
     * @return 跟踪器；intents 为空时返回 null
     */
    public static SchemeRoundPlanTracker start(Long maDefId, int depth, String parentKey, String turnKey,
                                               List<RoutedIntent> intents, List<MaPlanGate> gates,
                                               TrialProgress progress) {
        if (intents == null || intents.isEmpty()) {
            return null;
        }
        String planId = planId(maDefId, depth, parentKey, turnKey);
        List<MaPlanMember> members = new ArrayList<>(intents.size());
        for (RoutedIntent intent : intents) {
            MaPlanMember member = memberOf(intent);
            if (member.key().isEmpty()) {
                // 计划成员必须锁定到候选 route_key：缺键就明确失败，不从平台任意拉人
                throw new TrialFailure("本轮计划无法锁定成员：有命中候选缺少 route_key，请检查方案候选配置");
            }
            members.add(member);
        }
        MaRoundPlan plan = new MaRoundPlan(planId, 1, members, gates, MaPlanJoin.DEFAULT, null);
        return new SchemeRoundPlanTracker(progress, plan, 0, depth);
    }

    /**
     * 停等续跑：沿用原 planId / version，只把光标推回等待中的那一步。
     *
     * <p>doneMembers 是已经跑完（或已被用户答复而收口）的成员，intents 是本次真正要跑的
     * 成员；offset 让 STEP 序号接着 done 往后排，因此续跑不会重派已完成步骤，
     * 计划成员也不会因为重新选人而变长。
     *
     * @param planId      原计划 id；必须非空才继续展示同一张卡
     * @param version     原计划版本
     * @param doneMembers 已跑完 / 已收口的成员
     * @param intents     本次要跑的成员
     * @param progress    计划 / 步骤出口
     * @return 跟踪器；planId 为空或 intents 为空时返回 null
     */
    public static SchemeRoundPlanTracker resume(String planId, int version, int depth, List<MaPlanMember> doneMembers,
                                                List<RoutedIntent> intents, TrialProgress progress) {
        return resume(planId, version, depth, doneMembers, intents, List.of(), progress);
    }

    /**
     * 停等续跑，并恢复本轮闸门声明。
     *
     * @param planId      原计划 id；必须非空才继续展示同一张卡
     * @param version     原计划版本
     * @param depth       嵌套层级
     * @param doneMembers 已跑完 / 已收口的成员
     * @param intents     本次要跑的成员
     * @param gates       闸门声明；为空表示没有闸门
     * @param progress    计划 / 步骤出口
     * @return 跟踪器；planId 为空或 intents 为空时返回 null
     */
    public static SchemeRoundPlanTracker resume(String planId, int version, int depth, List<MaPlanMember> doneMembers,
                                                List<RoutedIntent> intents, List<MaPlanGate> gates,
                                                TrialProgress progress) {
        if (planId == null || planId.isBlank() || intents == null || intents.isEmpty()) {
            return null;
        }
        List<MaPlanMember> members = new ArrayList<>();
        if (doneMembers != null) {
            members.addAll(doneMembers);
        }
        for (RoutedIntent intent : intents) {
            members.add(memberOf(intent));
        }
        int offset = doneMembers == null ? 0 : doneMembers.size();
        MaRoundPlan plan = new MaRoundPlan(planId.trim(), version, members, gates, MaPlanJoin.DEFAULT, null);
        return new SchemeRoundPlanTracker(progress, plan, offset, depth);
    }

    /**
     * @return 本轮计划稳定 id
     */
    public String planId() {
        return plan.planId();
    }

    /**
     * @return 本跟踪器所属嵌套层级
     */
    public int depth() {
        return depth;
    }

    /**
     * @return 本轮计划版本
     */
    public int version() {
        return plan.version();
    }

    /**
     * 锁定本轮「主及时纠错」的生效值。
     *
     * <p>只在计划生成 / 续跑恢复时调一次；之后运行中途改方案配置不影响本轮。
     *
     * @param enabled true 表示本轮交卷后由方案主判一次是否严重偏离
     * @return 本跟踪器（链式）
     */
    public SchemeRoundPlanTracker mainCorrection(boolean enabled) {
        this.maMainCorrection = enabled;
        return this;
    }

    /**
     * @return true 表示本轮启用主及时纠错（旧方案 / 未配置恒为 false）
     */
    public boolean maMainCorrectionOn() {
        return maMainCorrection;
    }

    /**
     * 生成第一版计划卡：状态直接 EXECUTING，不发 PENDING（那是单 Agent 的待批准）。
     */
    public void start() {
        List<PlanStep> steps = new ArrayList<>(plan.size());
        for (int i = 0; i < plan.size(); i++) {
            MaPlanMember member = plan.members().get(i);
            steps.add(new PlanStep(i + 1, member.title().isEmpty() ? member.key() : member.title(),
                    "角色：" + (MaPlanMember.ROLE_GATE.equals(member.role()) ? "检查" : "执行")
                            + " · 顺序 " + (i + 1) + "/" + plan.size()));
        }
        emit(new PlanView(plan.planId(), PlanState.EXECUTING, steps, plan));
    }

    /**
     * 某一步真正开跑：先推计划光标，再推 STEP RUNNING。
     *
     * @param localIndex intents 内的下标（0 开始）；续跑会自动加上 offset
     * @param intent     该步意图
     */
    public void beforeStep(int localIndex, RoutedIntent intent) {
        int stepIndex = offset + localIndex + 1;
        MaPlanMember member = memberAt(stepIndex);
        if (member == null) {
            return;
        }
        startStepAt(stepIndex, member);
    }

    /**
     * 按路由键开始一步：交回补课 / 复检时成员不在当前 intents 的下标里，
     * 但计划步骤仍是原来的序号，必须按 key 原位推进，不能另开一行。
     *
     * @param key 成员路由键
     * @return 步序号；不在计划里返回 0
     */
    public int beginStepAt(String key) {
        int stepIndex = plan.indexOf(key);
        if (stepIndex <= 0) {
            return 0;
        }
        MaPlanMember member = memberAt(stepIndex);
        if (member == null) {
            return 0;
        }
        startStepAt(stepIndex, member);
        return stepIndex;
    }

    /**
     * 计划步骤真正开跑：推计划光标与 STEP RUNNING。
     *
     * @param stepIndex 步序号
     * @param member    该步成员
     */
    private void startStepAt(int stepIndex, MaPlanMember member) {
        lastStepIndex = stepIndex;
        // 回修补课 / 复检按本轮轮次展示；其它步骤仍为 1，刷新与直播读同一份光标
        int round = stepRounds.getOrDefault(member.key(), 1);
        plan = plan.withCursor(new MaPlanCursor(stepIndex, member.key(), round,
                MaPlanCursor.STATE_EXECUTING));
        // 先推计划光标：刷新时即使该步正文还没落库，也能看到「现在走到第几步」
        emit(new PlanView(plan.planId(), PlanState.EXECUTING, List.of(), plan));
        emitStep(stepIndex, member, StepState.RUNNING, "");
    }

    /**
     * 某一步结束：STEP 原位收成完成 / 失败。步骤正文只写短结果，
     * 完整成文结论留在该参与者的卡片里，不把计划 JSON 撑大。
     *
     * @param localIndex intents 内的下标
     * @param outcome    该步结果
     */
    public void afterStep(int localIndex, ChildOutcome outcome) {
        int stepIndex = offset + localIndex + 1;
        finishStepAt(stepIndex, outcome);
    }

    /**
     * 按路由键收口一步：交回补课 / 复检的成员不在当前 intents 的下标里，
     * 按 key 原位更新它自己的 STEP 状态。
     *
     * @param key     成员路由键
     * @param outcome 该步结果
     */
    public void afterStepAt(String key, ChildOutcome outcome) {
        finishStepAt(plan.indexOf(key), outcome);
    }

    /**
     * 按步序号收口：STEP 原位收成完成 / 失败。
     *
     * @param stepIndex 步序号
     * @param outcome   该步结果
     */
    private void finishStepAt(int stepIndex, ChildOutcome outcome) {
        MaPlanMember member = memberAt(stepIndex);
        if (member == null) {
            return;
        }
        boolean ok = outcome != null && outcome.turn() != null && !outcome.skipped();
        String text = ok ? "已完成" : (outcome == null || outcome.error() == null ? "未完成" : outcome.error());
        emitStep(stepIndex, member, ok ? StepState.DONE : StepState.FAILED, text);
    }

    /**
     * 续跑收口：等待中那一步已被用户答复，原位补一条 STEP DONE。
     *
     * <p>只用于「这位只负责询问、答复后交给下一位」的续跑：它没有重跑，也没有
     * {@link #afterStep(int, ChildOutcome)} 可调；不补这条 STEP，计划卡会一直停在
     * 第 N 步 RUNNING，而光标已经走到第 N+1 步。光标本身由紧随其后的
     * {@link #beforeStep(int, RoutedIntent)} 推进，这里不改 cursor。
     *
     * @param text 步骤结果短文案（进计划卡，不承载完整正文）
     */
    public void closeAnsweredStep(String text) {
        // offset 就是「已完成成员」的数量：最后一位已完成成员即被答复的询问者
        int stepIndex = offset;
        MaPlanMember member = stepIndex <= 0 ? null : memberAt(stepIndex);
        if (member == null) {
            return;
        }
        emitStep(stepIndex, member, StepState.DONE, text == null ? "已完成" : text);
    }

    /**
     * 中途停等：保留 EXECUTING 光标，不把等待中的成员标成完成。
     */
    public void pause() {
        int stepIndex = lastStepIndex <= 0 ? plan.cursor().stepIndex() : lastStepIndex;
        MaPlanMember member = memberAt(stepIndex);
        if (member != null) {
            plan = plan.withCursor(new MaPlanCursor(stepIndex, member.key(), plan.cursor().round(),
                    MaPlanCursor.STATE_EXECUTING));
        }
        emit(new PlanView(plan.planId(), PlanState.EXECUTING, List.of(), plan));
    }

    /**
     * 整轮失败收口：光标停在最后一步，计划状态 FAILED；不伪装已通过。
     *
     * @param cause 失败原因（只记日志，不进计划正文）
     */
    public void fail(Throwable cause) {
        log.warn("方案本轮计划失败 planId={} step={} cause={}", plan.planId(), lastStepIndex,
                cause == null ? "unknown" : cause.getClass().getSimpleName());
        finishCursor(MaPlanCursor.STATE_FAILED, plan.size());
    }

    /**
     * 用户中断：保留当前光标位置，计划状态收成取消，不推进后续成员。
     *
     * <p>为什么不复用 {@link #fail(Throwable)}：中断不是执行失败，也不是「全部完成」。
     * 计划卡要停在「已结束」，刷新 / 回放都不能把未跑成员显示成已完成，
     * 也不能让右栏继续显示「执行中」。
     */
    public void cancel() {
        // 中断会穿过多层 catch（拓扑 + 续跑入口）：同一计划只收一次，避免重复 PLAN 帧
        if (MaPlanCursor.STATE_CANCELLED.equals(plan.cursor().state())) {
            return;
        }
        int stepIndex = lastStepIndex <= 0 ? plan.cursor().stepIndex() : lastStepIndex;
        MaPlanMember member = memberAt(stepIndex);
        String key = member == null ? plan.cursor().currentKey() : member.key();
        plan = plan.withCursor(new MaPlanCursor(stepIndex, key, plan.cursor().round(),
                MaPlanCursor.STATE_CANCELLED));
        emit(new PlanView(plan.planId(), PlanState.CANCELLED, List.of(), plan));
        log.info("方案本轮计划已被用户中断 planId={} step={}", plan.planId(), stepIndex);
    }

    /**
     * 正常收口：全部成员有结论为 DONE，任一成员失败为 FAILED。
     *
     * @param outcomes 本轮执行结果
     */
    public void finish(List<ChildOutcome> outcomes) {
        boolean anyFailed = outcomes != null && outcomes.stream()
                .anyMatch(item -> !item.skipped() && item.turn() == null);
        finishCursor(anyFailed ? MaPlanCursor.STATE_FAILED : MaPlanCursor.STATE_DONE, plan.size());
    }

    /**
     * @return 当前计划快照，供停等快照 / 测试读取
     */
    public MaRoundPlan plan() {
        return plan;
    }

    /**
     * @return 本轮闸门声明；没有闸门时为空列表
     */
    public List<MaPlanGate> gates() {
        return plan.gates();
    }

    /**
     * 按闸门路由键取声明。
     *
     * @param gateKey 闸门 route_key
     * @return 闸门声明；没有时 null
     */
    public MaPlanGate gateOf(String gateKey) {
        if (gateKey == null || gateKey.isBlank()) {
            return null;
        }
        for (MaPlanGate gate : plan.gates()) {
            if (gateKey.trim().equalsIgnoreCase(gate.gateKey())) {
                return gate;
            }
        }
        return null;
    }

    /**
     * @param stepIndex 步序号（从 1 开始）
     * @return true 表示该步是闸门角色
     */
    public boolean isGateStep(int stepIndex) {
        MaPlanMember member = memberAt(stepIndex);
        return member != null && MaPlanMember.ROLE_GATE.equals(member.role());
    }

    /**
     * @param key 路由键
     * @return 步序号；不在计划里返回 0
     */
    public int stepIndexOf(String key) {
        return plan.indexOf(key);
    }

    /**
     * @param gateKey 闸门路由键
     * @return 该闸门已经发生的回修轮次；首轮为 0
     */
    public int reworkCount(String gateKey) {
        return reworkRounds.getOrDefault(gateKey == null ? "" : gateKey, 0);
    }

    /**
     * @return 本轮所有闸门的已回修轮次快照；停等续跑时据此恢复上限计数
     */
    public Map<String, Integer> reworkCounts() {
        return Map.copyOf(reworkRounds);
    }

    /**
     * @param gateKey 闸门路由键
     * @return 该闸门因缺结论已经重新检查的次数；首轮为 0
     */
    public int missingVerdictCount(String gateKey) {
        return missingVerdictRetries.getOrDefault(gateKey == null ? "" : gateKey.trim(), 0);
    }

    /**
     * @return 本轮各闸门缺结论重试次数；停等续跑时据此恢复上限
     */
    public Map<String, Integer> missingVerdictCounts() {
        return Map.copyOf(missingVerdictRetries);
    }

    /**
     * 用户点了「让检查重新检查」：该闸门缺结论重试 +1。
     *
     * @param gateKey 闸门路由键
     * @return 累加后的次数
     */
    public int bumpMissingVerdict(String gateKey) {
        String key = gateKey == null ? "" : gateKey.trim();
        if (key.isEmpty()) {
            return 0;
        }
        int next = missingVerdictCount(key) + 1;
        missingVerdictRetries.put(key, next);
        return next;
    }

    /**
     * 续跑时恢复缺结论重试次数：不恢复的话，每次续跑都又能空转「重新检查」。
     *
     * @param counts 闸门路由键 → 已重试次数
     */
    public void restoreMissingVerdictCounts(Map<String, Integer> counts) {
        if (counts == null || counts.isEmpty()) {
            return;
        }
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            String key = entry.getKey() == null ? "" : entry.getKey().trim();
            int count = entry.getValue() == null ? 0 : Math.max(0, entry.getValue());
            if (key.isEmpty() || count <= 0) {
                continue;
            }
            missingVerdictRetries.put(key, count);
        }
    }

    /**
     * 续跑时恢复闸门已回修轮次：不恢复的话，续跑会把上限计数清零，
     * 「到顶停等」之后又能自动打回，变成无限循环。
     *
     * @param counts 闸门路由键 → 已回修轮次
     */
    public void restoreReworkCounts(Map<String, Integer> counts) {
        if (counts == null || counts.isEmpty()) {
            return;
        }
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            String key = entry.getKey() == null ? "" : entry.getKey().trim();
            int count = entry.getValue() == null ? 0 : Math.max(0, entry.getValue());
            if (key.isEmpty() || count <= 0) {
                continue;
            }
            reworkRounds.put(key, count);
            // 复检与补课仍按同一轮展示；恢复计数后不会退回第 1 轮
            stepRounds.put(key, count + 1);
            MaPlanGate gate = gateOf(key);
            if (gate != null && !gate.reworkToKey().isEmpty()) {
                stepRounds.put(gate.reworkToKey(), count + 1);
            }
        }
    }

    /**
     * 开始一次回修补课：同一 planId 原位把光标退回闸门前面最近的交付者，
     * 轮次 +1，并把交付者与闸门的步骤轮次一起覆盖，复检时不会退回首轮。
     *
     * <p>只推进光标与轮次，不发第二条「派发」；下一个 {@link #beforeStep(int, RoutedIntent)}
     * 会按新轮次推 STEP RUNNING，前端进度行仍按 seq 原位更新。
     *
     * @param gateKey 闸门路由键
     * @return 回修票据；闸门不存在、没有回修目标或成员不在计划里时 null
     */
    public ReworkTicket beginRework(String gateKey) {
        MaPlanGate gate = gateOf(gateKey);
        if (gate == null || gate.reworkToKey().isEmpty()) {
            return null;
        }
        int gateStepIndex = plan.indexOf(gate.gateKey());
        int reworkStepIndex = plan.indexOf(gate.reworkToKey());
        if (gateStepIndex <= 0 || reworkStepIndex <= 0) {
            return null;
        }
        int round = reworkRounds.merge(gate.gateKey(), 1, Integer::sum);
        // 补课与复检共用同一个回修轮次：复检必须看到「第 N 轮」，不能悄悄回到第 1 轮
        stepRounds.put(gate.gateKey(), round);
        stepRounds.put(gate.reworkToKey(), round);
        lastStepIndex = reworkStepIndex;
        plan = plan.withCursor(new MaPlanCursor(reworkStepIndex, gate.reworkToKey(), round,
                MaPlanCursor.STATE_EXECUTING));
        return new ReworkTicket(gate.gateKey(), gate.reworkToKey(), round, gateStepIndex, reworkStepIndex);
    }

    /**
     * @param memberKey 成员路由键
     * @return 该成员已被主及时纠错交回的次数；没有时 0
     */
    public int mainCorrectionCount(String memberKey) {
        return mainRounds.getOrDefault(memberKey == null ? "" : memberKey.trim(), 0);
    }

    /**
     * @return 本轮各成员的主纠错次数快照；停等续跑时据此恢复上限计数
     */
    public Map<String, Integer> mainCorrectionCounts() {
        return Map.copyOf(mainRounds);
    }

    /**
     * 续跑时恢复主纠错次数：不恢复的话，停等后续跑会把上限清零，
     * 「到顶停等」之后又能无限交回同一位成员。
     *
     * @param counts 成员路由键 → 已交回次数
     */
    public void restoreMainCorrectionCounts(Map<String, Integer> counts) {
        if (counts == null || counts.isEmpty()) {
            return;
        }
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            String key = entry.getKey() == null ? "" : entry.getKey().trim();
            int count = entry.getValue() == null ? 0 : Math.max(0, entry.getValue());
            if (key.isEmpty() || count <= 0 || plan.indexOf(key) <= 0) {
                continue;
            }
            mainRounds.put(key, count);
            // 轮次沿用已交回次数：续跑后不会退回第 1 轮，也不会因此多出一条「派发」
            stepRounds.put(key, count + 1);
        }
    }

    /**
     * 开始一次「主及时纠错」交回：同一 planId 原位把光标退回刚刚交卷的成员。
     *
     * <p>只推进光标与成员轮次，不发第二条「派发」、不重新选人；名单仍由计划锁定，
     * 下一个 {@link #beginStepAt(String)} 会按新轮次推 STEP RUNNING，进度行仍按 seq 原位更新。
     * 与 {@link #beginRework(String)} 的区别：这里不认闸门，也不动闸门的回修计数。
     *
     * @param memberKey 被交回的成员路由键
     * @return 交回票据；成员不在计划里时 null
     */
    public MainTicket beginMainCorrection(String memberKey) {
        String key = memberKey == null ? "" : memberKey.trim();
        int stepIndex = plan.indexOf(key);
        if (stepIndex <= 0) {
            return null;
        }
        int round = mainRounds.merge(key, 1, Integer::sum);
        stepRounds.put(key, round + 1);
        lastStepIndex = stepIndex;
        plan = plan.withCursor(new MaPlanCursor(stepIndex, key, round + 1,
                MaPlanCursor.STATE_EXECUTING));
        return new MainTicket(key, round, stepIndex);
    }

    private void finishCursor(String state, int fallbackIndex) {
        int stepIndex = lastStepIndex <= 0 ? Math.min(fallbackIndex, Math.max(1, plan.size())) : lastStepIndex;
        MaPlanMember member = memberAt(stepIndex);
        String key = member == null ? plan.cursor().currentKey() : member.key();
        plan = plan.withCursor(new MaPlanCursor(stepIndex, key, plan.cursor().round(), state));
        PlanState planState = MaPlanCursor.STATE_DONE.equals(state) ? PlanState.DONE : PlanState.FAILED;
        emit(new PlanView(plan.planId(), planState, List.of(), plan));
    }

    private void emitStep(int stepIndex, MaPlanMember member, StepState state, String text) {
        emitStepView(new StepView(stepIndex, member.title().isEmpty() ? member.key() : member.title(),
                state, text, plan.planId(), member.key(), plan.cursor().round(),
                plan.dispatchId(stepIndex, plan.cursor().round())));
    }

    private void emit(PlanView view) {
        // 计划卡既要推直播，也要进落库旁路；旁路未开启时为空操作
        MaRoundPlanJournal.recordPlan(view);
        if (progress == null) {
            return;
        }
        try {
            progress.plan(view);
        } catch (RuntimeException ex) {
            // 展示出口失败不能把执行主路径打断；落库包装器与直播各自有兜底
            log.warn("方案计划增量推送失败 planId={} state={} cause={}", plan.planId(),
                    view.state(), ex.getClass().getSimpleName());
        }
    }

    private void emitStepView(StepView step) {
        MaRoundPlanJournal.recordStep(step);
        if (progress == null) {
            return;
        }
        try {
            progress.step(step);
        } catch (RuntimeException ex) {
            log.warn("方案计划步骤推送失败 planId={} seq={} cause={}", plan.planId(), step.seq(),
                    ex.getClass().getSimpleName());
        }
    }

    private MaPlanMember memberAt(int stepIndex) {
        return plan.memberAt(stepIndex);
    }

    private static MaPlanMember memberOf(RoutedIntent intent) {
        if (intent == null || intent.candidate() == null) {
            return new MaPlanMember("", "", MaPlanMember.ROLE_WORK);
        }
        String key = intent.candidate().route().getRouteKey();
        AgentDef agent = intent.candidate().agent();
        String title = RouterTexts.childLabel(agent);
        if (title.length() > MEMBER_TITLE_LIMIT) {
            title = title.substring(0, MEMBER_TITLE_LIMIT);
        }
        // 闸门角色沿用一个真源：计划卡据此显示「角色：检查」，派工顺序不因角色改变
        String role = SchemePlanRoster.isGate(intent.candidate())
                ? MaPlanMember.ROLE_GATE : MaPlanMember.ROLE_WORK;
        return new MaPlanMember(key == null ? "" : key, title, role);
    }

    /**
     * planId 形如 {@code ma-<maDefId>-<depth>-<parentKey|root>-<turnSeq>}；
     * turnKey 只保留安全字符，避免计划 id 进入日志 / JSON 时变形。
     */
    private static String planId(Long maDefId, int depth, String parentKey, String turnKey) {
        String parent = parentKey == null || parentKey.isBlank() ? "root" : parentKey.trim();
        parent = parent.replaceAll("[^A-Za-z0-9_-]", "_");
        String turn = turnKey == null || turnKey.isBlank() ? String.valueOf(System.nanoTime()) : turnKey.trim();
        turn = turn.replaceAll("[^A-Za-z0-9_-]", "_");
        return "ma-" + (maDefId == null ? 0 : maDefId) + "-" + Math.max(0, depth) + "-" + parent + "-" + turn;
    }

    /**
     * 一次回修补课的定位信息。
     *
     * @param gateKey         闸门路由键
     * @param reworkToKey     被交回的交付者路由键
     * @param round           本次回修轮次（从 1 开始）
     * @param gateStepIndex   闸门在计划里的步序号
     * @param reworkStepIndex 交付者在计划里的步序号
     */
    public record ReworkTicket(String gateKey, String reworkToKey, int round,
                               int gateStepIndex, int reworkStepIndex) {
    }

    /**
     * 一次「主及时纠错」交回的定位信息。
     *
     * @param memberKey 被交回的成员路由键
     * @param round     本次是第几次交回（从 1 开始）
     * @param stepIndex 成员在计划里的步序号
     */
    public record MainTicket(String memberKey, int round, int stepIndex) {
    }
}
