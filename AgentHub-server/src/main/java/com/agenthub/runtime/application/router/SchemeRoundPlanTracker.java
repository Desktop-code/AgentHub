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
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 业务方案本轮计划的生成、落库出口与光标推进。所属域：runtime 的 application。
 *
 * <p>职责边界：
 * <ul>
 *   <li>只在业务方案（非智能网关、非嵌套层）打开本轮计划时创建；</li>
 *   <li>成员来自方案主产出的合法计划（{@link #startPlanned}），key 恒为候选 route_key，
 *       依赖 / 并行 / 闸门声明都按方案主写出的那份计划锁定；旧入口 {@link #start} 仅作兼容；</li>
 *   <li>计划卡与 STEP 走现有 {@link TrialProgress#plan} / {@link TrialProgress#step}，
 *       前端沿用同一张卡按 planId 原位更新，不另开时间线；</li>
 *   <li>成员按方案主校验后的角色写成 WORK / GATE；闸门回修仍消费锁定计划里的闸门声明。</li>
 *   <li>当前计划上的失败定位与已完成步骤补记只留两个静态入口；调度循环、快照和队列不放这里。</li>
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
     * 在「回修到顶」卡上点过「让检查再判一次」的闸门。
     *
     * <p>到顶卡是最后一次选择机会：这张卡只能出现一次。用户选过再判一次后，
     * 同一闸门再次不通过不能再弹回那张卡，只能按当前结论收束（或转动态补人）。
     * 标记与回修计数一起随停等快照落库，续跑不会因为重新构造跟踪器而丢失。
     */
    private final Set<String> capRechecks = new HashSet<>();

    /** 到顶卡「再判一次」标记在落库 map 里的键前缀；与真实闸门键区分。 */
    public static final String CAP_RECHECK_PREFIX = "cap::";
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
    /**
     * 本轮「动态加人」是否生效。与主及时纠错同口径：生成计划时读一次并锁定，
     * 运行中途改方案开关不改变本轮行为；旧方案 / 未配置按关闭处理。
     */
    private boolean maDynamicAdd;
    /** 某一步当前应展示的轮次；首轮为 1，交回补课与复检用回修轮次覆盖。 */
    private final Map<String, Integer> stepRounds = new HashMap<>();
    /**
     * 本轮计划是否已经按失败收口。
     *
     * <p>失败可能从执行器（知道具体步）与拓扑入口（只知道最后一步）各上抛一次；
     * 计划卡与步骤只能收一次，否则刷新后会出现两张互相矛盾的 FAILED 卡。
     */
    private boolean failed;
    /**
     * 模型这次重新给出的执行计划（展示顺序）；动态补人提议 / 确认时写入。
     *
     * <p>挂在补人那句文字和它下面那一小行。顶部第一轮规划条不读这里。
     * 为空表示这一版没有补人，前端不画第二行。
     */
    private List<MaPlanMember> replannedRoute = List.of();
    /** 动态补上的成员路由键：第一轮规划条据此把补上的人挡在外面 */
    private List<String> addedKeys = List.of();

    private SchemeRoundPlanTracker(TrialProgress progress, MaRoundPlan plan, int offset, int depth) {
        this.progress = progress;
        this.plan = plan;
        this.offset = Math.max(0, offset);
        this.depth = Math.max(0, depth);
    }

    /**
     * 首次执行（兼容入口）：把已定稿的第一版计划成员落成计划卡。
     *
     * <p>新链路由方案主规划走 {@link #startPlanned}；本方法保留给旧调用与窄测。
     *
     * @param maDefId  方案 id
     * @param depth    嵌套层级（本刀只允许 0）
     * @param parentKey 当前层方案路由键；根层为空
     * @param turnKey  本轮稳定键（事件序号）
     * @param intents  已定稿的第一版计划成员（顺序即派工顺序）
     * @param progress 计划 / 步骤出口；可空（空则不展示，但落库包装器仍会收到）
     * @return 跟踪器；intents 为空时返回 null
     */
    public static SchemeRoundPlanTracker start(Long maDefId, int depth, String parentKey, String turnKey,
                                               List<RoutedIntent> intents, TrialProgress progress) {
        return start(maDefId, depth, parentKey, turnKey, intents, List.of(), progress);
    }

    /**
     * 首次执行（兼容入口），并带上本轮闸门声明。
     *
     * @param maDefId   方案 id
     * @param depth     嵌套层级（本刀只允许 0）
     * @param parentKey 当前层方案路由键；根层为空
     * @param turnKey   本轮稳定键（事件序号）
     * @param intents   已定稿的第一版计划成员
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
     * 首次执行：直接使用方案主产出的合法计划成员（已按计划顺序排好）。
     *
     * <p>与 {@link #start(Long, int, String, String, List, List, TrialProgress)} 的区别：
     * 成员不再从 intents 反推，而是保留方案主写出的 task / dependsOn / role；
     * 闸门声明由平台校验后的交回目标生成，执行与停等继续消费这份锁定计划。
     *
     * @param maDefId   方案 id
     * @param depth     嵌套层级
     * @param parentKey 当前层方案路由键；根层为空
     * @param turnKey   本轮稳定键（事件序号）
     * @param members   方案主计划成员（数组顺序只是名单排列，执行只看 dependsOn）
     * @param gates     闸门声明；可为空
     * @param progress  计划 / 步骤出口；可空
     * @return 跟踪器；成员为空时返回 null
     */
    public static SchemeRoundPlanTracker startPlanned(Long maDefId, int depth, String parentKey, String turnKey,
                                                      List<MaPlanMember> members, List<MaPlanGate> gates,
                                                      TrialProgress progress) {
        if (members == null || members.isEmpty()) {
            return null;
        }
        for (MaPlanMember member : members) {
            if (member == null || member.key().isEmpty()) {
                throw new TrialFailure("本轮计划无法锁定成员：方案主计划里有成员缺少 route_key");
            }
        }
        String planId = planId(maDefId, depth, parentKey, turnKey);
        // 方案主产出的计划按依赖派工：标记随计划卡落库，刷新 / 回放仍能画多路
        MaRoundPlan plan = new MaRoundPlan(planId, 1, List.copyOf(members), gates, MaPlanJoin.DEFAULT, null, true);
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
     * 停等续跑：直接按快照恢复出的完整计划顺序重建计划卡。
     *
     * <p>并行波次里可能「计划序号靠后的成员先完成、靠前的成员停在缺结论」，此时不能再用
     * 「已完成数量」当 offset；成员按原计划顺序锁定，执行仍只跑 intents，光标按 key 定位。
     *
     * @param planId  原计划 id
     * @param version 原计划版本
     * @param depth   嵌套层级
     * @param members            完整计划成员（顺序即原计划名单顺序）
     * @param gates              已锁定的闸门声明
     * @param dependencyDispatch 原计划是否按依赖派工；旧等待行缺省 false
     * @param progress           计划 / 步骤出口
     * @return 跟踪器；planId 为空或 members 为空时返回 null
     */
    public static SchemeRoundPlanTracker resumePlanned(String planId, int version, int depth,
                                                       List<MaPlanMember> members, List<MaPlanGate> gates,
                                                       boolean dependencyDispatch, TrialProgress progress) {
        if (planId == null || planId.isBlank() || members == null || members.isEmpty()) {
            return null;
        }
        MaRoundPlan plan = new MaRoundPlan(planId.trim(), version, List.copyOf(members),
                gates == null ? List.of() : List.copyOf(gates), MaPlanJoin.DEFAULT, null, dependencyDispatch);
        return new SchemeRoundPlanTracker(progress, plan, 0, depth);
    }

    /**
     * @return 本轮计划稳定 id
     */
    public synchronized String planId() {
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
    public synchronized boolean maMainCorrectionOn() {
        return maMainCorrection;
    }

    /**
     * 锁定本轮「动态加人」的生效值。
     *
     * <p>只在计划生成时调一次；运行中途改方案配置不影响这一轮。
     *
     * @param enabled true 表示闸门回修 / 主纠错到顶时允许方案主从启用候选补人
     * @return 本跟踪器（链式）
     */
    public SchemeRoundPlanTracker dynamicAdd(boolean enabled) {
        this.maDynamicAdd = enabled;
        return this;
    }

    /**
     * @return true 表示本轮允许动态补人（旧方案 / 未配置恒为 false）
     */
    public synchronized boolean maDynamicAddOn() {
        return maDynamicAdd;
    }

    /**
     * 生成第一版计划卡：状态直接 EXECUTING，不发 PENDING（那是单 Agent 的待批准）。
     */
    public synchronized void start() {
        emit(viewOf(PlanState.EXECUTING, stepsOf(plan)));
    }

    /**
     * 动态加人提议：先把「重排后的路线」挂到同一张计划卡上，不改名单、不升版本。
     *
     * <p>为什么单独一帧：补人提议到达时计划成员仍是开跑那一版，第一轮规划条不能
     * 提前加上新人；但用户要能在规划条下面看到重排后的顺序。这一帧只带展示路线，
     * 与提议短句一起到达，确认前刷新 / 回放也能停在原位置。
     *
     * <p>不推进光标、不发 STEP：已走过的步骤状态一个都不改。
     *
     * @param route     重排后的路线（完整成员，展示顺序）；空表示不画第二行
     * @param addedKeys 本次准备补上的成员路由键
     */
    public synchronized void showReplannedRoute(List<MaPlanMember> route, List<String> addedKeys) {
        this.replannedRoute = route == null ? List.of() : List.copyOf(route);
        this.addedKeys = addedKeys == null ? List.of() : List.copyOf(addedKeys);
        emit(viewOf(PlanState.EXECUTING, List.of()));
    }

    /**
     * 动态加人（兼容入口）：没有重排路线时按计划原顺序展示。
     *
     * @param nextMembers 新版本成员（原成员前缀 + 追加成员）
     * @param nextGates   新版本闸门声明
     * @return 新版本号；成员为空时返回原版本（不改名单）
     */
    public synchronized int revise(List<MaPlanMember> nextMembers, List<MaPlanGate> nextGates) {
        return revise(nextMembers, nextGates, List.of(), List.of());
    }

    /**
     * 动态加人：同一 planId 版本 +1，成员 / 闸门原位替换并重推计划卡。
     *
     * <p>落定点纪律：只允许在成员交卷后、闸门结算后、停等恢复后调用；
     * 视频流里某人还在出字 / 调工具时不能改名单。本方法只改计划卡与成员表，
     * 不重跑任何已完成步骤，也不发 STEP（新人上场时由 {@link #beginStepAt(String)} 另推）。
     *
     * <p>调用方必须已通过平台校验。本方法不代平台兜底改名单或改顺序。
     *
     * @param nextMembers    模型给出的整份新计划
     * @param nextGates      新版本闸门声明
     * @param replannedRoute 模型这次给出的执行计划（补人文字处展示）；空表示按计划原顺序展示
     * @param addedKeys      本次补上的成员路由键；第一轮规划条据此把补上的人挡在外面
     * @return 新版本号；成员为空时返回原版本（不改名单）
     */
    public synchronized int revise(List<MaPlanMember> nextMembers, List<MaPlanGate> nextGates,
                                   List<MaPlanMember> replannedRoute, List<String> addedKeys) {
        if (nextMembers == null || nextMembers.isEmpty()) {
            return plan.version();
        }
        MaRoundPlan next = plan.withNextVersion(nextMembers, nextGates);
        if (next == plan) {
            return plan.version();
        }
        plan = next;
        this.replannedRoute = replannedRoute == null ? List.of() : List.copyOf(replannedRoute);
        this.addedKeys = addedKeys == null ? List.of() : List.copyOf(addedKeys);
        emit(viewOf(PlanState.EXECUTING, stepsOf(plan)));
        log.info("方案本轮计划动态补人 planId={} version={} members={}",
                plan.planId(), plan.version(), plan.size());
        return plan.version();
    }

    /**
     * 构造计划快照：所有出口都带上同一条重排路线与补人键。
     *
     * <p>集中一处避免「光标帧忘了带路线」把前端已经画出来的第二行冲掉。
     *
     * @param state 计划状态
     * @param steps 步骤；状态更新帧为空
     * @return 计划快照
     */
    private PlanView viewOf(PlanState state, List<PlanStep> steps) {
        return new PlanView(plan.planId(), state, steps, plan, replannedRoute, addedKeys);
    }

    /**
     * 把计划成员翻成计划卡的步骤说明（首版与动态加人共用同一套文案）。
     *
     * @param source 计划快照
     * @return 与成员同序的步骤
     */
    private List<PlanStep> stepsOf(MaRoundPlan source) {
        List<PlanStep> steps = new ArrayList<>(source.size());
        for (int i = 0; i < source.size(); i++) {
            MaPlanMember member = source.members().get(i);
            /*
             * 结构信息只留「角色 / 等待谁」：数组序号不是执行进度，不再写「顺序 n/m」，
             * 计划卡按 dependsOn 画多路；单 Agent P&E 的步骤说明不走这里，外观不变。
             */
            StringBuilder detail = new StringBuilder("角色：")
                    .append(MaPlanMember.ROLE_GATE.equals(member.role()) ? "检查" : "执行");
            if (!member.dependsOn().isEmpty()) {
                detail.append(" · 等待 ").append(waitTitlesOf(source, member));
            }
            if (!member.task().isBlank()) {
                detail.append(" · ").append(member.task());
            }
            steps.add(new PlanStep(i + 1, member.title().isEmpty() ? member.key() : member.title(),
                    detail.toString()));
        }
        return steps;
    }

    /**
     * 把依赖 key 换成展示名，计划卡直接读「等待：谁」。
     *
     * @param source 计划快照（依赖展示名从同一份成员表取）
     * @param member 当前成员
     * @return 依赖成员展示名，按 dependsOn 顺序用、连接；找不到时回落 key
     */
    private String waitTitlesOf(MaRoundPlan source, MaPlanMember member) {
        List<String> titles = new ArrayList<>();
        for (String key : member.dependsOn()) {
            MaPlanMember dependency = source.memberAt(source.indexOf(key));
            String title = dependency == null ? "" : dependency.title();
            titles.add(title.isBlank() ? key : title);
        }
        return String.join("、", titles);
    }

    /**
     * 某一步真正开跑：先推计划光标，再推 STEP RUNNING。
     *
     * @param localIndex intents 内的下标（0 开始）；续跑会自动加上 offset
     * @param intent     该步意图
     */
    public synchronized void beforeStep(int localIndex, RoutedIntent intent) {
        // 续跑快照可能让「已完成成员」夹在停等成员之后：按 key 定位原计划步序号，
        // 不用队列下标硬推，计划卡的 STEP / 光标才能原位更新。
        String key = intent == null || intent.candidate() == null || intent.candidate().route() == null
                ? "" : intent.candidate().route().getRouteKey();
        if (key != null && !key.isBlank() && beginStepAt(key.trim()) > 0) {
            return;
        }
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
    public synchronized int beginStepAt(String key) {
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
        emit(viewOf(PlanState.EXECUTING, List.of()));
        emitStep(stepIndex, member, StepState.RUNNING, "");
    }

    /**
     * 某一步结束：STEP 原位收成完成 / 失败。步骤正文只写短结果，
     * 完整成文结论留在该参与者的卡片里，不把计划 JSON 撑大。
     *
     * @param localIndex intents 内的下标
     * @param outcome    该步结果
     */
    public synchronized void afterStep(int localIndex, ChildOutcome outcome) {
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
    public synchronized void afterStepAt(String key, ChildOutcome outcome) {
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
    public synchronized void closeAnsweredStep(String text) {
        closeAnsweredStep(null, text);
    }

    /**
     * 按路由键收口被答复的询问步：续跑计划顺序与「已完成数量」解耦后，不能再拿 offset 猜。
     *
     * @param key  被答复成员路由键；空则退回旧的 offset 规则
     * @param text 步骤结果短文案
     */
    public synchronized void closeAnsweredStep(String key, String text) {
        int stepIndex = key == null || key.isBlank() ? offset : plan.indexOf(key.trim());
        if (stepIndex <= 0) {
            stepIndex = offset;
        }
        MaPlanMember member = stepIndex <= 0 ? null : memberAt(stepIndex);
        if (member == null) {
            return;
        }
        emitStep(stepIndex, member, StepState.DONE, text == null ? "已完成" : text);
    }

    /**
     * 中途停等：保留 EXECUTING 光标，不把等待中的成员标成完成。
     */
    public synchronized void pause() {
        int stepIndex = lastStepIndex <= 0 ? plan.cursor().stepIndex() : lastStepIndex;
        MaPlanMember member = memberAt(stepIndex);
        if (member != null) {
            plan = plan.withCursor(new MaPlanCursor(stepIndex, member.key(), plan.cursor().round(),
                    MaPlanCursor.STATE_EXECUTING));
        }
        emit(viewOf(PlanState.EXECUTING, List.of()));
    }

    /**
     * 整轮失败收口：光标停在最后一步，计划状态 FAILED；不伪装已通过。
     *
     * @param cause 失败原因（只记日志与步骤短文案，不把整段堆栈写进计划正文）
     */
    public synchronized void fail(Throwable cause) {
        failAt(null, cause);
    }

    /**
     * 按成员失败收口：计划 FAILED，光标停在真正被打断的那一步，并把该 STEP 收成 FAILED。
     *
     * <p>为什么需要按 key：并行波次会先把同批成员的 STEP 都推成 RUNNING，
     * 光看 {@link #lastStepIndex} 只能拿到最后一个 begin 的成员，超时就可能记错人。
     * 串行链由执行器传入实际失败的 stepKey，入口拓扑再调 {@link #fail(Throwable)} 时只做幂等跳过。
     *
     * <p>已流出的正文和已写入的产物不在这里处理：它们归参与者卡与 FILE 事件，
     * 本方法只收计划卡，不重写、不补造成员正文。
     *
     * @param memberKey 失败成员的路由键；空则退回最后一步
     * @param cause     失败原因；空时步骤短文案用「未完成」
     */
    public synchronized void failAt(String memberKey, Throwable cause) {
        // 执行器与拓扑可能各调一次：同一计划只收一次，避免重复 PLAN / STEP 帧
        if (failed) {
            return;
        }
        int stepIndex = memberKey == null || memberKey.isBlank()
                ? lastStepIndex : plan.indexOf(memberKey.trim());
        if (stepIndex <= 0) {
            stepIndex = lastStepIndex;
        }
        String reason = TrialFailure.userText(cause, "未完成");
        MaPlanMember member = memberAt(stepIndex);
        if (stepIndex > 0 && member != null) {
            // 步骤必须与计划一起收成 FAILED：只改计划状态会留下一条永远 RUNNING 的进度行
            emitStep(stepIndex, member, StepState.FAILED, reason);
            lastStepIndex = stepIndex;
        }
        failed = true;
        log.warn("方案本轮计划失败 planId={} step={} member={} cause={}", plan.planId(), stepIndex,
                member == null ? "" : member.key(), cause == null ? "unknown" : cause.getClass().getSimpleName());
        finishCursor(MaPlanCursor.STATE_FAILED, plan.size());
    }

    /**
     * 用户中断：保留当前光标位置，计划状态收成取消，不推进后续成员。
     *
     * <p>为什么不复用 {@link #fail(Throwable)}：中断不是执行失败，也不是「全部完成」。
     * 计划卡要停在「已结束」，刷新 / 回放都不能把未跑成员显示成已完成，
     * 也不能让右栏继续显示「执行中」。
     */
    public synchronized void cancel() {
        // 中断会穿过多层 catch（拓扑 + 续跑入口）：同一计划只收一次，避免重复 PLAN 帧
        if (MaPlanCursor.STATE_CANCELLED.equals(plan.cursor().state())) {
            return;
        }
        int stepIndex = lastStepIndex <= 0 ? plan.cursor().stepIndex() : lastStepIndex;
        MaPlanMember member = memberAt(stepIndex);
        String key = member == null ? plan.cursor().currentKey() : member.key();
        plan = plan.withCursor(new MaPlanCursor(stepIndex, key, plan.cursor().round(),
                MaPlanCursor.STATE_CANCELLED));
        emit(viewOf(PlanState.CANCELLED, List.of()));
        log.info("方案本轮计划已被用户中断 planId={} step={}", plan.planId(), stepIndex);
    }

    /**
     * 正常收口：全部成员有结论为 DONE，任一成员失败为 FAILED。
     *
     * @param outcomes 本轮执行结果
     */
    public synchronized void finish(List<ChildOutcome> outcomes) {
        boolean anyFailed = outcomes != null && outcomes.stream()
                .anyMatch(item -> !item.skipped() && item.turn() == null);
        finishCursor(anyFailed ? MaPlanCursor.STATE_FAILED : MaPlanCursor.STATE_DONE, plan.size());
    }

    /**
     * @return 当前计划快照，供停等快照 / 测试读取
     */
    public synchronized MaRoundPlan plan() {
        return plan;
    }

    /**
     * 重排后的路线（展示顺序）；动态补人提议 / 确认时写入。
     *
     * <p>只读：回修时用它找到「被展示在交付者与闸门之间」的写文件成员；执行派工仍只认
     * {@link MaRoundPlan#members()} 与依赖。没有补人时为空列表。
     *
     * @return 展示顺序的成员；没有补人时为空
     */
    public synchronized List<MaPlanMember> replannedRoute() {
        return replannedRoute;
    }

    /**
     * @return 本轮闸门声明；没有闸门时为空列表
     */
    public synchronized List<MaPlanGate> gates() {
        return plan.gates();
    }

    /**
     * 按闸门路由键取声明。
     *
     * @param gateKey 闸门 route_key
     * @return 闸门声明；没有时 null
     */
    public synchronized MaPlanGate gateOf(String gateKey) {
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
     * @param key 路由键
     * @return 步序号；不在计划里返回 0
     */
    public synchronized int stepIndexOf(String key) {
        return plan.indexOf(key);
    }

    /**
     * @param gateKey 闸门路由键
     * @return 该闸门已经发生的回修轮次；首轮为 0
     */
    public synchronized int reworkCount(String gateKey) {
        return reworkRounds.getOrDefault(gateKey == null ? "" : gateKey, 0);
    }

    /**
     * @return 本轮所有闸门的已回修轮次快照；停等续跑时据此恢复上限计数
     *
     * <p>到顶卡「再判一次」标记也并进同一份 map（键带 {@link #CAP_RECHECK_PREFIX}），
     * 保证停等快照能把它一起落库，续跑后不会重新弹回已经用过的到顶卡。
     */
    public synchronized Map<String, Integer> reworkCounts() {
        Map<String, Integer> counts = new HashMap<>(reworkRounds);
        for (String key : capRechecks) {
            counts.put(CAP_RECHECK_PREFIX + key, 1);
        }
        return Map.copyOf(counts);
    }

    /**
     * 记录用户在「回修到顶」卡上选了「让检查再判一次」。
     *
     * <p>只标记这一个闸门；到顶卡对同一闸门只会出现一次。标记与回修轮次一起落库，
     * 续跑后再次不通过时按当前结论收束，不再出同一张卡。
     *
     * @param gateKey 闸门路由键
     */
    public synchronized void markCapRecheck(String gateKey) {
        String key = gateKey == null ? "" : gateKey.trim();
        if (!key.isEmpty()) {
            capRechecks.add(key);
        }
    }

    /**
     * @param gateKey 闸门路由键
     * @return true 表示该闸门的到顶卡已经用过「再判一次」，不能再弹同一张卡
     */
    public synchronized boolean capRechecked(String gateKey) {
        return gateKey != null && capRechecks.contains(gateKey.trim());
    }

    /**
     * @param gateKey 闸门路由键
     * @return 该闸门因缺结论已经重新检查的次数；首轮为 0
     */
    public synchronized int missingVerdictCount(String gateKey) {
        return missingVerdictRetries.getOrDefault(gateKey == null ? "" : gateKey.trim(), 0);
    }

    /**
     * @return 本轮各闸门缺结论重试次数；停等续跑时据此恢复上限
     */
    public synchronized Map<String, Integer> missingVerdictCounts() {
        return Map.copyOf(missingVerdictRetries);
    }

    /**
     * 用户点了「让检查重新检查」：该闸门缺结论重试 +1。
     *
     * @param gateKey 闸门路由键
     * @return 累加后的次数
     */
    public synchronized int bumpMissingVerdict(String gateKey) {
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
            // 到顶卡「再判一次」标记与回修轮次同表落库：恢复时拆回独立集合
            if (key.startsWith(CAP_RECHECK_PREFIX)) {
                String gateKey = key.substring(CAP_RECHECK_PREFIX.length()).trim();
                if (!gateKey.isEmpty()) {
                    capRechecks.add(gateKey);
                }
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
     * 动态加人后重置某闸门的回修轮次：新补进来的交付者需要一轮新的复检预算，
     * 否则闸门第一次复检就又是「到顶」，补人等于白补。
     *
     * <p>整轮补人次数本身有硬顶（{@link MaDynamicAddTexts#MAX_ADDITIONS_PER_PLAN}），
     * 因此这里不会变成无限重试。只在补人通过平台校验后调用。
     *
     * @param gateKey 闸门路由键
     */
    public synchronized void resetRework(String gateKey) {
        String key = gateKey == null ? "" : gateKey.trim();
        if (key.isEmpty()) {
            return;
        }
        reworkRounds.remove(key);
        capRechecks.remove(key);
        stepRounds.remove(key);
        MaPlanGate gate = gateOf(key);
        if (gate != null && !gate.reworkToKey().isEmpty()) {
            stepRounds.remove(gate.reworkToKey());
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
    public synchronized ReworkTicket beginRework(String gateKey) {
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
    public synchronized int mainCorrectionCount(String memberKey) {
        return mainRounds.getOrDefault(memberKey == null ? "" : memberKey.trim(), 0);
    }

    /**
     * @return 本轮各成员的主纠错次数快照；停等续跑时据此恢复上限计数
     */
    public synchronized Map<String, Integer> mainCorrectionCounts() {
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
    public synchronized MainTicket beginMainCorrection(String memberKey) {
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
        emit(viewOf(planState, List.of()));
    }

    private void emitStep(int stepIndex, MaPlanMember member, StepState state, String text) {
        emitStepView(new StepView(stepIndex, member.title().isEmpty() ? member.key() : member.title(),
                state, text, plan.planId(), member.key(), plan.cursor().round(),
                plan.dispatchId(stepIndex, plan.cursor().round()), member.dependsOn()));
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

    /**
     * 把失败收口到真正被打断的那一位成员的计划步骤上。
     *
     * <p>只在有本轮计划坐标时生效；单 Agent / 普通路由没有计划卡，不必造一步。
     *
     * @param intent 被打断的成员意图；空则只按最后一步收口
     * @param cause  失败原因
     */
    static void failPlanAt(RoutedIntent intent, Throwable cause) {
        SchemeRoundPlanTracker plan = MaRoundPlanScope.current();
        if (plan != null) {
            plan.failAt(intent == null ? null : RoutedIntent.intentKey(intent), cause);
        }
    }

    /**
     * 停链前把已经跑完的成员步骤原地收口。
     *
     * <p>并行波次里某一位撞限时，同批其它成员可能已经完成；若不补收口，
     * 计划卡上会留下永远 RUNNING 的进度行，刷新后与失败终态矛盾。
     * 只写 STEP 状态，不重写成员正文与产物。
     *
     * @param outcomes 已经取到的成员结果（与提交顺序一致）
     */
    static void markCompletedPlanSteps(List<ChildOutcome> outcomes) {
        SchemeRoundPlanTracker plan = MaRoundPlanScope.current();
        if (plan == null || outcomes == null || outcomes.isEmpty()) {
            return;
        }
        for (ChildOutcome outcome : outcomes) {
            if (outcome == null || outcome.intent() == null) {
                continue;
            }
            plan.afterStepAt(RoutedIntent.intentKey(outcome.intent()), outcome);
        }
    }
}
