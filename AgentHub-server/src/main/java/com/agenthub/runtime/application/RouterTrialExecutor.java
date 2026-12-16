package com.agenthub.runtime.application;

import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.agent.domain.model.AgentRunMode;
import com.agenthub.agent.domain.model.AgentRuntimeConfig;
import com.agenthub.agent.domain.repository.AgentDefRepository;
import com.agenthub.agent.domain.repository.AgentRouteRepository;
import com.agenthub.obs.domain.ObsTraceHolder;
import com.agenthub.obs.domain.ObsTraceScope;
import com.agenthub.obs.domain.model.SpanType;
import com.agenthub.runtime.application.prompt.SystemPromptAssembler;
import com.agenthub.runtime.application.router.AggregateOutcome;
import com.agenthub.runtime.application.router.AnswerAggregator;
import com.agenthub.runtime.application.router.Candidate;
import com.agenthub.runtime.application.router.Candidates;
import com.agenthub.runtime.application.router.CompeteTopology;
import com.agenthub.runtime.application.router.CriticLoopTopology;
import com.agenthub.runtime.application.router.FixedTopology;
import com.agenthub.runtime.application.router.GateReworkPolicy;
import com.agenthub.runtime.application.router.RouterCandidateLoader;
import com.agenthub.runtime.application.router.RouterJudge;
import com.agenthub.runtime.application.router.RouterJudgePromptFactory;
import com.agenthub.runtime.application.router.RouterOutcomeAssembler;
import com.agenthub.runtime.application.router.RouterParallelTopology;
import com.agenthub.runtime.application.router.RouterThenSequenceTopology;
import com.agenthub.runtime.application.router.TurnNotes;
import com.agenthub.runtime.application.router.ChildOutcome;
import com.agenthub.runtime.application.router.ChildRunner;
import com.agenthub.runtime.application.router.MaNestedContext;
import com.agenthub.runtime.application.router.MaPauseScope;
import com.agenthub.runtime.application.router.MaPauseSignal;
import com.agenthub.runtime.application.router.MaRoundOutcomeJournal;
import com.agenthub.runtime.application.router.MaTargetRunner;
import com.agenthub.runtime.application.router.NestedRoute;
import com.agenthub.runtime.application.router.RoundPlanClosing;
import com.agenthub.runtime.application.router.RouteSpan;
import com.agenthub.runtime.application.router.RoutedIntent;
import com.agenthub.runtime.application.router.RouterClock;
import com.agenthub.runtime.application.router.RouterObs;
import com.agenthub.runtime.application.router.RouterTexts;
import com.agenthub.runtime.application.router.WorkflowTargetRunner;
import com.agenthub.runtime.application.router.GateReworkTexts;
import com.agenthub.runtime.application.workspace.WorkspaceSeedService;
import com.agenthub.runtime.domain.model.EffectiveLimits;
import com.agenthub.runtime.domain.model.AgentChoice;
import com.agenthub.runtime.domain.model.ChildPlanPendingView;
import com.agenthub.runtime.domain.model.GeneratedFile;
import com.agenthub.runtime.application.router.MaRoundPlanScope;
import com.agenthub.runtime.application.router.SchemePlanCoordinator;
import com.agenthub.runtime.application.router.SchemePlanRoster;
import com.agenthub.runtime.application.router.SchemeRoundPlanTracker;
import com.agenthub.runtime.domain.model.MaPauseMember;
import com.agenthub.runtime.domain.model.MaMainNote;
import com.agenthub.runtime.domain.model.MaPauseSnapshot;
import com.agenthub.runtime.domain.model.MaPlanGate;
import com.agenthub.runtime.domain.model.MaPlanMember;
import com.agenthub.runtime.domain.model.MaRunSpec;
import com.agenthub.runtime.application.workspace.WorkspaceRunJournal;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceScope;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceScopeContext;
import com.agenthub.runtime.domain.model.ParticipantView;
import com.agenthub.runtime.domain.model.RouteHint;
import com.agenthub.runtime.domain.model.RouteSticky;
import com.agenthub.runtime.domain.model.ScratchBoard;
import com.agenthub.runtime.domain.model.TrialTurn;
import com.agenthub.runtime.domain.model.WorkflowRunSpec;
import com.agenthub.runtime.domain.model.WorkflowRunView;
import com.agenthub.runtime.domain.service.CauseDigest;
import com.agenthub.runtime.domain.service.ChildSubQueryInput;
import com.agenthub.runtime.domain.service.FixedSequenceContext;
import com.agenthub.runtime.domain.service.LeafChoiceHolder;
import com.agenthub.runtime.domain.service.limit.RuntimeLimitResolver;
import com.agenthub.runtime.domain.service.ScratchContext;
import com.agenthub.runtime.domain.service.SoleChainHolder;
import com.agenthub.runtime.domain.service.TrialFailure;
import com.agenthub.runtime.domain.service.TrialProgress;
import com.agenthub.runtime.infra.agentscope.ReActTrialExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 一层 Router 试跑执行器。所属域：runtime。
 *
 * <p>按 {@code runtime_config_json.maTemplate} 早分支六套拓扑：
 * <ul>
 *   <li>{@code ROUTER_PARALLEL}：判路由输出有序 [{route_key, sub_query}] → ≥2 子并行 ReAct → 终答 CONCAT/SUMMARIZE/VOTE；</li>
 *   <li>{@code FIXED_PARALLEL}：跳过判路由，全部启用候选吃同一份用户原问并行执行（超上限按序跳过）；</li>
 *   <li>{@code FIXED_SEQUENCE}：跳过判路由，按 sort_order 串行 S1→S2→…，后步可见前置终答摘要；</li>
 *   <li>{@code CRITIC_LOOP}：跳过判路由，恰好 1 个执行者出稿 → 评审专家判定 → 有限回修，
 *       终答＝最后一版执行者输出（不拼接、不汇总）。</li>
     *   <li>{@code ROUTER_THEN_SEQUENCE}：判路由契约与 ROUTER_PARALLEL 相同，但命中子按<b>执行顺序</b>
 *       串行 S1→S2→…（复用固定串行的前置摘要纪律），最后 CONCAT/SUMMARIZE/VOTE。</li>
 *   <li>{@code COMPETE}：跳过判路由，全部启用候选吃同一份用户原问并行作答，再按
 *       {@code competeStrategy}（JUDGE_PICK / FIRST_SUCCESS）选优，终答＝赢家正文。</li>
 * </ul>
 * <p>终答汇总三种语义：{@code CONCAT} 拼接 / {@code SUMMARIZE} 父模型整合 / {@code VOTE} 评选模型投票选一路原文；
 * 后两者失败都降级 CONCAT。COMPETE 的 PICK 属于模板语义，与汇总策略不是一回事。
 * 多意图子执行强制隔离上下文（仅 sub_query，见 {@link ChildSubQueryInput}）；单意图可继承父历史。
 * 思考过程按子分段推送/落库，禁止收束拍扁成单条路由摘要。一子失败其它继续。
 * 观测挂点：根 ROUTE → （判路由模板：判路由 LLM）→（子 AGENT∥…/→…）→ 子内；子 AGENT 禁止挂 ROUTE/根。
 */
@Component
public class RouterTrialExecutor {

    private static final Logger log = LoggerFactory.getLogger(RouterTrialExecutor.class);

    /**
     * 参与者一个字都没产出时的终态说明。
     *
     * <p>为什么要落成正文而不是直接 return：卡片已经因为 begin 建出来了，没有正文也没有结束标记，
     * 前端只能一直显示「正在由「X」作答」直到整轮收尾。写一句明确说明，比让用户对着转圈猜更诚实，
     * 也不会把这类块伪装成「已完成作答」。
     */
    private static final String EMPTY_CONCLUSION_NOTE = "本轮未产出正文（该步骤已结束）。";

    /**
     * 读本轮「是否允许唯一叶子输出可点选项块」。
     *
     * @return true 仅当本轮由工作台显式开启；嵌套方案 / 调试 / 试跑一律 false
     */
    private static boolean notesLeafChoice() {
        TurnNotes notes = TurnNotes.current();
        return notes != null && notes.leafChoice;
    }

    /**
     * 本轮串行链是否允许建「停在成员询问处」的边界。
     *
     * <p>三条同时满足才开：
     * <ol>
     *   <li>工作台显式开启选项块（{@link #notesLeafChoice()}）；</li>
     *   <li>根层（depth 0）与一层嵌套（depth 1）——更深层没有恢复坐标，续跑只能还原最内层，
     *       中间方案的汇总与卡片收口都会缺，因此明确不开放；</li>
     *   <li>一层嵌套时，外层这一轮必须只派了它（{@link SoleChainHolder}）——多子链停住会丢兄弟步。</li>
     * </ol>
     *
     * @return true 表示可以给 ChildRunner 一个停等边界
     */
    private static boolean pauseScopeAllowed() {
        if (!notesLeafChoice()) {
            return false;
        }
        int depth = MaNestedContext.depth();
        if (depth == 0) {
            // 根层：与现网逐字一致，任何情况都维持原有停等口径
            return true;
        }
        return depth == 1 && SoleChainHolder.allows();
    }

    private final AgentRouteRepository routes;
    private final AgentDefRepository agents;
    /** 候选装载：旧路由行 / 方案候选表的过滤与去重口径都在这里，执行器只拿结果 */
    private final RouterCandidateLoader candidateLoader;
    /** 判路由提示词装配：提示词逐字与用户槽替换口径都在这里 */
    private final RouterJudgePromptFactory judgePrompts;
    /** 判路由决策：单问 / 多问 / 入口接待偏好 / 严格排序都在 {@code router} 包，本类只按下标回调 */
    private final RouterJudge judge;
    private final TrialBindingLoader loader;
    private final ReActTrialExecutor react;
    private final SystemPromptAssembler prompts;
    private final RuntimeLimitResolver limitResolver;
    private final TrialMemoryCoordinator memory;
    /** P&E 子派发：规划 / 逐步执行 / 汇总全复用单 Agent 那份实现，不另造执行器 */
    private final PlanTrialExecutor planRunner;
    /** 子计划待批登记与「同时仅 1 个」批准槽 */
    private final ChildPlanApprovalRegistry childApprovals;
    /** 并行子 Agent 的全局执行池；由 AsyncConfig 统一装配，禁止在方法内临时新建 */
    private final ThreadPoolTaskExecutor routerTaskExecutor;
    /** 终答汇总（CONCAT / SUMMARIZE / VOTE）与判路由模型解析 */
    private final AnswerAggregator answers;
    /** 子 Agent 执行（并行扇出 / 串行推进 / P&E 批准冒泡） */
    private final ChildRunner children;
    /** 工作流目标执行委托（刀5B）；正常由 runtime.infra 适配器实现，窄测可为空 */
    private final WorkflowTargetRunner workflowTargets;
    /** 分段 / 说明 / 跳过 / blocked / 汇总 / 粘性线路的组装口径，六套模板共用 */
    private final RouterOutcomeAssembler assembler;
    /** 固定模板拓扑：执行器只保留 `executeTemplates` 的早分支分派 */
    private final FixedTopology fixedTopology;
    /** ROUTER 并行拓扑：判路由之后的扇出执行体，判路由回调指向 {@link RouterJudge} */
    private final RouterParallelTopology routerParallelTopology;
    /** 路由后串行拓扑：判路由之后的串行接力，严格版判路由回调指向 {@link RouterJudge} */
    private final RouterThenSequenceTopology routerThenSequenceTopology;
    /** 评审环拓扑：跳过判路由的执行者 → 评审 → 回修串行链 */
    private final CriticLoopTopology criticLoopTopology;
    /** 竞争模板拓扑：跳过判路由的同题并行 → 选优，评委提示词与降级口径都在拓扑类里 */
    private final CompeteTopology competeTopology;
    /** 方案主本轮计划生成；未装配时入口以外的业务方案无法排人，会明确失败 */
    private final SchemePlanCoordinator schemePlanCoordinator;
    /** 线路工作区播种；窄测 / 旧装配为空时不播种，只保留临时目录隔离 */
    private final WorkspaceSeedService workspaceSeed;

    /**
     * 外层整轮还剩多少毫秒。嵌套方案上场时写入，内层整次超时与它取小；根层不设置。
     */
    private static final ThreadLocal<long[]> nestedRemainMs = new ThreadLocal<>();

    /**
     * 兼容构造：未装配工作流委托（窄测沿用）。
     *
     * @param routes             子路由
     * @param agents             子 Agent 定义
     * @param loader             ReAct 装配
     * @param react              官方 ReAct 执行
     * @param prompts            父 Agent 判定/汇总也要带平台前缀
     * @param limitResolver      父墙钟与子轮次
     * @param memory             子 Agent 补记忆段并公布注入统计
     * @param planRunner         PLAN_AND_EXECUTE 子执行（规划/逐步/汇总）
     * @param childApprovals     子计划批准槽与待批登记（进程内）
     * @param routerTaskExecutor 并行子执行池（有界队列 + CallerRuns），见 AsyncConfig
     */
    public RouterTrialExecutor(AgentRouteRepository routes, AgentDefRepository agents,
                               TrialBindingLoader loader, ReActTrialExecutor react, SystemPromptAssembler prompts,
                               RuntimeLimitResolver limitResolver, TrialMemoryCoordinator memory,
                               PlanTrialExecutor planRunner, ChildPlanApprovalRegistry childApprovals,
                               ThreadPoolTaskExecutor routerTaskExecutor) {
        this(routes, agents, loader, react, prompts, limitResolver, memory, planRunner, childApprovals,
                routerTaskExecutor, null, null, null);
    }

    /**
     * 兼容构造：装配本轮计划规划器，但不装配工作流委托（窄测用）。
     *
     * @param routes                子路由
     * @param agents                子 Agent 定义
     * @param loader                ReAct 装配
     * @param react                 官方 ReAct 执行
     * @param prompts               父 Agent 判定/汇总也要带平台前缀
     * @param limitResolver         父墙钟与子轮次
     * @param memory                子 Agent 补记忆段并公布注入统计
     * @param planRunner            PLAN_AND_EXECUTE 子执行（规划/逐步/汇总）
     * @param childApprovals        子计划批准槽与待批登记（进程内）
     * @param routerTaskExecutor    并行子执行池（有界队列 + CallerRuns），见 AsyncConfig
     * @param schemePlanCoordinator 方案主本轮计划生成；可空表示不启用
     */
    public RouterTrialExecutor(AgentRouteRepository routes, AgentDefRepository agents,
                               TrialBindingLoader loader, ReActTrialExecutor react, SystemPromptAssembler prompts,
                               RuntimeLimitResolver limitResolver, TrialMemoryCoordinator memory,
                               PlanTrialExecutor planRunner, ChildPlanApprovalRegistry childApprovals,
                               ThreadPoolTaskExecutor routerTaskExecutor,
                               SchemePlanCoordinator schemePlanCoordinator) {
        this(routes, agents, loader, react, prompts, limitResolver, memory, planRunner, childApprovals,
                routerTaskExecutor, null, schemePlanCoordinator, null);
    }

    /**
     * 兼容构造：装配工作流委托，但本轮计划规划器为空（旧窄测 / 未启用本轮计划）。
     *
     * @param routes             子路由
     * @param agents             子 Agent 定义
     * @param loader             ReAct 装配
     * @param react              官方 ReAct 执行
     * @param prompts            父 Agent 判定/汇总也要带平台前缀
     * @param limitResolver      父墙钟与子轮次
     * @param memory             子 Agent 补记忆段并公布注入统计
     * @param planRunner         PLAN_AND_EXECUTE 子执行（规划/逐步/汇总）
     * @param childApprovals     子计划批准槽与待批登记（进程内）
     * @param routerTaskExecutor 并行子执行池（有界队列 + CallerRuns），见 AsyncConfig
     * @param workflowTargets    工作流目标执行委托（刀5B）；为空时工作流候选按「已跳过」处理
     */
    public RouterTrialExecutor(AgentRouteRepository routes, AgentDefRepository agents,
                               TrialBindingLoader loader, ReActTrialExecutor react, SystemPromptAssembler prompts,
                               RuntimeLimitResolver limitResolver, TrialMemoryCoordinator memory,
                               PlanTrialExecutor planRunner, ChildPlanApprovalRegistry childApprovals,
                               ThreadPoolTaskExecutor routerTaskExecutor,
                               WorkflowTargetRunner workflowTargets) {
        this(routes, agents, loader, react, prompts, limitResolver, memory, planRunner, childApprovals,
                routerTaskExecutor, workflowTargets, null, null);
    }

    /**
     * 生产构造：全部执行拓扑 + 工作流委托 + 方案主本轮计划规划器。
     *
     * @param routes                 子路由
     * @param agents                 子 Agent 定义
     * @param loader                 ReAct 装配
     * @param react                  官方 ReAct 执行
     * @param prompts                父 Agent 判定/汇总也要带平台前缀
     * @param limitResolver          父墙钟与子轮次
     * @param memory                 子 Agent 补记忆段并公布注入统计
     * @param planRunner             PLAN_AND_EXECUTE 子执行（规划/逐步/汇总）
     * @param childApprovals         子计划批准槽与待批登记（进程内）
     * @param routerTaskExecutor     并行子执行池（有界队列 + CallerRuns），见 AsyncConfig
     * @param workflowTargets        工作流目标执行委托（刀5B）；为空时工作流候选按「已跳过」处理
     * @param schemePlanCoordinator  方案主本轮计划生成；Spring 装配非空
     */
    @Autowired
    public RouterTrialExecutor(AgentRouteRepository routes, AgentDefRepository agents,
                               TrialBindingLoader loader, ReActTrialExecutor react, SystemPromptAssembler prompts,
                               RuntimeLimitResolver limitResolver, TrialMemoryCoordinator memory,
                               PlanTrialExecutor planRunner, ChildPlanApprovalRegistry childApprovals,
                               @Qualifier("routerTaskExecutor") ThreadPoolTaskExecutor routerTaskExecutor,
                               WorkflowTargetRunner workflowTargets,
                               SchemePlanCoordinator schemePlanCoordinator,
                               WorkspaceSeedService workspaceSeed) {
        this.routes = routes;
        this.agents = agents;
        this.candidateLoader = new RouterCandidateLoader(routes, agents);
        this.judgePrompts = new RouterJudgePromptFactory(prompts);
        this.loader = loader;
        this.react = react;
        this.prompts = prompts;
        this.limitResolver = limitResolver;
        this.memory = memory;
        this.planRunner = planRunner;
        this.childApprovals = childApprovals;
        this.routerTaskExecutor = routerTaskExecutor;
        this.workflowTargets = workflowTargets;
        this.schemePlanCoordinator = schemePlanCoordinator;
        this.workspaceSeed = workspaceSeed;
        // 汇总（CONCAT/SUMMARIZE/VOTE）与判路由模型解析由协作者承担；构造参数只做装配，不在这里分派
        this.answers = new AnswerAggregator(loader, prompts, react);
        // 判路由决策独立成 RouterJudge：模板拓扑只依赖一个「选谁 / 按什么顺序」的结果，
        // 提示词仍走已装配的 RouterJudgePromptFactory，执行器不再内联单问 / 多问 / 入口偏好
        this.judge = new RouterJudge(agents, react, judgePrompts, answers);
        // 子执行同样在构造器内装配：模板执行器只保留「选谁、按什么顺序跑」的编排决策；
        // 刀5 命中 MA 候选时用 this::runMaTarget 回到本执行器，刀5B 工作流候选走注入的实现
        this.children = new ChildRunner(loader, react, memory, planRunner, childApprovals, routerTaskExecutor,
                this::runMaTarget, workflowTargets, answers, workspaceSeed);
        // 组装与固定模板拓扑同样在构造器内装配：直播出口与停等边界判定仍由本执行器持有，按回调注入
        this.assembler = new RouterOutcomeAssembler();
        this.fixedTopology = new FixedTopology(candidateLoader, children, answers, assembler,
                outlet -> childBodyOutlet(outlet, true), RouterTrialExecutor::pauseScopeAllowed);
        // ROUTER 并行拓扑同样在构造器内装配：判路由走 judge::choose（单问兜底顺序在其内部），
        // 直播出口与选项块开关按回调注入，不搬冻结面
        this.routerParallelTopology = new RouterParallelTopology(candidateLoader, children, answers, assembler,
                outlet -> childBodyOutlet(outlet, true), RouterTrialExecutor::notesLeafChoice, judge::choose);
        // 路由后串行与评审环同理：严格版判路由走 judge::chooseOrdered（无兜底，原样失败），
        // 直播出口 / 停等边界 / 根解析都留在本执行器，评审环的阶段正文用静音版出口
        this.routerThenSequenceTopology = new RouterThenSequenceTopology(candidateLoader, children, answers,
                assembler, outlet -> childBodyOutlet(outlet, true), RouterTrialExecutor::pauseScopeAllowed,
                judge::chooseOrdered, schemePlanCoordinator);
        this.criticLoopTopology = new CriticLoopTopology(candidateLoader, children, answers, assembler,
                outlet -> childBodyOutlet(outlet, false), agents);
        // 竞争模板：同题并行 + 选优；本模板不判路由，评委提示词与降级顺序随拓扑一起搬，
        // 直播出口仍按回调留下，子正文照旧按身份增量出字
        this.competeTopology = new CompeteTopology(candidateLoader, children, answers, assembler,
                outlet -> childBodyOutlet(outlet, true), react, prompts);
    }

    /**
     * 方案已绑定的判路由 / 汇总模型：给编排之外的一次性判定取模型用（等待卡「停 / 答」等）。
     *
     * <p>为什么从这里出：解析口径只有一份，在 {@link AnswerAggregator#resolveRouterModel}
     * （方案优先，旧 Agent 试跑才回落 ROUTER 槽）；而容器里持有该聚合器的正是本执行器
     * （构造器内装配，<b>没有</b>注册成 Bean）。外部若自己再 new 一个聚合器，
     * 既多一个实例，也让这条解析规则出现第二份实现，容易两处口径漂移。
     *
     * <p>线程：只读解析，无状态；可在请求线程内直接调用。
     *
     * @param parent 旧 Agent 试跑的 ROUTER；方案链路为 null
     * @param spec   方案执行来源；可空
     * @return 模型实例 id；都不可用时为空（调用方按降级处理，不得借用别的槽位）
     */
    public Optional<Long> resolveRouterModel(AgentDef parent, MaRunSpec spec) {
        return answers.resolveRouterModel(parent, spec);
    }

    /**
     * @param parent    已启用的 ROUTER
     * @param userText  用户原文
     * @param userId    平台用户
     * @param sessionId 试跑会话
     * @return 路由说明、子 Agent 的装配提示和执行结果
     */
    public RoutedTurn execute(AgentDef parent, String userText, long userId, long sessionId) {
        return execute(parent, null, userText, userText, userId, sessionId, null);
    }

    /**
     * 同 {@link #execute(AgentDef, String, long, long)}。子 Agent 的增量交给 progress；
     * 路由判定结果经 {@link TrialProgress#route} 推给前端（可多条）。CONCAT/SUMMARIZE 等齐后再出终答。
     *
     * @param modelUser 已经拼好摘要、近轮和短期记忆的用户侧文本。路由判定仍用原文；子执行用 sub_query 改写
     * @param progress  可空
     * @return 路由说明、子 Agent 的装配提示和执行结果
     */
    public RoutedTurn execute(AgentDef parent, String userText, String modelUser, long userId, long sessionId,
                              TrialProgress progress) {
        return execute(parent, null, userText, modelUser, userId, sessionId, progress);
    }

    /**
     * 按方案执行一轮编排（MA-P2 刀2 起的主入口）。
     *
     * <p>读源规则：{@code spec} 非空时模板、上下文策略、候选与判路由模型全部来自 {@code ma_def}；
     * 为空时保持旧口径（从 {@code parent.runtime_config_json} + {@code agent_route} 读）。
     *
     * @param parent    旧 Agent 试跑的 ROUTER；方案运行传 {@code null}（方案以 ma_def 自己为根）
     * @param spec      方案执行来源；可空
     * @param userText  用户原文（判路由与子输入都从它出发）
     * @param modelUser 已注入记忆的用户侧文本；无记忆方案通常等于原文
     * @param progress  可空
     * @return 路由说明、子 Agent 的装配提示和执行结果
     */
    public RoutedTurn execute(AgentDef parent, MaRunSpec spec, String userText, String modelUser, long userId,
                              long sessionId, TrialProgress progress) {
        return execute(parent, spec, userText, modelUser, userId, sessionId, progress, null);
    }

    /**
     * 带线路提示的一轮编排（刀3：工作台沿用 / 强制换线）。
     *
     * <p>{@code hint} 只影响判路由提示词与「强制命中」两个分支：
     * <ul>
     *   <li>传 {@code null}（调试 / 试跑）时行为与刀3 之前逐字节一致；</li>
     *   <li>有沿用线路时只在提示词里说明「优先沿用」。本轮选定后只说这一次分发，
     *       不再追加「已将线路改派」去改已经说出的入口句；</li>
     *   <li>有强制线路且命中候选时跳过判路由；未命中则回落正常判路由并留一条可见说明。</li>
     * </ul>
     *
     * @param parent    旧 Agent 试跑的 ROUTER；方案运行传 {@code null}
     * @param spec      方案执行来源；可空
     * @param userText  用户原文
     * @param modelUser 已注入记忆的用户侧文本
     * @param progress  可空
     * @param hint      线路提示；可空
     * @return 路由说明、分段、终答与粘性回写指令
     */
    public RoutedTurn execute(AgentDef parent, MaRunSpec spec, String userText, String modelUser, long userId,
                              long sessionId, TrialProgress progress, RouteHint hint) {
        // 顶层调用不传观测父：方案根与 judge 继续父为空
        return execute(parent, spec, userText, modelUser, userId, sessionId, progress, hint, null);
    }

    /**
     * 同 {@link #execute(AgentDef, MaRunSpec, String, String, long, long, TrialProgress, RouteHint)}，
     * 并指定方案根的观测父。
     *
     * <p>只有 {@link #runMaTarget} 传入外壳 span。公开入口一律传 null，
     * 避免顶层单方案的根被挂到别的步骤下面。
     *
     * @param schemeObsParent 嵌套时的外壳 span；顶层为 null
     * @return 路由说明、分段、终答与粘性回写指令
     */
    private RoutedTurn execute(AgentDef parent, MaRunSpec spec, String userText, String modelUser, long userId,
                               long sessionId, TrialProgress progress, RouteHint hint, Long schemeObsParent) {
        // 本轮推理暂存：进入时换上一份新的，退出恢复（嵌套方案内联同线程时不能把外层的打掉）
        TurnNotes notes = new TurnNotes();
        /*
         * 「可点选项」开关从线程上下文读，而不是再加一个 execute 参数：
         * execute 是计划批准 / 试跑 / 工作台共用的编排入口，为一个只影响叶子提示词的开关
         * 改公开签名，会牵动所有既有调用点与桩。入口在调用前放置，这里只读一次。
         */
        notes.leafChoice = LeafChoiceHolder.enabled();
        TurnNotes previous = TurnNotes.swap(notes);
        try {
            RoutedTurn routed = executeScoped(parent, spec, userText, modelUser, userId, sessionId, progress, hint,
                    schemeObsParent);
            // 推理只补到返回值上供落库，路由结果与终答完全不受影响
            return routed.withNotes(notes.judgeReasoning.toString(), notes.conclusionName,
                    notes.conclusionReasoning.toString()).withGateway(notes.gateway);
        } finally {
            TurnNotes.restore(previous);
        }
    }

    /**
     * 串行方案续跑收口后的模型综述：与首跑同一套口径。
     *
     * <p>只有方案开关打开、且本轮真的出了平台收口时才请求一次。平台收口先压住不推页面，
     * 综述成功后再把思考与正文挂回 {@code ma-close-} 同一张卡推出去，
     * 顺序为「模型思考 → 综述正文 → 产物」。
     * 失败 / 超时 / 空回复 / 模型不可用再推平台拼接，产物仍在，不影响续跑已经成功收口的结论。
     *
     * @param closing       刚出的平台收口；空表示本轮不允许收口
     * @param parent        编排根；方案链路可空
     * @param spec          方案执行来源；可空
     * @param runtime       运行配置（读模型综述开关）
     * @param userId        平台用户
     * @param sessionId     会话
     * @param deadlineNanos 父墙钟
     * @param progress      直播出口
     */
    private void appendRoundSummary(RoundPlanClosing.Document closing, AgentDef parent, MaRunSpec spec,
                                    AgentRuntimeConfig runtime, long userId, long sessionId,
                                    long deadlineNanos, TrialProgress progress) {
        if (closing == null || runtime == null || !runtime.maModelSummaryOn()) {
            return;
        }
        boolean attached = false;
        try {
            Optional<AnswerAggregator.RoundSummary> summary =
                    answers.summarizeRoundClosing(parent, spec, closing.bodyJson(), userId, sessionId, deadlineNanos);
            if (summary.isPresent()) {
                AnswerAggregator.RoundSummary result = summary.get();
                attached = RoundPlanClosing.attachModelSummary(
                        closing.planId(), result.text(), result.thinking(), progress);
            }
        } finally {
            // 没挂上综述就放行压着的平台拼接，避免这一轮收口卡一直不出现
            if (!attached) {
                RoundPlanClosing.publishHeld(closing.planId(), progress);
            }
        }
    }

    /**
     * 串行方案停等后的续跑：从已落库计划的当前步继续，不判路由、不重写入口。
     *
     * <p>为什么单开一个入口而不是复用 {@link #execute}：续跑的输入不是「用户新问题」，
     * 而是「子问 + 已写结论 + 用户的回复」；再走一遍判路由会把这句话当新问题分给别人，
     * 时间线上还会多出「智能网关 → …」。这里只做三件事：
     * <ol>
     *   <li>用停等时的路由键从当前候选池重新取 AgentDef（停等期间被停用则明确失败）；</li>
     *   <li>把已跑完成员的结论作为前置摘要，把「刚才问的问题 + 用户回复」交给下一位成员；</li>
     *   <li>按原顺序继续剩余成员；任一位再次询问时由 ChildRunner 抛新的停等信号。</li>
     * </ol>
     *
     * <p><b>询问者本人不再重跑</b>：停在<b>只负责询问</b>的成员处时，那位成员的这一轮已经跑完
     * （问句就是它的终答），用户答复是给<b>计划下一位</b>的交接信息。若把答复再交回询问者，
     * 它的角色提示词里并没有「问完还要交付」的约束，就会把答复当成开工信号，自己把后续实现写掉；
     * 计划里原本该上场的实现成员永远轮不到。普通成员中途提问、或 {@code remaining} 为空的旧停等
     * （计划只有 1 步）保持原口径，让同一位专家接着干，不制造新的死路。
     *
     * <p>返回列表在「交接给下一位」时就是剩余成员（第 0 位是新上场的人）；在「同一位接着干」时
     * 第 0 位固定是被回复的那位。调用方据 {@link MaPauseSnapshot#getRemaining()} 与询问者角色
     * （{@link SchemePlanRoster#isAskOnly}）区分两种口径，落库侧再按 outcome 里是否含
     * 询问者反推同一个结论。
     *
     * @param parent    编排根；方案会话可空
     * @param spec      方案执行来源；可空表示旧 Agent 固定串行（本刀不主动产生停等）
     * @param state     从库里读出的停等快照
     * @param reply     用户回复文案（选项的服务端权威文案或输入框原文）
     * @param userId    会话归属人
     * @param sessionId 会话
     * @param progress  增量出口；可空（同步 send）
     * @return 续跑结果；顺序见上
     * @throws MaPauseSignal 后续成员再次发出询问
     * @throws TrialFailure  等待中的成员已停用 / 被删除，无法续跑
     */
    public List<ChildOutcome> resumeSerial(AgentDef parent, MaRunSpec spec, MaPauseSnapshot state, String reply,
                                           long userId, long sessionId, TrialProgress progress) {
        boolean schemeTurn = spec != null;
        AgentRuntimeConfig runtime = schemeTurn
                ? spec.runtime()
                : AgentRuntimeConfig.parse(parent.getRuntimeConfigJson(), parent.getRunMode());
        EffectiveLimits parentLimits = limitResolver.resolve(parent);
        long deadlineNanos = System.nanoTime() + Math.max(parentLimits.timeoutMs(), 1000L) * 1_000_000L;
        ObsTraceScope trace = ObsTraceHolder.current();
        RouteSpan route = RouteSpan.open(trace, "resume-sequence", rootId(parent));
        SchemeRoundPlanTracker roundPlan = null;
        try {
            RouterClock.assertBefore(deadlineNanos);
            // 候选按当前配置重新装载：停等期间被停用的成员不应继续跑，也不静默换成别人
            Candidates loaded = candidateLoader.load(rootId(parent), runtime, spec);
            Map<String, Candidate> byKey = new LinkedHashMap<>();
            for (Candidate candidate : loaded.usable()) {
                String key = routeKeyOf(candidate);
                if (!key.isEmpty()) {
                    byKey.putIfAbsent(key, candidate);
                }
            }
            MaPauseMember paused = state.getPausedMember();
            RoutedIntent pausedIntent = resumeIntent(paused, byKey);
            /*
             * 交接判定：只有「只负责询问」的成员在答复后才交给计划下一位，询问者只算
             * 「已答复并收口」，不再重跑。普通成员中途提问仍回落到「同一位接着干」，
             * 保持原生多步确认语义；旧停等 / 单步计划的 remaining 为空时同理。
             */
            boolean handOffToNext = pausedIntent != null
                    && SchemePlanRoster.isAskOnly(pausedIntent.candidate())
                    && state.getRemaining() != null && !state.getRemaining().isEmpty();
            List<RoutedIntent> intents = new ArrayList<>();
            if (!handOffToNext) {
                if (pausedIntent == null) {
                    String waitingName = paused == null || paused.getParticipantName() == null
                            ? "" : paused.getParticipantName();
                    throw new TrialFailure("等待中的专家「" + waitingName
                            + "」已停用或被移出方案，无法继续这条运行；请重新提问或调整方案候选");
                }
                intents.add(pausedIntent);
            }
            for (MaPauseMember member : state.getRemaining()) {
                RoutedIntent intent = resumeIntent(member, byKey);
                if (intent == null) {
                    // 已停用的剩余成员不冒充跑过：只记日志，由调用方在时间线留一句跳过说明
                    log.info("方案续跑跳过已停用成员 sessionId={} routeKey={}", sessionId, member.getRouteKey());
                    continue;
                }
                intents.add(intent);
            }
            // 询问者已答复但计划里剩余成员全被停用：没有可交接的人，明确失败而不是越界
            if (handOffToNext && intents.isEmpty()) {
                throw new TrialFailure("后续专家均已停用或被移出方案，无法继续这条运行；请重新提问或调整方案候选");
            }
            // 已完成成员照旧作为前置摘要；被回复的那位自己的旧答放进 override，不重复占摘要名额
            List<FixedSequenceContext.PriorStep> prior = new ArrayList<>();
            for (MaPauseMember member : state.getDone()) {
                prior.add(new FixedSequenceContext.PriorStep(member.getParticipantName(),
                        member.getAnswer(), member.isFailed(), filesOf(member.getTurn())));
            }
            if (handOffToNext) {
                // 交接给下一位时，询问者的成文结论必须进摘要：下一位要知道前面已经问清了什么
                prior.add(new FixedSequenceContext.PriorStep(handOffLabel(paused),
                        state.getPausedAnswer(), false,
                        paused == null ? List.of() : filesOf(paused.getTurn())));
            }
            String firstModelText = handOffToNext
                    ? resumeHandoffText(state, prior, intents.get(0), reply)
                    : resumeModelText(state, prior, reply);
            /*
             * 同一条串行链继续：scope 带上已写键，后续若再次询问，停等补写不会把已写过的人重写一遍。
             * 这里不重新读 LeafChoiceHolder：续跑本身就是「等待中的运行继续」，选项能力沿用原轮口径。
             */
            /*
             * 本轮计划续跑：只认停等快照里已有的 planId，旧停等（无计划卡）不补造。
             * 已完成成员（含已答复的询问者）进计划卡补全，STEP 接着往下编号；同一 planId 原位更新。
             */
            roundPlan = resumeRoundPlan(state, handOffToNext ? paused : null, progress, byKey);
            if (roundPlan != null) {
                MaRoundPlanScope.bind(roundPlan);
                // 回修计数随快照恢复：同一闸门沿用已用掉的打回次数，续跑后不会重新获得自动补课名额
                roundPlan.restoreReworkCounts(state.getGateReworks() == null
                        ? java.util.Map.of() : state.getGateReworks());
                // 缺结论重试次数同样恢复：到顶后不能再只靠「重新检查」空转
                roundPlan.restoreMissingVerdictCounts(state.getGateMissingRetries() == null
                        ? java.util.Map.of() : state.getGateMissingRetries());
                /*
                 * 主及时纠错：开关与交回次数都按停等时锁定的那一份恢复。
                 * 不读当前方案配置——停等期间改开关不能让同一轮中途漂移。
                 */
                roundPlan.mainCorrection(state.isMaMainCorrection());
                roundPlan.restoreMainCorrectionCounts(state.getMainReworks() == null
                        ? java.util.Map.of() : state.getMainReworks());
                /*
                 * 动态加人开关按当前方案配置恢复：等待行不存这个开关（触发标记也不落），
                 * 续跑必须重新锁定一次，否则续跑里到顶时 maDynamicAddOn() 恒为 false，
                 * 补人只会发生在首跑拓扑。
                 */
                roundPlan.dynamicAdd(runtime.maDynamicAddOn());
                // 询问者不再重跑：原位把它的 STEP 收成完成，计划卡才不会一直停在第 N 步 RUNNING
                if (handOffToNext) {
                    roundPlan.closeAnsweredStep(paused == null ? null : paused.getRouteKey(), "已答复");
                }
            }
            MaPauseScope resumeScope = handOffToNext
                    ? MaPauseScope.resumeWithAnswered(state, paused)
                    : MaPauseScope.resume(state);
            /*
             * 闸门策略池 = 已完成成员 + 待跑成员；声明与 roundPlan 共用快照锁定的那一份，
             * 禁止再从当前候选重算（已完成成员停用不能把全部门禁清成空表）。
             */
            List<RoutedIntent> gatePool = new ArrayList<>();
            for (MaPauseMember member : state.getDone()) {
                RoutedIntent doneIntent = resumeIntent(member, byKey);
                if (doneIntent != null) {
                    gatePool.add(doneIntent);
                }
            }
            gatePool.addAll(intents);
            List<MaPlanGate> lockedGates = roundPlan == null ? List.of() : roundPlan.gates();
            // 与 roundPlan 共用锁定声明；交回目标缺失时由打回路径明确失败，不在入口抢先误伤「已完成交付者被停用但仍能继续」的续跑
            GateReworkPolicy gatePolicy = roundPlan == null
                    ? null
                    : GateReworkPolicy.ofLocked(lockedGates, gatePool);
            /*
             * 缺结论停等后用户选了「让检查重新检查」：本次重检是同一成员的新访次。
             * 替换成一条新的机械路由行，前端才会另起一张检查卡，而不是把新结论追加到
             * 上一张「没有给出可执行结论」的停等卡里；上一轮的停等与用户选择保留在旧卡。
             */
            if (!handOffToNext && paused != null && pausedIntent != null
                    && MaPauseMember.STEP_CHECK_RETRY.equals(paused.getStepKind())
                    && !intents.isEmpty()) {
                intents.set(0, new RoutedIntent(pausedIntent.candidate(), pausedIntent.subQuery(),
                        pausedIntent.reason(), GateReworkTexts.retryCheckLine(paused.getParticipantName()),
                        pausedIntent.continuesPrevious()));
                log.info("检查重新检查按新访次续跑 sessionId={} key={}", sessionId, paused.getRouteKey());
            }
            /*
             * 步骤元数据与 intents 同序：非交接时第一位是 paused（可能是补课/复检/主纠错），
             * 其后是 remaining；交接给下一位时 intents 全来自 remaining。
             * resumePassFirst=true：仅用户答复后的续跑第一步可到顶放行一次，新计划第一位不会误放。
             */
            List<MaPauseMember> stepSources = resumeStepSources(handOffToNext, paused, state.getRemaining(),
                    intents.size());
            /*
             * 动态加人已确认：全链路只有这里真正改名单。续跑按模型给出的新计划顺序走，
             * 已经交卷的步骤不重跑。闸门触发时，排在新人后面的检查会再跑；
             * 主纠错触发时，刚被交回的那位已经跑过，不再重派，上一版产物带进前置摘要。
             * 未确认（用户在确认卡上选了「不补」）在上层就已经交回到顶询问，走不到这里。
             */
            Optional<RouterThenSequenceTopology.ConfirmedAdd> confirmed = roundPlan == null
                    ? Optional.empty()
                    : routerThenSequenceTopology.applyConfirmedAdd(state, roundPlan, loaded.usable(),
                    state.getUserText());
            List<ChildOutcome> outcomes;
            boolean resumePassFirst = true;
            if (confirmed.isPresent()) {
                RouterThenSequenceTopology.ConfirmedAdd add = confirmed.get();
                Set<String> finished = new LinkedHashSet<>();
                for (MaPauseMember doneMember : state.getDone() == null ? List.<MaPauseMember>of() : state.getDone()) {
                    if (doneMember != null && doneMember.getRouteKey() != null && !doneMember.getRouteKey().isBlank()) {
                        finished.add(doneMember.getRouteKey().trim());
                    }
                }
                if (!add.gateTrigger()) {
                    // 主纠错：刚被交回的那位已经交过卷，由新计划里还没跑的人接上
                    if (paused != null && paused.getRouteKey() != null && !paused.getRouteKey().isBlank()) {
                        finished.add(paused.getRouteKey().trim());
                    }
                    String replacedAnswer = state.getPausedAnswer();
                    MaPauseMember replaced = state.getPausedMember();
                    if (replaced != null && replacedAnswer != null && !replacedAnswer.isBlank()) {
                        prior.add(new FixedSequenceContext.PriorStep(replaced.getParticipantName(),
                                replacedAnswer, replaced.isFailed(), filesOf(replaced.getTurn())));
                    }
                }
                Map<String, RoutedIntent> intentByKey = new LinkedHashMap<>();
                for (RoutedIntent intent : gatePool) {
                    String key = intentKeyOf(intent);
                    if (!key.isEmpty()) {
                        intentByKey.putIfAbsent(key, intent);
                    }
                }
                for (RoutedIntent addedIntent : add.addedIntents()) {
                    String key = intentKeyOf(addedIntent);
                    if (!key.isEmpty()) {
                        intentByKey.put(key, addedIntent);
                        gatePool.add(addedIntent);
                    }
                }
                List<RoutedIntent> nextIntents = new ArrayList<>();
                List<MaPauseMember> nextSources = new ArrayList<>();
                List<MaPlanMember> pendingMembers = RouterThenSequenceTopology.pendingAfterAdd(
                        roundPlan.plan().members(), finished);
                // 新计划里的序号按整份名单算：普通上场句与开场规划条上的 1、2、3 同源
                List<MaPlanMember> planMembers = roundPlan.plan().members();
                for (MaPlanMember member : pendingMembers) {
                    RoutedIntent intent = intentByKey.get(member.key().trim().toLowerCase(java.util.Locale.ROOT));
                    if (intent == null) {
                        throw new TrialFailure("补人后的计划成员「" + member.key()
                                + "」已停用或被移出方案，无法继续这条运行");
                    }
                    String task = member.task() == null ? "" : member.task().trim();
                    /*
                     * 这些步骤在新计划里都是普通上台：路由文案按新计划的派工口径重新生成，
                     * 不能沿用停等快照里那条意图的路由句——它可能是补课 / 复检的机械句
                     * （「修复完成，交给 X 复检」），前端按机械词认访次，普通上场会被读成又一次复检。
                     * 真正的复检仍由执行侧在回修时单独给出那句文案，不受这里影响。
                     */
                    String routeLine = RouterTexts.serialRouteLine("本轮计划 ", intent.candidate(),
                            planPositionOf(planMembers, member), planMembers.size());
                    nextIntents.add(new RoutedIntent(intent.candidate(),
                            task.isEmpty() ? intent.subQuery() : task, intent.reason(), routeLine,
                            intent.continuesPrevious()));
                    // 按新计划的普通步上场：不沿用停等前的补课 / 复检步骤类型
                    nextSources.add(null);
                }
                if (nextIntents.isEmpty()) {
                    throw new TrialFailure("补人后的计划里没有还要执行的步骤");
                }
                gatePolicy = GateReworkPolicy.ofLocked(roundPlan.gates(), gatePool);
                resumeScope = resumeScope.withPlanVersion(add.version());
                // 第一位已是新计划里还没跑的人：不能再套用「刚被询问那位」的覆盖输入，也不再放行到顶
                firstModelText = null;
                resumePassFirst = false;
                intents = List.copyOf(nextIntents);
                /*
                 * 步骤来源按设计就是 null（按普通步上场），不能用 List.copyOf 拷贝——
                 * 那会因 null 元素直接抛 NPE。这里保留 null，交给 ChildRunner.buildResumeQueue。
                 */
                stepSources = new ArrayList<>(nextSources);
            }
            /*
             * 续跑旁路：本链每跑完一位就抄一份结果（深度锁定在进入本链时的层）。
             * 中途抛错时由续跑入口取走补写事件，不再出现「后半段只在直播里出现过、库里一行没有」。
             */
            MaRoundOutcomeJournal.begin(MaNestedContext.depth());
            /*
             * 续跑与首跑同一套补人：再次抛闸门回修到顶 / 主及时纠错到顶时，先出补人确认卡再停等，
             * 不把到顶询问直接交给用户。触发标记只从本次抛出的停等异常取（它不落等待行）。
             */
            try {
                outcomes = children.runFixedSequence(parent, state.getModelUser(),
                        state.getUserText(), userId, sessionId, deadlineNanos, progress, trace,
                        ChildRunner.childAgentParent(trace, route.id()), intents, runtime,
                        resumeScope, prior, firstModelText, true, gatePolicy, spec,
                        stepSources, resumePassFirst);
            } catch (MaPauseSignal pause) {
                if (roundPlan != null) {
                    // 提议成立时这里不返回：确认卡已推出去并按停等上抛，由外层停等落库
                    routerThenSequenceTopology.attemptDynamicAddOnResume(pause, roundPlan,
                            loaded.usable(), spec, runtime, parent, gatePool, state.getUserText(),
                            state.getModelUser(), userId, sessionId, deadlineNanos, progress, resumeScope);
                    // 补不出来：保持现网，把原来的到顶 / 缺结论询问留给用户
                    roundPlan.pause();
                }
                route.ok("串行方案续跑再次停等", null, null, "后续成员等待用户回复",
                        resumeRouteAttrs(runtime));
                throw pause;
            }
            if (roundPlan != null) {
                roundPlan.finish(outcomes);
            }
            String stopped = MaRoundOutcomeJournal.stopReason();
            if (stopped.isEmpty()) {
                route.ok("串行方案续跑", null, null, "从等待成员继续", resumeRouteAttrs(runtime));
                // 与首跑同一处组装：提前终止、再次停等、失败都走不到这里
                if (roundPlan != null) {
                    List<MaPauseMember> doneBefore = new ArrayList<>();
                    if (state.getDone() != null) {
                        doneBefore.addAll(state.getDone());
                    }
                    if (handOffToNext && paused != null) {
                        doneBefore.add(paused);
                    }
                    // 与首跑同一口径：综述开关打开时先不推平台拼接
                    boolean awaitSummary = runtime != null && runtime.maModelSummaryOn();
                    RoundPlanClosing.Document closing = RoundPlanClosing.emit(roundPlan, state.getSchemeName(),
                            RoundPlanClosing.fromResume(roundPlan.plan().members(), byKey, doneBefore, outcomes),
                            progress, !awaitSummary);
                    appendRoundSummary(closing, parent, spec, runtime, userId, sessionId, deadlineNanos, progress);
                }
            } else {
                // 补课失败导致提前终止：span 必须记 ERROR，不能把没跑完的一轮标成成功
                route.error("串行方案续跑提前终止", new TrialFailure(stopped));
            }
            return outcomes;
        } catch (MaPauseSignal pause) {
            // 后续成员又问了一次：计划保持 EXECUTING，交给调用方再落一次等待态
            if (roundPlan != null) {
                roundPlan.pause();
            }
            route.ok("方案再次停等", null, null, "后续成员等待用户回复", resumeRouteAttrs(runtime));
            throw pause;
        } catch (RuntimeException ex) {
            // 用户中断：计划收成已结束，不刷失败；其余异常仍按执行失败收口
            if (roundPlan != null) {
                if (TrialFailure.isCancelled(ex)) {
                    roundPlan.cancel();
                } else {
                    roundPlan.fail(ex);
                }
            }
            log.warn("串行方案续跑失败 sessionId={} type={} cause={}",
                    sessionId, ex.getClass().getSimpleName(), CauseDigest.of(ex));
            route.error("串行方案续跑失败", ex);
            throw ex;
        } finally {
            MaRoundPlanScope.clear();
            RouteSpan.unbind(trace);
        }
    }

    /**
     * @param intent 成员意图
     * @return 小写路由键；缺失时为空串
     */
    private static String intentKeyOf(RoutedIntent intent) {
        if (intent == null || intent.candidate() == null || intent.candidate().route() == null
                || intent.candidate().route().getRouteKey() == null) {
            return "";
        }
        return intent.candidate().route().getRouteKey().trim().toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * 成员在新计划里的执行序号（1 起）。
     *
     * <p>补人确认后的普通上场句要和开场规划条读同一份序号（1、2、3），
     * 不能按「还剩几步」重新编号，否则同一位成员在计划卡与派工句上的序号会对不上。
     *
     * @param members 新计划整份名单
     * @param member  待定位的成员
     * @return 1 起的执行序号；找不到时按第 1 位兜底（成员必然来自同一份名单，正常不会发生）
     */
    private static int planPositionOf(List<MaPlanMember> members, MaPlanMember member) {
        if (members == null || member == null || member.key() == null) {
            return 1;
        }
        String key = member.key().trim();
        for (int i = 0; i < members.size(); i++) {
            MaPlanMember one = members.get(i);
            if (one != null && one.key() != null && one.key().trim().equalsIgnoreCase(key)) {
                return i + 1;
            }
        }
        return 1;
    }

    /**
     * 从停等快照里的成员终态取产物文件名。
     *
     * <p>续跑时前面成员的产物路径只留在快照的 turn 里；前置摘要带上文件名，
     * 后面按计划上场的成员才能沿用原文件。
     *
     * @param turn 成员完整终态；可空
     * @return 去重后的产物文件名；没有时为空列表
     */
    private static List<String> filesOf(TrialTurn turn) {
        if (turn == null || turn.getFiles() == null) {
            return List.of();
        }
        return turn.getFiles().stream()
                .map(file -> file == null || file.fileName() == null ? "" : file.fileName().trim())
                .filter(name -> !name.isEmpty())
                .distinct()
                .toList();
    }

    /**
     * 续跑第一位的模型输入：本步子问 + 已写结论 + 刚才的提问 + 用户回复。
     *
     * <p>为什么把「刚才的提问」也带上：续跑是一次全新的模型调用，不给它问句，它只会看到
     * 「用户说 2」，无法判断这是在回答哪个问题；重复问一遍又会打断等待语义。
     *
     * @param state  停等快照
     * @param prior  已完成成员的结论
     * @param reply  用户回复
     * @return 送给同一位专家的完整输入
     */
    private static String resumeModelText(MaPauseSnapshot state, List<FixedSequenceContext.PriorStep> prior,
                                          String reply) {
        MaPauseMember paused = state.getPausedMember();
        String question = paused == null || paused.getSubQuery() == null || paused.getSubQuery().isBlank()
                ? state.getUserText() : paused.getSubQuery();
        StringBuilder text = new StringBuilder(FixedSequenceContext.render(question, prior));
        String asked = state.getChoice() == null ? "" : state.getChoice().question();
        if (!asked.isBlank()) {
            text.append("\n\n【你刚才向用户提出的问题】\n").append(asked.trim());
        }
        String before = state.getPausedAnswer() == null ? "" : state.getPausedAnswer().trim();
        if (!before.isEmpty()) {
            text.append("\n\n【你在提问前已经写出的内容】\n").append(before);
        }
        text.append("\n\n【用户已经回复】\n").append(reply == null ? "" : reply.trim());
        text.append("\n\n请直接依据用户这次回复继续完成你的任务，不要再重复同一个问题。");
        return text.toString();
    }

    /**
     * 交接给计划下一位时的模型输入：本步子问 + 前置摘要 + 刚才的问句 + 用户回复。
     *
     * <p>与 {@link #resumeModelText} 的差别：这里给的是<b>另一位成员</b>，它没有问过任何问题，
     * 因此不写「你刚才问的」，只说明「上一环节问了什么、用户答了什么」，并明确它这一步是
     * 接手执行——避免它把已答复的确认再问一遍，或以为还要继续询问。
     *
     * @param state  停等快照（问句与用户答复的唯一真源）
     * @param prior  前置摘要（含已答复询问者的成文结论）
     * @param first  本次要上场的第一位成员意图
     * @param reply  用户回复文案
     * @return 送给下一位成员的完整输入
     */
    private static String resumeHandoffText(MaPauseSnapshot state, List<FixedSequenceContext.PriorStep> prior,
                                            RoutedIntent first, String reply) {
        String question = first == null || first.subQuery() == null || first.subQuery().isBlank()
                ? state.getUserText() : first.subQuery();
        StringBuilder text = new StringBuilder(FixedSequenceContext.render(question, prior));
        String asked = state.getChoice() == null ? "" : state.getChoice().question();
        if (!asked.isBlank()) {
            text.append("\n\n【上一环节向用户提出的问题】\n").append(asked.trim());
        }
        text.append("\n\n【用户已经回复】\n").append(reply == null ? "" : reply.trim());
        text.append("\n\n上一环节只负责确认，已经完成，不会再重复提问；请按上面的规则和用户这次答复，"
                + "直接开始你这一步的工作。");
        return text.toString();
    }

    /**
     * 交接摘要里的询问者展示名。
     *
     * @param member 已答复的询问者
     * @return 非空展示名
     */
    private static String handOffLabel(MaPauseMember member) {
        if (member == null) {
            return "上一环节";
        }
        String name = member.getParticipantName();
        return name == null || name.isBlank() ? "上一环节" : name;
    }

    /**
     * 续跑 ROUTE 的模板标记：让前端泳道认出这是「路由后串行」而不是默认并行，
     * 避免把同一张计划下的续跑又描述成「派发 N 个」。
     *
     * @param runtime 已归一化运行配置
     * @return ROUTE attrs
     */
    private static Map<String, Object> resumeRouteAttrs(AgentRuntimeConfig runtime) {
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("ma.template", runtime.maTemplateOrDefault());
        attrs.put("ma.context", runtime.maContextPolicyOrDefault());
        return attrs;
    }

    /**
     * 停等续跑时恢复本轮计划：只认快照里已落库的 planId，旧停等不补造计划卡。
     *
     * <p>并行波次可能让计划序号靠后的成员先完成；快照成员带 {@code planIndex} 时按原序号
     * 重排 done + paused + remaining，计划卡、依赖顺序与续跑赋值都不会被完成先后打乱。
     * 老快照没有序号时退回 done → answered → paused → remaining 的旧顺序。
     *
     * @param state    已落库的停等快照
     * @param answered 已被用户答复、不再重跑的询问者；为空表示由第一位续跑成员自己接手
     * @param progress 计划 / 步骤出口
     * @param byKey    当前候选池（按 route_key），用于恢复已完成成员的执行 / 闸门角色
     * @return 恢复后的跟踪器；快照无计划或配置已关时为空
     */
    private static SchemeRoundPlanTracker resumeRoundPlan(MaPauseSnapshot state, MaPauseMember answered,
                                                          TrialProgress progress,
                                                          Map<String, Candidate> byKey) {
        String planId = state.getMaPlanId();
        if (planId == null || planId.isBlank()) {
            return null;
        }
        // 先把快照里能定位的成员按 key 收齐：done / answered / paused / remaining 可能有重叠
        Map<String, MaPauseMember> snapshotByKey = new LinkedHashMap<>();
        collectSnapshotMembers(snapshotByKey, state.getDone());
        collectSnapshotMember(snapshotByKey, answered);
        collectSnapshotMember(snapshotByKey, state.getPausedMember());
        collectSnapshotMembers(snapshotByKey, state.getRemaining());
        List<MaPauseMember> ordered = new ArrayList<>(snapshotByKey.values());
        // planIndex 为空的老快照统一排到最后，保留收集顺序；新快照按原计划步序号重排
        ordered.sort(Comparator.comparingInt(member -> member.getPlanIndex() == null
                ? Integer.MAX_VALUE : member.getPlanIndex()));
        List<MaPlanMember> fullMembers = new ArrayList<>();
        List<RoutedIntent> roster = new ArrayList<>();
        Set<String> rosterKeys = new LinkedHashSet<>();
        boolean rosterComplete = byKey != null;
        for (MaPauseMember member : ordered) {
            if (member == null || member.getRouteKey() == null || member.getRouteKey().isBlank()) {
                continue;
            }
            Candidate candidate = byKey == null ? null : byKey.get(member.getRouteKey().trim());
            String role = SchemePlanRoster.isGate(candidate) ? MaPlanMember.ROLE_GATE : MaPlanMember.ROLE_WORK;
            // 屏障标记按当前候选恢复：计划卡回放时开场交接仍要区分「一次只派一位」的询问 / 闸门
            boolean barrier = candidate != null && (SchemePlanRoster.isAskOnly(candidate)
                    || SchemePlanRoster.isGate(candidate) || candidate.delegatedTarget());
            fullMembers.add(new MaPlanMember(member.getRouteKey(), member.getParticipantName(), role,
                    member.getSubQuery(), member.getDependsOn(), barrier));
            rosterComplete &= addRosterIntent(roster, rosterKeys, member, byKey);
        }
        /*
         * 门禁声明优先用停等快照锁定的那一份（与 GateReworkPolicy.ofLocked 同一份）。
         * 老等待行没有 planGates 时才兜底：名单完整才重算，不完整则空表（与改前兼容），
         * 但绝不能在「有锁定声明」时因某位已完成成员停用而 List.of()。
         */
        List<MaPlanGate> gates;
        if (state.getPlanGates() != null && !state.getPlanGates().isEmpty()) {
            gates = new ArrayList<>(state.getPlanGates());
        } else {
            gates = rosterComplete ? SchemePlanRoster.gatesOf(roster) : List.of();
        }
        // 续跑这里不重发首版计划成员：计划卡已在库里，由 beforeStep / finish 原位推进光标与状态
        if (fullMembers.isEmpty()) {
            return null;
        }
        return SchemeRoundPlanTracker.resumePlanned(planId, state.getMaPlanVersion(), state.getDepth(),
                fullMembers, gates, state.isMaPlanDependencyDispatch(), progress);
    }

    /**
     * 收集单个快照成员；空值直接忽略，避免 List.of(null) 抛 NPE。
     *
     * @param target 收集表
     * @param member 快照成员
     */
    private static void collectSnapshotMember(Map<String, MaPauseMember> target, MaPauseMember member) {
        if (member == null || member.getRouteKey() == null || member.getRouteKey().isBlank()) {
            return;
        }
        target.putIfAbsent(member.getRouteKey().trim(), member);
    }

    /**
     * 收集快照成员：同一 key 只留第一次出现的，避免 done 与 remaining 重复。
     *
     * @param target 收集表
     * @param members 快照成员
     */
    private static void collectSnapshotMembers(Map<String, MaPauseMember> target, List<MaPauseMember> members) {
        if (members == null) {
            return;
        }
        for (MaPauseMember member : members) {
            collectSnapshotMember(target, member);
        }
    }

    /**
     * 续跑队列与步骤元数据对齐：非交接时第一位是 paused，其后 remaining；交接时全是 remaining。
     *
     * @param handOffToNext 询问者已答复、交给下一位
     * @param paused        停等成员
     * @param remaining     剩余成员
     * @param intentCount   intents 长度
     * @return 与 intents 同序的步骤来源
     */
    private static List<MaPauseMember> resumeStepSources(boolean handOffToNext, MaPauseMember paused,
                                                         List<MaPauseMember> remaining, int intentCount) {
        List<MaPauseMember> sources = new ArrayList<>(Math.max(0, intentCount));
        List<MaPauseMember> rest = remaining == null ? List.of() : remaining;
        if (!handOffToNext && paused != null) {
            sources.add(paused);
        }
        sources.addAll(rest);
        // 长度与 intents 对齐：多截少补空（空按普通步），避免下标错位
        while (sources.size() < intentCount) {
            sources.add(null);
        }
        if (sources.size() > intentCount) {
            return new ArrayList<>(sources.subList(0, intentCount));
        }
        return sources;
    }

    /**
     * 把一位已完成成员还原成执行意图，供续跑时组装闸门成员池。
     *
     * @param roster 目标名单
     * @param keys   已加入的路由键
     * @param member 停等快照成员
     * @param byKey  当前候选池
     * @return true 表示还原成功；键为空、重复或候选缺失返回 false
     */
    private static boolean addRosterIntent(List<RoutedIntent> roster, Set<String> keys,
                                           MaPauseMember member, Map<String, Candidate> byKey) {
        if (member == null) {
            return true;
        }
        String key = member.getRouteKey() == null ? "" : member.getRouteKey().trim();
        if (key.isEmpty() || !keys.add(key)) {
            return true;
        }
        RoutedIntent intent = resumeIntent(member, byKey);
        if (intent == null) {
            return false;
        }
        roster.add(intent);
        return true;
    }

    /**
     * 从当前候选池还原一位成员的执行意图；候选已不可用时返回 null。
     *
     * @param member 停等快照里的成员
     * @param byKey  路由键 → 候选
     * @return 可执行意图；找不到候选时 null
     */
    private static RoutedIntent resumeIntent(MaPauseMember member, Map<String, Candidate> byKey) {
        if (member == null) {
            return null;
        }
        String key = member.getRouteKey() == null ? "" : member.getRouteKey().trim();
        Candidate candidate = key.isEmpty() || byKey == null ? null : byKey.get(key);
        if (candidate == null) {
            return null;
        }
        return new RoutedIntent(candidate, member.getSubQuery(), member.getReason(), member.getRouteLine());
    }

    /**
     * 候选的路由键；没有 route_key 时退回 Agent 主键（与参与者 id 的兜底一致）。
     *
     * @param candidate 候选
     * @return 非空键
     */
    private static String routeKeyOf(Candidate candidate) {
        String key = candidate.route().getRouteKey();
        if (key != null && !key.isBlank()) {
            return key.trim();
        }
        return candidate.agent() == null || candidate.agent().getId() == null
                ? "" : "#" + candidate.agent().getId();
    }

    /**
     * 这一轮方案的墙钟。旧 Agent 试跑仍用 Agent 自己的限制。
     *
     * <p>方案留空整次超时时用平台默认，不借用绑定 Agent 的超时。填了就用方案的值，并与硬顶取小。
     * 嵌套方案上场时再与外层剩余取小，和成员上场的口径一致。
     *
     * @param parent  旧 Agent 试跑的根；方案链路可空
     * @param spec    方案来源；空表示不是方案
     * @param runtime 已解析的运行配置
     * @return 本轮生效限制
     */
    private EffectiveLimits schemeRoundLimits(AgentDef parent, MaRunSpec spec, AgentRuntimeConfig runtime) {
        EffectiveLimits base = limitResolver.resolve(parent);
        if (spec == null) {
            return base;
        }
        Long configured = runtime == null ? null : runtime.maRunTimeoutMsOrNull();
        long own;
        // 窄测里的 resolver 往往只桩了 resolve，没有 YAML。留空时退回 resolve(null)，避免误用父 Agent 超时。
        if (limitResolver.properties() == null || limitResolver.properties().getTimeoutMs() == null) {
            own = configured == null ? limitResolver.resolve(null).timeoutMs() : Math.max(1000L, configured);
        } else {
            own = limitResolver.schemeRoundTimeoutMs(configured);
        }
        long[] remain = nestedRemainMs.get();
        if (remain != null) {
            own = Math.min(own, remain[0]);
        }
        return base.withTimeoutMs(own);
    }

    /**
     * 一轮编排的实际执行体。所属域：runtime。
     *
     * <p>与 {@link #execute} 分开的原因只有一个：入口负责「推理暂存的进入 / 退出」，
     * 执行语义（模板 → 判路由 → 子 Agent → 汇总）保持原样。
     */
    private RoutedTurn executeScoped(AgentDef parent, MaRunSpec spec, String userText, String modelUser,
                                     long userId, long sessionId, TrialProgress progress, RouteHint hint,
                                     Long schemeObsParent) {
        // 方案优先：模板与上下文策略以 ma_def.config_json 为准，避免执行时又读回 Agent 镜像
        AgentRuntimeConfig runtime = spec != null
                ? spec.runtime()
                : AgentRuntimeConfig.parse(parent.getRuntimeConfigJson(), parent.getRunMode());
        // 方案填了整次超时就用方案自己的值；留空用平台默认。嵌套上场再与外层剩余取小。
        EffectiveLimits parentLimits = schemeRoundLimits(parent, spec, runtime);
        // 共享草稿区（MA-P1 刀7）：只有选中 SHARED_SCRATCH 才开板；板是「本轮 run 级」状态，
        // 挂在线程上下文里随根执行传下去，根结束（成功 / 失败 / 取消）后 close 丢弃，不落库、不跨轮复用
        ScratchBoard scratch = runtime.scratchOn() ? new ScratchBoard() : null;
        // 入口参与者「真正开始」：先于本次判路由的任何思考，前端据此立刻画出入口块。
        // 只在最外层推：嵌套方案已有自己的 scheme begin，不能再多一个同名的入口块。
        if (progress != null && MaNestedContext.depth() == 0) {
            ParticipantView gateway = ParticipantView.gateway(
                    "gw-" + (rootId(parent) == null ? "ma-" + (spec == null ? "0" : spec.maId()) : rootId(parent)),
                    rootName(parent, spec));
            progress.beginParticipant(gateway);
            // 与 SSE 同一份身份，供时间线在入口思考之前落一行 participant
            TurnNotes current = TurnNotes.current();
            if (current != null) {
                current.gateway = gateway;
            }
        }
        if (scratch == null) {
            return executeRun(parent, spec, userText, modelUser, userId, sessionId, progress, runtime, parentLimits,
                    hint, schemeObsParent);
        }
        try {
            return ScratchContext.callAs(scratch, "", () ->
                    executeRun(parent, spec, userText, modelUser, userId, sessionId, progress, runtime, parentLimits,
                            hint, schemeObsParent));
        } finally {
            // 取消 / 异常同样走到这里：停止接受新写，已写入内容本轮内仍可读，下一轮直接消失
            scratch.close();
        }
    }

    /**
     * 命中 MA 候选后，在同一条会话里跑目标方案（刀5）。所属域：runtime。
     *
     * <p>为什么复用本执行器的 {@link #execute}：目标方案就是另一份 {@code ma_def}，
     * 它自己的模板 / 候选 / 判路由模型与顶层方案完全一样；
     * 重写一条「跑别人方案」的平行实现只会让两套口径慢慢漂移。
     *
     * <p>硬边界：
     * <ul>
     *   <li><b>同会话</b>：{@code sessionId} 原样带下去，时间线 / 记忆 / 计量不换栈，不跳调试页；</li>
     *   <li><b>只一层</b>：目标方案的执行来源在装载时已剔除 MA 候选，这里再遇到也不会继续下探；</li>
     *   <li><b>不写线路</b>：外层线路由调用方回写；目标方案内部的路由不出本方法；</li>
     *   <li><b>不带提示</b>：{@code hint} 恒传 null，外层手动换线不穿透。</li>
     * </ul>
     *
     * @param intent       命中的子意图（route_key / 子问题）
     * @param target       目标方案执行来源
     * @param userText     用户原文
     * @param modelUser    已注入记忆的用户侧文本
     * @param userId       平台用户
     * @param sessionId    当前会话
     * @param deadlineNanos 外层墙钟截止
     * @param progress     可空；目标方案的子增量继续推给同一条时间线
     * @return 目标方案终答与时间线说明
     * @throws TrialFailure 目标方案不存在 / 目标方案执行失败
     */
    private MaTargetRunner.MaTargetResult runMaTarget(RoutedIntent intent, MaRunSpec target, String userText,
                                                      String modelUser, long userId, long sessionId,
                                                      long deadlineNanos, TrialProgress progress) {
        if (target == null) {
            throw new TrialFailure("目标编排方案不存在或已停用，请重新选择线路");
        }
        // 入口 → 方案 → 专家只进入一层；再往下套方案，到第 4 层才熔断
        if (MaNestedContext.depth() >= AgentRuntimeConfig.MAX_MA_NEST_DEPTH) {
            throw new TrialFailure(AgentRuntimeConfig.NEST_DEPTH_REJECTED);
        }
        RouterClock.assertBefore(deadlineNanos);
        ObsTraceScope trace = ObsTraceHolder.current();
        // 目标方案以自己为根：退出时要把父挂点还原，
        // 否则本轮后续的汇总 / 投票 LLM 会挂到编排根而不是 ROUTE。
        // previousParent 就是外壳 span（子执行开外壳后已 bind），嵌套方案根挂在它下面。
        Long previousParent = trace == null ? null : trace.implicitParent();
        // 外层模型步先摘下来：内层没开 LLM 时不能顺着「最近一条」挂回入口 judge
        ObsTraceScope.LlmCursor outerLlm = trace == null ? null : trace.captureLlmCursor();
        if (trace != null) {
            trace.restoreLlmCursor(null);
        }
        // 进入方案层时记下「这一层是哪个方案」：内层子专家的参与者 id 要带它，
        // 否则两层方案都分同名 route_key 时会被 putIfAbsent 认成同一个人，第二张卡不出。
        String schemeRouteKey = intent == null || intent.candidate() == null || intent.candidate().route() == null
                ? "" : intent.candidate().route().getRouteKey();
        /*
         * 入口判定推理在进入方案层之前就写进了外层 TurnNotes；进入方案层后 execute 会换上一份
         * 新的 TurnNotes，嵌套成员再触发停等时只带得走方案自己那份，入口那份会被换出线程上下文。
         * 因此先抓住外层笔记，停等抛上来时补回快照，供 pauseRun 在入口卡之后落一条 reasoning。
         */
        TurnNotes outerNotes = TurnNotes.current();
        boolean outermostEntry = MaNestedContext.depth() == 0;
        MaNestedContext.enter(schemeRouteKey);
        // 内层方案是外层的一名成员：自己的整次超时不能超过这一轮还剩的时间
        long[] previousRemain = nestedRemainMs.get();
        nestedRemainMs.set(new long[]{Math.max(1000L, (deadlineNanos - System.nanoTime()) / 1_000_000L)});
        // 内层方案与父线路共用作用域时也要记一层「仍在跑」：外层收口 / 上交前必须等到它归零
        WorkspaceScope nestedScope = WorkspaceScopeContext.current();
        WorkspaceRunJournal.enterNested(nestedScope);
        try {
            // parent 传 null：目标方案不需要任何 Agent 根，执行器按 spec 装配。
            // 观测父传外壳：只有这一层嵌套才把方案根挂上去，顶层调用仍传 null。
            RoutedTurn nested = execute(null, target, userText, modelUser, userId, sessionId, progress, null,
                    previousParent);
            List<String> notices = new ArrayList<>();
            // 目标方案内部每一跳原样带出去：时间线按「方案 → 各子专家」逐块展示，
            // 不再压成一条「子编排内部：路由到…」的说明句（那会让参与者全部隐身）
            List<NestedRoute> children = new ArrayList<>();
            if (nested.segments() != null) {
                for (RouteSegment segment : nested.segments()) {
                    children.add(new NestedRoute(segment.routeLine(), segment.turn(), segment.error(),
                            segment.participant(), segment.mainNote()));
                }
            }
            if (nested.notices() != null) {
                notices.addAll(nested.notices());
            }
            return new MaTargetRunner.MaTargetResult(nested.turn(), notices, children, nested.judgeReasoning(),
                    nested.conclusionName(), nested.conclusionReasoning());
        } catch (MaPauseSignal pause) {
            /*
             * 只有最外层入口这一趟才把外层笔记补进入口推理：更深层的停等，外层笔记属于
             * 上一层方案，补进去会让入口卡拿到别人的思考。已有值时也不覆盖（续跑可能已带）。
             */
            if (outermostEntry && pause.state() != null
                    && (pause.state().getEntryReasoning() == null
                    || pause.state().getEntryReasoning().isBlank())
                    && outerNotes != null && !outerNotes.judgeReasoning.toString().isBlank()) {
                pause.state().setEntryReasoning(outerNotes.judgeReasoning.toString());
            }
            throw pause;
        } finally {
            if (previousRemain == null) {
                nestedRemainMs.remove();
            } else {
                nestedRemainMs.set(previousRemain);
            }
            WorkspaceRunJournal.exitNested(nestedScope);
            MaNestedContext.exit();
            if (trace != null) {
                // 写回外层模型步，再把栈父还原到外壳；内层按父索引的 LLM 留在表里，不跟这次写回一起清掉
                trace.restoreLlmCursor(outerLlm);
                trace.bindParent(previousParent);
            }
        }
    }

    /**
     * 模板早分支与三条执行链的观测壳。所属域：runtime。
     *
     * <p>为什么单独一层：方案以自己为根，需要在所有模板之外再开一个「编排根」步骤；
     * 放在这里一层，六条模板分支就不必各自记住开关根步骤，执行语义（模板 → 判路由 →
     * 子 Agent → 汇总）原样保留在 {@link #executeTemplates}。
     *
     * @param parent       旧 Agent 试跑的 ROUTER；方案试跑传 null
     * @param spec         方案来源；可空（空＝旧 Agent 配置）
     * @param userText     用户原文
     * @param modelUser    已注入记忆的用户侧文本
     * @param progress     可空
     * @param runtime      已归一化的运行配置
     * @param parentLimits 父墙钟与轮次上限
     * @param hint            线路提示；可空（调试 / 试跑恒空）
     * @param schemeObsParent 方案根的观测父；顶层 null，嵌套时为外壳 span
     * @return 路由说明、分段与终答
     */
    private RoutedTurn executeRun(AgentDef parent, MaRunSpec spec, String userText, String modelUser, long userId,
                                  long sessionId, TrialProgress progress, AgentRuntimeConfig runtime,
                                  EffectiveLimits parentLimits, RouteHint hint, Long schemeObsParent) {
        // 方案以自己为根：开一个只读「编排根」步骤，泳道才有根，attrs 才能带 ma.def_id / code / template。
        // 父只在嵌套时指向外壳；顶层 schemeObsParent 为 null，根继续父为空。
        ObsTraceScope trace = ObsTraceHolder.current();
        Long maRootSpan = null;
        if (trace != null && spec != null) {
            maRootSpan = trace.open(SpanType.AGENT, RouterObs.maRootName(spec), null, schemeObsParent, null);
            trace.bindParent(maRootSpan);
        }
        RuntimeException failure = null;
        // 只有入口智能网关把 judge 挂到网关根上。普通单方案保持父空，退出时还原，不把开关留在内层。
        boolean previousHang = RouteSpan.judgeHangsOnRoot();
        RouteSpan.judgeHangsOnRoot(RouterJudge.isEntryRouter(spec));
        try {
            return executeTemplates(parent, spec, userText, modelUser, userId, sessionId, progress, runtime,
                    parentLimits, hint);
        } catch (MaPauseSignal pause) {
            // 停等不是失败：failure 保持 null，finally 按 OK 收编排根，由入口落等待态
            throw pause;
        } catch (RuntimeException ex) {
            // 虚拟根编排根同样要收尾：失败帧带脱敏 cause，泳道第一行就能定位
            failure = ex;
            throw ex;
        } finally {
            RouteSpan.judgeHangsOnRoot(previousHang);
            RouterObs.closeMaRoot(trace, maRootSpan, spec, failure);
        }
    }

    /**
     * 六模板分派与判路由主链（虚拟根 / 绑根共用）。所属域：runtime。
     *
     * <p>本方法只管执行语义，编排根的观测壳由 {@link #executeRun} 负责，
     * 因此这里不再重复开关根步骤，父子链与拆前完全一致。
     *
     * <p>执行体去向：评审环 / 竞争 / 固定模板 / 路由后串行 / ROUTER 并行都已各自成拓扑类
     * （{@link CriticLoopTopology} / {@link CompeteTopology} / {@link FixedTopology} /
     * {@link RouterThenSequenceTopology} / {@link RouterParallelTopology}）。
     * 这里只把判路由回调（{@link RouterJudge}）、直播出口、选项块开关与根解析
     * 作为现场 / 回调交出去，早分支顺序不变：评审环 → 竞争 → 固定模板 → 路由后串行 → 路由并行。
     */
    private RoutedTurn executeTemplates(AgentDef parent, MaRunSpec spec, String userText, String modelUser,
                                        long userId, long sessionId, TrialProgress progress,
                                        AgentRuntimeConfig runtime, EffectiveLimits parentLimits, RouteHint hint) {
        // 入口以外一律由方案主写本轮计划（并行或串行看计划里的依赖）。入口和旧 Agent 试跑仍走下面的模板分支。
        if (RouterThenSequenceTopology.businessSchemePlans(spec)) {
            return routerThenSequenceTopology.execute(parent, spec, userText, modelUser, userId, sessionId, progress,
                    runtime, parentLimits, rootId(parent), rootName(parent, spec));
        }
        // 模板早分支：评审环与固定模板都不判路由，整条执行链与判路由路径完全分开，避免语义互相污染
        if (runtime.isCriticLoop()) {
            // 评审环不判路由：执行者 / 评审者 / 轮次口径都在拓扑类里，根 id 仍按执行器解析后传入
            return criticLoopTopology.execute(parent, spec, userText, userId, sessionId, progress, runtime,
                    parentLimits, rootId(parent));
        }
        // 竞争选优：同题并发 → 选优取 1 个子终答；不判路由、不做多段拼接
        if (runtime.isCompete()) {
            return competeTopology.execute(parent, spec, userText, modelUser, userId, sessionId, progress, runtime,
                    parentLimits, rootId(parent), rootName(parent, spec));
        }
        if (runtime.isFixedTemplate()) {
            return executeFixed(parent, spec, userText, modelUser, userId, sessionId, progress, runtime,
                    parentLimits);
        }
        // 路由后串行：判路由契约与 ROUTER_PARALLEL 完全相同，只是把扇出换成「按执行顺序串行」。
        // 严格版 chooseOrdered 在 RouterJudge（无兜底，判路由失败即整次失败）
        if (runtime.isRouterThenSequence()) {
            return routerThenSequenceTopology.execute(parent, spec, userText, modelUser, userId, sessionId, progress,
                    runtime, parentLimits, rootId(parent), rootName(parent, spec));
        }
        // ROUTER 并行模板：判路由 + 扇出的执行体已搬到 RouterParallelTopology。
        // 判路由走 RouterJudge（点名 → 关键字 → 职责覆盖 → 模型 → 第一条兜底不变），
        // 直播出口 / 选项块开关 / 根解析也留在本类，早分支顺序与返回形状不变。
        return routerParallelTopology.execute(parent, spec, userText, modelUser, userId, sessionId, progress,
                runtime, parentLimits, hint, rootId(parent), rootName(parent, spec));
    }

    /**
     * 固定模板执行（FIXED_PARALLEL / FIXED_SEQUENCE）的分派。所属域：runtime。
     *
     * <p>执行体已搬到 {@link FixedTopology}：候选装载、并行上限、跳过、停等边界、执行、ROUTE 收尾
     * 与汇总都在拓扑类里，口径与拆前逐字一致。这里只把本轮编排现场（根 id / 根名 / 墙钟）交出去，
     * `executeTemplates` 的早分支顺序与返回形状不变。
     *
     * @param runtime       已解析的运行配置（模板与上下文策略从这里读）
     * @param parentLimits  父墙钟与轮次上限
     * @return 路由说明、分段与汇总后的终答
     */
    private RoutedTurn executeFixed(AgentDef parent, MaRunSpec spec, String userText, String modelUser, long userId,
                                    long sessionId, TrialProgress progress, AgentRuntimeConfig runtime,
                                    EffectiveLimits parentLimits) {
        return fixedTopology.execute(parent, spec, userText, modelUser, userId, sessionId, progress, runtime,
                parentLimits, rootId(parent), rootName(parent, spec));
    }

    /**
     * 子正文出口：直播时按身份转发正文增量，收尾只补「这一段还没流过」的结论。
     *
     * <p>为什么不再整段静音：旧实现把多子 / SUMMARIZE / VOTE 下每个子的 {@code assistant}
     * 全部丢掉，等该子结束才补一次整段。页面表现就是「泳道转很久 → 所有子专家同一拍冒出整段」，
     * 直播期间一个字都没有。前端早已按 {@code participantId} 分块（同一位参与者才合并），
     * 交错到达的增量会被切回各自分块，因此可以边生成边推。
     *
     * <p>不重影：收尾的 {@link TrialProgress#deliverParticipantConclusion(String, String)}
     * 只在「这一位一个增量都没推过」时才整段补（模型没走流式、或子只产出了工具步）。
     * 判定按参与者 id 记，并按线程保存当前归属——并行子各在各自线程上推，互不串味。
     *
     * @param progress 下游进度；可空（窄测 / 不展示进度）
     * @param liveBody true 表示转发正文增量（子专家边跑边出字）；
     *                 false 表示仍然整段静音（评审环：初稿若流出，回修后会变成两版答复）
     */
    private TrialProgress childBodyOutlet(TrialProgress progress, boolean liveBody) {
        if (progress == null) {
            return null;
        }
        /*
         * 当前归属 + 已出过正文的参与者。归属用 ThreadLocal：participantBound 保证
         * 「先 attribute 再转发」且与增量同线程顺序执行；集合用并发实现是因为并行子
         * 会在多个线程上同时登记。
         */
        ThreadLocal<String> current = new ThreadLocal<>();
        java.util.Set<String> streamed = java.util.concurrent.ConcurrentHashMap.newKeySet();
        // 本线程上这一位是否已经把正文推出去过：收尾据此决定要不要整段补
        ThreadLocal<Boolean> bodyStreamed = ThreadLocal.withInitial(() -> Boolean.FALSE);
        return new TrialProgress() {
            @Override
            public void phase(String phase) {
                progress.phase(phase);
            }

            @Override
            public void route(String summary) {
                progress.route(summary);
            }

            /** 参与者开始必须原样透传：这里只是正文出口，不是分块信号。 */
            @Override
            public void beginParticipant(ParticipantView participant) {
                // 换了一位：本线程的「已出正文」重新判定，避免串到上一位的结论去
                bodyStreamed.set(Boolean.FALSE);
                /*
                 * 同一位成员回修 / 复检会再次 begin：那是新访次，上一访次出过字不代表这一访次出过。
                 * 不清掉登记的话，这一访次若没走增量（非流式模型、或正文只在上一次出过），
                 * 收尾的整段结论会被当成重影吞掉——直播只剩卡头，刷新回放却有正文。
                 */
                if (participant != null && participant.id() != null && !participant.id().isBlank()) {
                    streamed.remove(participant.id());
                }
                progress.beginParticipant(participant);
            }

            /** 归属切换同样透传，同时记下本线程当前归属，供收尾判重影。 */
            @Override
            public void attributeParticipant(String participantId) {
                current.set(participantId == null ? "" : participantId);
                progress.attributeParticipant(participantId);
            }

            @Override
            public void reasoning(String delta) {
                progress.reasoning(delta);
            }

            /**
             * 归属刚推出去那条 route 的思考：正文出口只压 / 放正文，推理必须透传；
             * 用 pinned 通道才不会被下游的泳道包装器再重推一次泳道路由。
             */
            @Override
            public void reasoningPinned(String delta) {
                progress.reasoningPinned(delta);
            }

            @Override
            public void toolStart(String name) {
                // 工具开始：同样转发，让页面先看到「正在调用」胶囊
                progress.toolStart(name);
            }

            @Override
            public void tool(String name, String arguments, String result, boolean success) {
                progress.tool(name, arguments, result, success);
            }

            /**
             * 正文增量：直播路径按身份原样转发，并登记「这一位已经出过字」。
             *
             * <p>静音路径（评审环）仍然丢掉：初稿流出后回修，时间线上会留下两版答复。
             */
            @Override
            public void assistant(String delta) {
                if (delta == null || delta.isEmpty() || !liveBody) {
                    return;
                }
                String id = current.get();
                if (id != null && !id.isBlank()) {
                    streamed.add(id);
                }
                bodyStreamed.set(Boolean.TRUE);
                progress.assistant(delta);
            }

            /**
             * 撤回本线程这一位刚流出去的正文候选（其实是工具前的中途说明）。
             *
             * <p>必须同时撤销「已出正文」登记：这段字已经从卡片上摘掉了，
             * 收尾若没有新的终答，仍按现有口径补一句终态说明，不能留半截卡。
             */
            @Override
            public void assistantRetracted(String text) {
                if (text == null || text.isEmpty() || !liveBody) {
                    return;
                }
                String id = current.get();
                if (id != null && !id.isBlank()) {
                    streamed.remove(id);
                }
                bodyStreamed.set(Boolean.FALSE);
                progress.assistantRetracted(text);
            }

            /**
             * 参与者结束时的整段结论：已经按增量流过的**不重复补**，否则同一段正文出现两次。
             * 只有本线程这一位一个字都没流过（非流式模型 / 只有工具步 / 被撞限打断）才整段补。
             *
             * <p><b>空结论也要收口</b>：调用方现在对空正文也会调用本方法。一个字都没有时
             * 不能直接 return——否则这张卡既没有正文、也没有结束标记，前端只能等整轮 done，
             * 表现就是「一直转圈，汇总落屏时前面的空壳才一起闪现」。这里补一句明确的终态说明。
             */
            @Override
            public void deliverParticipantConclusion(String routeLine, String text) {
                if (!liveBody) {
                    // 评审环等静音口径不变：不补正文，也不在这里造终态说明
                    return;
                }
                String id = current.get();
                boolean alreadyStreamed = Boolean.TRUE.equals(bodyStreamed.get())
                        || (id != null && !id.isBlank() && streamed.contains(id));
                if (alreadyStreamed) {
                    return;
                }
                if (routeLine != null && !routeLine.isBlank()) {
                    progress.route(routeLine);
                }
                String body = text == null || text.isBlank() ? EMPTY_CONCLUSION_NOTE : text.trim();
                progress.assistant(body);
            }

            /**
             * 参与者终态原样透传：这里只压正文，不压「这一步结束了」这个事实。
             */
            @Override
            public void endParticipant(ParticipantView participant, String state, String note) {
                progress.endParticipant(participant, state, note);
            }

            /**
             * 内层方案要能写出子结论和汇总结论，不能再套一层外层正文出口。
             */
            @Override
            public TrialProgress conclusionChannel() {
                return progress.conclusionChannel();
            }

            /**
             * 产物必须原样透传：这里压的是正文，不是文件生成。
             * 漏掉这个覆写会让并行 / 汇总路径下的下载卡片凭空消失（默认实现是空操作）。
             */
            @Override
            public void file(GeneratedFile file) {
                progress.file(file);
            }

            /**
             * 结构化选项同样原样透传：它是「本步结果」，不是正文增量；
             * 被静音吞掉的话，汇总模板下用户就永远看不到 chips。
             */
            @Override
            public void choice(AgentChoice choice) {
                progress.choice(choice);
            }

            @Override
            public void choice(AgentChoice choice, Long eventId) {
                progress.choice(choice, eventId);
            }

            @Override
            public void choiceRetract() {
                progress.choiceRetract();
            }

            /**
             * 子计划待批必须原样透传：静音只针对助手正文，批准气泡不能被吞掉。
             */
            @Override
            public void childPlanPending(ChildPlanPendingView pending) {
                progress.childPlanPending(pending);
            }

            /**
             * 工作流执行卡片必须原样透传：这里压的是「并行子正文」，不是这张卡片本身。
             * 漏掉这个覆写会让多意图 / 汇总轮里的工作流节点时间轴完全不出现。
             */
            @Override
            public void workflow(WorkflowRunView view) {
                progress.workflow(view);
            }
        };
    }

    /**
     * 子 Agent 显示名：名称 → 编码 → 兜底文案。实现见 {@link RouterTexts#childLabel}.
     *
     * @param agent 子 Agent；可空
     * @return 非空展示名
     */
    private String childLabel(AgentDef agent) {
        return RouterTexts.childLabel(agent);
    }

    /**
     * 编排根主键：方案试跑没有 Agent 根，返回 null；旧 Agent 试跑返回 Agent 主键。
     *
     * <p>用于日志 / 计量归属 / 路由行查询；方案链路不依赖它（候选与模型都来自 spec）。
     *
     * @param parent 旧 Agent 试跑的 ROUTER；可为 null
     * @return Agent 主键或 null
     */
    private static Long rootId(AgentDef parent) {
        return parent == null ? null : parent.getId();
    }

    /**
     * 编排根展示名：方案名优先（方案就是根），旧 Agent 路径用 Agent 名。
     *
     * @param parent 旧 Agent 试跑的 ROUTER；可为 null
     * @param spec   方案来源；可空
     * @return 展示名；都为空时 null
     */
    private static String rootName(AgentDef parent, MaRunSpec spec) {
        if (spec != null) {
            return RouterObs.maRootName(spec);
        }
        return parent == null ? null : parent.getName();
    }

    /**
     * 判路由内部结果。所属域：runtime。
     *
     * <p>public 是因为产出方 {@code runtime.application.router.RouterJudge} 与消费方
     * {@code RouterParallelTopology} 都在 router 包；字段与兼容构造保持拆前语义，
     * 本刀不搬 DTO，仍随执行器一起演进。
     *
     * @param intents    命中的意图（至少 1 项）
     * @param manual     true 表示本轮由用户手动换线直接命中，跳过了判路由
     * @param forceMissed true 表示手动换线的目标已失效，本轮回落正常判路由
     */
    public record RoutedChoice(List<RoutedIntent> intents, boolean manual, boolean forceMissed,
                               boolean multiQuestion) {

        /**
         * 兼容构造：单问选择（点名 / 关键字 / 覆盖 / 模型 / 兜底）都不带「多问拆分」标记。
         *
         * @param intents    命中意图
         * @param manual     是否手动换线
         * @param forceMissed 强制目标是否失效
         */
        private RoutedChoice(List<RoutedIntent> intents, boolean manual, boolean forceMissed) {
            this(intents, manual, forceMissed, false);
        }
    }

    /**
     * 一轮编排的执行结果。所属域：runtime。
     *
     * @param summary      路由说明（时间线首行）
     * @param decisionBlock 多意图决策块（人话：「已判定 N 个意图，按序分给…」）；单意图为空。
     *                      机器可读的 route_key JSON 只进 ROUTE span attrs，不在这里
     * @param segments     每个子的分段
     * @param notices      SYSTEM 说明
     * @param turn         终答
     * @param sticky       线路粘性回写指令；null 表示不改（固定模板 / 评审环 / 竞争选优）
     * @param judgeReasoning 判路由模型这一轮的推理（入口块 / 方案分流块的思考）；落库后刷新仍可见
     * @param conclusionName 真汇总记录名（方案名）；没有真汇总时为 null
     * @param conclusionReasoning 汇总模型的推理；只在该步真的开始时才非空
     */
    public record RoutedTurn(String summary, String decisionBlock, List<RouteSegment> segments,
                             List<String> notices, TrialTurn turn, RouteSticky sticky,
                             String judgeReasoning, String conclusionName, String conclusionReasoning,
                             ParticipantView gateway) {

        /**
         * 兼容构造：多数模板分支不判路由、也没有真汇总。
         *
         * @param summary       路由说明
         * @param decisionBlock 多意图决策块
         * @param segments      分段
         * @param notices       说明
         * @param turn          终答
         * @param sticky        线路回写指令
         */
        public RoutedTurn(String summary, String decisionBlock, List<RouteSegment> segments,
                          List<String> notices, TrialTurn turn, RouteSticky sticky) {
            this(summary, decisionBlock, segments, notices, turn, sticky, null, null, null, null);
        }

        /**
         * 挂上本轮判定与汇总的推理（只用于落库，不改路由结果）。
         *
         * @param judge      判路由推理；可空
         * @param name       汇总记录名；可空
         * @param conclusion 汇总推理；可空
         * @return 补齐推理后的结果
         */
        public RoutedTurn withNotes(String judge, String name, String conclusion) {
            return new RoutedTurn(summary, decisionBlock, segments, notices, turn, sticky,
                    judge == null || judge.isBlank() ? null : judge,
                    name == null || name.isBlank() ? null : name,
                    conclusion == null || conclusion.isBlank() ? null : conclusion,
                    gateway);
        }

        /**
         * 挂上入口身份。嵌套方案没有入口 begin，传 null 时保持原值。
         *
         * @param who 入口参与者；可空
         * @return 带入口身份的结果
         */
        public RoutedTurn withGateway(ParticipantView who) {
            if (who == null) {
                return this;
            }
            return new RoutedTurn(summary, decisionBlock, segments, notices, turn, sticky,
                    judgeReasoning, conclusionName, conclusionReasoning, who);
        }
    }

    /**
     * 思考落库用的一个子 Agent 段。
     *
     * @param routeLine 「路由到 {名}（key），依据：…」
     * @param turn      该子执行结果；失败时可空
     * @param error     失败摘要；成功为 null
     * @param children  目标方案内部的下一层跳（「方案 → 各子专家」逐块展示用）；其余为空表
     * @param reasoning 该段自己的判定推理（只有方案分流会有：方案在分给子专家前想的那一段）
     * @param workflow  工作流目标的执行卡片终态（只有 WORKFLOW 目标会非空）；落库后刷新仍能看卡片
     * @param conclusionName      目标方案自己的汇总结论名；没有真汇总时为 null
     * @param conclusionReasoning 目标方案汇总模型的推理；随「方案结论：X」一起落库
     * @param participant         开跑时的身份；与 SSE begin 同一份。没开跑（跳过 / 说明行）为 null
     * @param mainNote            主及时纠错的短交接 + 判定思考；写在本段之后、下一位 begin 之前
     */
    public record RouteSegment(String routeLine, TrialTurn turn, String error, List<NestedRoute> children,
                               String reasoning, WorkflowRunView workflow, String conclusionName,
                               String conclusionReasoning, ParticipantView participant, MaMainNote mainNote) {

        /**
         * 兼容构造：普通子 Agent / 工作流目标没有下一层可展开，也没有自己的判定推理。
         *
         * @param routeLine 「路由到 {名}（key），依据：…」
         * @param turn      该子执行结果；失败时可空
         * @param error     失败摘要；成功为 null
         */
        public RouteSegment(String routeLine, TrialTurn turn, String error) {
            this(routeLine, turn, error, List.of(), null, null, null, null, null, null);
        }

        /**
         * 兼容构造：有下一层但没有自己的判定推理。
         *
         * @param routeLine 「路由到 {名}（key），依据：…」
         * @param turn      该子执行结果；失败时可空
         * @param error     失败摘要；成功为 null
         * @param children  下一层跳
         */
        public RouteSegment(String routeLine, TrialTurn turn, String error, List<NestedRoute> children) {
            this(routeLine, turn, error, children, null, null, null, null, null, null);
        }

        /**
         * 兼容构造：有判定推理、没有工作流卡片（方案分流走这条）。
         *
         * @param routeLine 路由行
         * @param turn      子执行结果
         * @param error     失败摘要
         * @param children  下一层跳
         * @param reasoning 本段判定推理
         */
        public RouteSegment(String routeLine, TrialTurn turn, String error, List<NestedRoute> children,
                            String reasoning) {
            this(routeLine, turn, error, children, reasoning, null, null, null, null, null);
        }

        /**
         * 兼容构造：有工作流卡片、没有目标方案汇总结论（工作流段与既有调用点走这条）。
         *
         * @param routeLine 路由行
         * @param turn      子执行结果
         * @param error     失败摘要
         * @param children  下一层跳
         * @param reasoning 本段判定推理
         * @param workflow  卡片终态
         */
        public RouteSegment(String routeLine, TrialTurn turn, String error, List<NestedRoute> children,
                            String reasoning, WorkflowRunView workflow) {
            this(routeLine, turn, error, children, reasoning, workflow, null, null, null, null);
        }

        /**
         * 兼容构造：结论名已有、身份稍后用 {@link #withParticipant} 补。
         *
         * @param conclusionName      汇总结论名
         * @param conclusionReasoning 汇总推理
         */
        public RouteSegment(String routeLine, TrialTurn turn, String error, List<NestedRoute> children,
                            String reasoning, WorkflowRunView workflow, String conclusionName,
                            String conclusionReasoning) {
            this(routeLine, turn, error, children, reasoning, workflow, conclusionName, conclusionReasoning,
                    null, null);
        }

        /**
         * 兼容构造：身份已有、没有主及时纠错交接（停等补写 / 旧调用点走这条）。
         *
         * @param routeLine           路由行
         * @param turn                子执行结果
         * @param error               失败摘要
         * @param children            下一层跳
         * @param reasoning           本段判定推理
         * @param workflow            卡片终态
         * @param conclusionName      汇总结论名
         * @param conclusionReasoning 汇总推理
         * @param participant         开跑时的身份
         */
        public RouteSegment(String routeLine, TrialTurn turn, String error, List<NestedRoute> children,
                            String reasoning, WorkflowRunView workflow, String conclusionName,
                            String conclusionReasoning, ParticipantView participant) {
            this(routeLine, turn, error, children, reasoning, workflow, conclusionName, conclusionReasoning,
                    participant, null);
        }

        /**
         * 挂上工作流卡片终态（不改其它字段）。
         *
         * @param view 卡片终态；null 时原样返回
         * @return 带卡片的段
         */
        public RouteSegment withWorkflow(WorkflowRunView view) {
            return view == null ? this
                    : new RouteSegment(routeLine, turn, error, children, reasoning, view,
                            conclusionName, conclusionReasoning, participant, mainNote);
        }

        /**
         * 挂上开跑时的身份（不改其它字段）。
         *
         * @param who 参与者身份；null 时原样返回
         * @return 带身份的段
         */
        public RouteSegment withParticipant(ParticipantView who) {
            return who == null ? this
                    : new RouteSegment(routeLine, turn, error, children, reasoning, workflow,
                            conclusionName, conclusionReasoning, who, mainNote);
        }

        /**
         * 挂上主及时纠错的短交接与判定思考（不改其它字段）。
         *
         * @param note 短交接记录；null 时原样返回
         * @return 带 note 的段
         */
        public RouteSegment withMainNote(MaMainNote note) {
            return note == null ? this
                    : new RouteSegment(routeLine, turn, error, children, reasoning, workflow,
                            conclusionName, conclusionReasoning, participant, note);
        }

        /** 下一层跳防御性归一：null → 空表，写时间线时不必逐处判空。 */
        public RouteSegment {
            children = children == null ? List.of() : List.copyOf(children);
            reasoning = reasoning == null || reasoning.isBlank() ? null : reasoning;
            conclusionName = conclusionName == null || conclusionName.isBlank() ? null : conclusionName;
            conclusionReasoning =
                    conclusionReasoning == null || conclusionReasoning.isBlank() ? null : conclusionReasoning;
        }
    }
}
