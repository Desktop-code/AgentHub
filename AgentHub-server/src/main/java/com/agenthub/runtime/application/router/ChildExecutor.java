package com.agenthub.runtime.application.router;
import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.agent.domain.model.AgentRunMode;
import com.agenthub.agent.domain.model.AgentRuntimeConfig;
import com.agenthub.obs.domain.ObsTraceHolder;
import com.agenthub.obs.domain.ObsTraceScope;
import com.agenthub.obs.domain.model.ObsStatus;
import com.agenthub.obs.domain.model.SpanClose;
import com.agenthub.obs.domain.model.SpanType;
import com.agenthub.obs.domain.service.ObsAttrs;
import com.agenthub.runtime.application.ChildPlanApprovalRegistry;
import com.agenthub.runtime.application.PlanTrialExecutor;
import com.agenthub.runtime.application.TrialBindingLoader;
import com.agenthub.runtime.application.TrialMemoryCoordinator;
import com.agenthub.runtime.application.workspace.WorkspaceRunJournal;
import com.agenthub.runtime.domain.model.AgentChoice;
import com.agenthub.runtime.domain.model.ChildPlanPendingView;
import com.agenthub.runtime.domain.model.ChoiceCapture;
import com.agenthub.runtime.domain.model.MemberConclusion;
import com.agenthub.runtime.domain.model.MemberConclusionCapture;
import com.agenthub.runtime.domain.model.GeneratedFile;
import com.agenthub.runtime.domain.model.ParticipantView;
import com.agenthub.runtime.domain.model.PendingPlan;
import com.agenthub.runtime.domain.model.PlanState;
import com.agenthub.runtime.domain.model.RunSession;
import com.agenthub.runtime.domain.model.TrialPlan;
import com.agenthub.runtime.domain.model.TrialTurn;
import com.agenthub.runtime.domain.model.WorkflowRunView;
import com.agenthub.runtime.domain.service.CauseDigest;
import com.agenthub.runtime.domain.service.ClosingSentence;
import com.agenthub.runtime.domain.service.ChildSubQueryInput;
import com.agenthub.runtime.domain.service.SchemeHistoryTexts;
import com.agenthub.runtime.domain.service.ChoiceCaptureHolder;
import com.agenthub.runtime.domain.service.EntryMaterialHolder;
import com.agenthub.runtime.domain.service.MemberConclusionCaptureHolder;
import com.agenthub.runtime.domain.service.limit.LimitHitReasons;
import com.agenthub.runtime.domain.service.PromptInjectionHolder;
import com.agenthub.runtime.domain.service.ScratchContext;
import com.agenthub.runtime.domain.service.TrialFailure;
import com.agenthub.runtime.domain.service.TrialProgress;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceScope;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceScopeContext;
import com.agenthub.runtime.infra.agentscope.ReActTrialExecutor;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 单个子执行：输入解析、参与者开跑与收口、目标方案 / 工作流 / 普通 ReAct / P&E 批准。
 * 所属域：runtime 的 application。
 *
 * <p>目标方案、目标工作流、普通 ReAct 和 P&E 批准留在同一次 {@link #runOneChild} 里，
 * 不按目标种类再拆。公开入口仍由 {@link ChildRunner} 转发，外部调用点不变。
 *
 * <p>不可动的线程约定：池满 CallerRuns 时子任务内联跑在请求线程，只有「当前线程 ≠ 提交线程」
 * 才清理 ThreadLocal，否则会把父请求的 trace 绑定一并抹掉。成员结论采集槽的安装与取走
 * 留在 {@link #runOneChildCaptured}；P&E 批准先占槽再规划，{@code finally} 里清登记并释放槽。
 */
final class ChildExecutor {

    private static final Logger log = LoggerFactory.getLogger(ChildExecutor.class);

    /** 子 Agent 的装配与记忆注入 */
    private final TrialBindingLoader loader;

    /** REACT 子执行 */
    private final ReActTrialExecutor react;

    /** 子 Agent 复用父会话的记忆策略 */
    private final TrialMemoryCoordinator memory;

    /** P&E 子的规划 / 续跑 */
    private final PlanTrialExecutor planRunner;

    /** 子计划批准槽与待批登记 */
    private final ChildPlanApprovalRegistry childApprovals;

    /** 目标方案执行委托；普通子 Agent 不走这里 */
    private final MaTargetRunner maTargets;

    /** 目标工作流执行委托；普通子 Agent / 方案目标都不走这里 */
    private final WorkflowTargetRunner workflowTargets;

    /**
     * 用与 {@link ChildRunner} 相同的一批注入对象装配，不另 new 执行器或线程池。
     *
     * @param loader          装配 REACT 子计划、收紧超时
     * @param react           REACT 子执行
     * @param memory          记忆召回与注入统计
     * @param planRunner      P&E 子规划与执行
     * @param childApprovals  单批准槽 + 待批登记
     * @param maTargets       目标方案执行委托
     * @param workflowTargets 目标工作流执行委托；可空
     */
    ChildExecutor(TrialBindingLoader loader, ReActTrialExecutor react, TrialMemoryCoordinator memory,
                  PlanTrialExecutor planRunner, ChildPlanApprovalRegistry childApprovals,
                  MaTargetRunner maTargets, WorkflowTargetRunner workflowTargets) {
        this.loader = loader;
        this.react = react;
        this.memory = memory;
        this.planRunner = planRunner;
        this.childApprovals = childApprovals;
        this.maTargets = maTargets;
        this.workflowTargets = workflowTargets;
    }

    /**
     * 当前请求里模型产出的可点询问。没有开启捕获（调试 / 并行 / 嵌套）时为空。
     *
     * @return 捕获到的选项；没有时为空
     */
    static AgentChoice capturedChoice() {
        ChoiceCapture capture = ChoiceCaptureHolder.current();
        return capture == null ? null : capture.choice();
    }

    /**
     * 跑单个子 Agent。
     * <p>
     * 线程约定：正常情况运行在 {@code routerTaskExecutor} 的池线程上；池满触发 CallerRuns 时会
     * <b>内联跑在提交线程</b>（试跑请求线程）。两种情形对 ThreadLocal 的处理必须不同：
     * 池线程跑完要清干净，避免池化线程串味；内联跑时若照清不误，会连带把父请求线程自己的
     * trace 绑定、span 栈与注入统计一起抹掉，导致随后的终答汇总丢失埋点。
     * 因此只有「当前线程 ≠ 提交线程」时才做清理，{@code submitter} 即为此判据。
     *
     * @param submitter 提交任务的线程；内联执行时等于当前线程
     * @param modelTextOverride 非空时直接用该文本送子 ReAct（固定串行按前置摘要拼好）；
     *                          空则按模板/意图自行解析（判路由与固定并行走这条）
     */
    public ChildOutcome runOneChild(AgentDef parent, RoutedIntent intent, String modelUser, String userText,
                                    long userId, long sessionId, long deadlineNanos, TrialProgress progress,
                                    ObsTraceScope trace, Long childParent, boolean parallelWorker,
                                    boolean isolateChild, Thread submitter, String modelTextOverride) {
        return runOneChild(parent, intent, modelUser, userText, userId, sessionId, deadlineNanos, progress,
                trace, childParent, parallelWorker, isolateChild, submitter, modelTextOverride, null);
    }

    /**
     * 同 {@link #runOneChild(AgentDef, RoutedIntent, String, String, long, long, long, TrialProgress,
     * ObsTraceScope, Long, boolean, boolean, Thread, String)}；额外写入角色类 attrs（评审环专用）。
     *
     * @param extraSpanAttrs 附加到子 AGENT span 的扁平字段；可空（普通模板传 null）
     */
    public ChildOutcome runOneChild(AgentDef parent, RoutedIntent intent, String modelUser, String userText,
                                    long userId, long sessionId, long deadlineNanos, TrialProgress progress,
                                    ObsTraceScope trace, Long childParent, boolean parallelWorker,
                                    boolean isolateChild, Thread submitter, String modelTextOverride,
                                    Map<String, Object> extraSpanAttrs) {
        return runOneChild(parent, intent, modelUser, userText, userId, sessionId, deadlineNanos, progress,
                trace, childParent, parallelWorker, isolateChild, submitter, modelTextOverride, extraSpanAttrs, false);
    }

    /**
     * 同 {@link #runOneChild(AgentDef, RoutedIntent, String, String, long, long, long, TrialProgress,
     * ObsTraceScope, Long, boolean, boolean, Thread, String, Map)}；额外决定本叶子是否允许输出可点选项块。
     *
     * <p>选项块只对「单专家 / 入口直分叶子」开放：多意图并行、串行交接、P&E 子与嵌套方案内层
     * 都不传 true（它们的提示词与旧口径逐字一致）。
     *
     * @param leafChoice true 表示系统提示追一段平台内置的选项块说明
     */
    public ChildOutcome runOneChild(AgentDef parent, RoutedIntent intent, String modelUser, String userText,
                                    long userId, long sessionId, long deadlineNanos, TrialProgress progress,
                                    ObsTraceScope trace, Long childParent, boolean parallelWorker,
                                    boolean isolateChild, Thread submitter, String modelTextOverride,
                                    Map<String, Object> extraSpanAttrs, boolean leafChoice) {
        return runOneChild(parent, intent, modelUser, userText, userId, sessionId, deadlineNanos, progress,
                trace, childParent, parallelWorker, isolateChild, submitter, modelTextOverride, extraSpanAttrs,
                leafChoice, false);
    }

    /**
     * 在 {@link #runOneChild} 外包一层成员结论采集：并行子线程各自开槽、各自读走，
     * 不依赖调用方在线程外补写，也不改串行链已有的采集口径。
     *
     * @param requireConclusion true 表示安装结论工具并把结果写回 turn
     * @return 子结果；结论已写进 {@code turn.memberConclusion}
     */
    ChildOutcome runOneChildCaptured(AgentDef parent, RoutedIntent intent, String modelUser,
                                             String userText, long userId, long sessionId, long deadlineNanos,
                                             TrialProgress progress, ObsTraceScope trace, Long childParent,
                                             boolean parallelWorker, boolean isolateChild, Thread submitter,
                                             String modelTextOverride, Map<String, Object> extraSpanAttrs,
                                             boolean leafChoice, boolean requireConclusion) {
        MemberConclusionCapture capture = requireConclusion ? MemberConclusionCaptureHolder.begin() : null;
        try {
            ChildOutcome outcome = runOneChild(parent, intent, modelUser, userText, userId, sessionId, deadlineNanos,
                    progress, trace, childParent, parallelWorker, isolateChild, submitter, modelTextOverride,
                    extraSpanAttrs, leafChoice, false, false, false, requireConclusion);
            if (capture != null) {
                MemberConclusion line = capture.take();
                if (line != null && outcome != null && outcome.turn() != null) {
                    outcome.turn().setMemberConclusion(line.text());
                }
            }
            return outcome;
        } finally {
            if (capture != null) {
                MemberConclusionCaptureHolder.end();
            }
        }
    }

    /**
     * 同 {@link #runOneChild(AgentDef, RoutedIntent, String, String, long, long, long, TrialProgress,
     * ObsTraceScope, Long, boolean, boolean, Thread, String, Map, boolean)}；
     * 额外决定本子产出的选项是否标成「运行正停在这里等用户」。
     *
     * <p>只有可停等串行链传 true；其它入口仍按普通一次性选项落库 / 出帧，行为与现网一致。
     *
     * @param waitingChoice true 表示本子的选项属于一条会挂起的运行
     */
    public ChildOutcome runOneChild(AgentDef parent, RoutedIntent intent, String modelUser, String userText,
                                    long userId, long sessionId, long deadlineNanos, TrialProgress progress,
                                    ObsTraceScope trace, Long childParent, boolean parallelWorker,
                                    boolean isolateChild, Thread submitter, String modelTextOverride,
                                    Map<String, Object> extraSpanAttrs, boolean leafChoice,
                                    boolean waitingChoice) {
        return runOneChild(parent, intent, modelUser, userText, userId, sessionId, deadlineNanos, progress,
                trace, childParent, parallelWorker, isolateChild, submitter, modelTextOverride, extraSpanAttrs,
                leafChoice, waitingChoice, false, false, false);
    }

    /**
     * 同 {@link #runOneChildCaptured(AgentDef, RoutedIntent, String, String, long, long, long, TrialProgress,
     * ObsTraceScope, Long, boolean, boolean, Thread, String, Map, boolean, boolean)}；
     * 额外标记这次是该成员的再次上场（主纠错交回）。
     *
     * <p>为什么单独给一个重载：主纠错交回不是闸门补课，但同样要在直播 / 回放里另起一张卡，
     * 否则同一位成员的两版正文会挤在同一个访次里，短交接也会被带回上一版正文之后。
     *
     * @param reworkVisit true 表示同一位成员再次上场，强制推一条机械短标题切访次
     * @return 本次访次结果
     */
    ChildOutcome runOneChildCaptured(AgentDef parent, RoutedIntent intent, String modelUser,
                                             String userText, long userId, long sessionId, long deadlineNanos,
                                             TrialProgress progress, ObsTraceScope trace, Long childParent,
                                             boolean parallelWorker, boolean isolateChild, Thread submitter,
                                             String modelTextOverride, Map<String, Object> extraSpanAttrs,
                                             boolean leafChoice, boolean requireConclusion, boolean reworkVisit) {
        MemberConclusionCapture capture = requireConclusion ? MemberConclusionCaptureHolder.begin() : null;
        try {
            ChildOutcome outcome = runOneChild(parent, intent, modelUser, userText, userId, sessionId, deadlineNanos,
                    progress, trace, childParent, parallelWorker, isolateChild, submitter, modelTextOverride,
                    extraSpanAttrs, leafChoice, false, false, reworkVisit, requireConclusion);
            if (capture != null) {
                MemberConclusion line = capture.take();
                if (line != null && outcome != null && outcome.turn() != null) {
                    outcome.turn().setMemberConclusion(line.text());
                }
            }
            return outcome;
        } finally {
            if (capture != null) {
                MemberConclusionCaptureHolder.end();
            }
        }
    }

    /**
     * 同 {@link #runOneChild(AgentDef, RoutedIntent, String, String, long, long, long, TrialProgress,
     * ObsTraceScope, Long, boolean, boolean, Thread, String, Map, boolean, boolean)}；
     * 额外决定本子是否安装闸门结论工具、是否按回修访次强制切一条机械短标题。
     *
     * <p>只有串行计划里的检查角色传 {@code gateResult=true}；只有交回补课 / 复检传
     * {@code reworkVisit=true}。两者默认 false，单 Agent、并行、工作流与嵌套内层行为不变。
     *
     * @param gateResult  true 表示安装 {@code agenthub_gate_result} 并追平台说明
     * @param reworkVisit true 表示同一位成员第二次上场：强制推一条短路由帧，供直播 / 回放切访次
     * @param memberConclusion true 表示安装成员结论工具（设计 / 实现 / 点评 / 说明）；缺结论时先不把卡片收成完成
     */
    public ChildOutcome runOneChild(AgentDef parent, RoutedIntent intent, String modelUser, String userText,
                                    long userId, long sessionId, long deadlineNanos, TrialProgress progress,
                                    ObsTraceScope trace, Long childParent, boolean parallelWorker,
                                    boolean isolateChild, Thread submitter, String modelTextOverride,
                                    Map<String, Object> extraSpanAttrs, boolean leafChoice,
                                    boolean waitingChoice, boolean gateResult, boolean reworkVisit,
                                    boolean memberConclusion) {
        if (trace != null && parallelWorker) {
            // 并行子线程各自 bind trace，并拿到独立 stack（ThreadLocal.withInitial）
            ObsTraceHolder.bind(trace);
            trace.stack();
        }
        Long agentSpan = null;
        // 共享草稿区：本子用同一个 route_key 作为写入归属（并行时谁先写谁占位）
        ScratchContext.bindOwner(RoutedIntent.scratchOwner(intent));
        /*
         * 参与者身份与已包装的出口必须活到 catch：失败 / 中止也要给这条 begin 收口。
         *
         * <p>身份在进入 try 之前就算好：墙钟超时可能在「推完本步路由行、还没开始跑」之间触发，
         * 若那时 self 仍是 null，catch 里收不了口，页面就会留下一张只有头像和名称、一直转的空白卡。
         */
        Candidate hit = intent.candidate();
        ParticipantView self = hit == null ? null : NestedAttribution.participantOf(intent, hit);
        TrialProgress childProgress = null;
        try {
            // 本轮入口预处理素材（识图 / 抽字 / 转写）。没有预处理的轮次为空串，下面各处的行为与原来逐字一致
            String material = EntryMaterialHolder.current();
            // 多意图：仅 sub_query；单意图：可保留父历史前缀。span 展示一律只用 sub_query
            // 素材单独传进去：sub_query 常是判路由写的一句概述，不能让票面跟着被替换掉
            // 方案会话（parent 为空）里允许继承父历史的成员只拿摘要和最近一两轮，不再带整段前文
            String inheritHistory = modelUser;
            if (parent == null && !isolateChild && (modelTextOverride == null || modelTextOverride.isBlank())) {
                inheritHistory = SchemeHistoryTexts.forInheritMember(modelUser);
            }
            ChildSubQueryInput.Result childInput = modelTextOverride != null
                    ? new ChildSubQueryInput.Result(
                            ChildSubQueryInput.matchText(modelTextOverride, material), intent.subQuery(), false)
                    : ChildSubQueryInput.resolve(inheritHistory, userText, intent.subQuery(), isolateChild, material);
            // 串行交接已经把「子问 + 前置结论」拼进 modelTextOverride。
            // 方案 / 工作流目标不走 ReAct 的 modelText，必须把这份文本当成它们的用户问题，否则下一位方案仍只看见原问。
            // 多意图 / 一条消息多问时（isolateChild=true）每个目标只吃自己的子问：
            // 把整条消息交给方案或工作流，会让它们把别的问题也一并处理（等于第二问串味）。
            String handedUser = modelTextOverride != null && !modelTextOverride.isBlank()
                    ? modelTextOverride
                    : (isolateChild ? childInput.modelText() : userText);
            String handedModel = modelTextOverride != null && !modelTextOverride.isBlank()
                    ? modelTextOverride
                    : (isolateChild ? childInput.modelText() : inheritHistory);
            // 每一位参与者**开跑就先出块**：先推 begin（先于本步任何思考 / 工具），
            // 后续增量再带归属标记；不再在每个增量前重推同一句「路由到」。
            String childRouteLine = intent.routeLine() != null ? intent.routeLine()
                    : RouterTexts.routeSummary(hit, intent.reason());
            /*
             * 身份必须在开跑前算好：没装配进度出口（工作流节点 / 窄测）时也要用它给产物署名，
             * 不能等到「有 progress 才认人」。同一套 id 同时用于直播 begin、落库与回放。
             */
            ParticipantView selfView = self;
            TrialProgress childProgressView = progress;
            if (progress != null) {
                if (hit.isMaTarget()) {
                    /*
                     * 方案目标：外层静音只挡本层 token，内层方案的子结论与「方案结论」必须能写出去，
                     * 所以绑在 conclusionChannel 上；begin 在进入内层之前推出，方案块因此立刻出现。
                     */
                    TrialProgress schemeBase = progress.conclusionChannel();
                    childProgressView = schemeBase == null ? null
                            : NestedAttribution.participantBound(schemeBase, selfView, childRouteLine, waitingChoice);
                    // 路由行只推一次，并且从本方案自己的包装器出去：
                    // 外层若再包着别的方案，不会把这条改挂回去。
                    TrialProgress routeOutlet = childProgressView != null ? childProgressView : progress;
                    routeOutlet.route(childRouteLine);
                } else {
                    childProgressView = NestedAttribution.participantBound(progress, selfView, childRouteLine, waitingChoice);
                    if ((parallelWorker || MaNestedContext.inside()) && childProgressView != null) {
                        // 并行 / 嵌套：路由从子包装器出去，归属就是这位子专家
                        childProgressView.route(childRouteLine);
                    }
                }
            }
            // 补课 / 复检：同一参与者第二次上场，强制推一条机械短标题，直播与回放都据此切访次
            if (reworkVisit && childProgressView != null && !hit.delegatedTarget()) {
                childProgressView.route(childRouteLine);
            }
            childProgress = childProgressView;
            /*
             * 墙钟检查放在 begin 之后：到点也必须先把已开的卡收口（catch 走 aborted + 原因），
             * 不能在「路由行已出、卡片已建」之后直接中断，留下空白上场卡。
             */
            RouterClock.assertBefore(deadlineNanos);
            // 每子显式带 childParent（判路由 LLM）；并行发 N.1/N.2；禁写成根/null、禁靠共享 ThreadLocal
            agentSpan = trace == null ? null
                    : trace.open(SpanType.AGENT, hit.agent().getName(), hit.agent().getId(), childParent,
                    childInput.displaySubQuery(), parallelWorker);
            if (trace != null) {
                trace.bindParent(agentSpan);
            }
            // 子 Agent 复用父会话的记忆策略；记忆段在装配时进链（工具目录之前）。
            // P&E 子不在这里装配 ReAct：规划与各步装配由 PlanTrialExecutor 完成（子自身 auto/模型，A7 不继承父）。
            TrialTurn turn;
            List<String> notices;
            // 目标方案内部的下一层跳：只有 MA 目标会填，其它分支保持空表
            List<NestedRoute> nested = List.of();
            // 方案自己的分流判定推理：随段一起落库，刷新后方案块的思考框仍在
            String schemeReasoning = null;
            // 目标方案自己的汇总结论（「方案结论：X」标记 + 汇总推理）：不带上就会「结束时汇总那条消失」
            String schemeConclusion = null;
            String schemeConclusionReasoning = null;
            // 工作流目标的执行卡片终态：随本子返回给上层落库（实时帧不依赖它）
            WorkflowRunView workflowView = null;
            if (hit.isMaTarget()) {
                // 刀5：目标是另一套编排方案 → 委托回模板执行器，在<b>同一条会话</b>里再跑一层编排。
                // 不写提示词侧的记忆段：目标方案自己的子 Agent 各自按既有纪律召回。
                /*
                 * childProgress 已在外层绑好「方案」身份（begin + 归属）：方案自己的分流判定推理
                 * 会挂到它这块上，内层子专家再各自 begin 自己的块。
                 */
                MaTargetRunner.MaTargetResult result = maTargets.run(intent, hit.maTarget(), handedUser, handedModel,
                        userId, sessionId, deadlineNanos, childProgress);
                turn = result.turn();
                notices = result.notices() == null ? List.of() : new ArrayList<>(result.notices());
                nested = result.children();
                schemeReasoning = result.reasoning();
                schemeConclusion = result.conclusionName();
                schemeConclusionReasoning = result.conclusionReasoning();
            } else if (hit.isWorkflowTarget()) {
                // 刀5B：目标是已发布工作流 → 交给工作流域的现网运行入口，引擎不并进对话栈。
                // 记忆段同样不写：工作流各节点的 Agent 节点自己按既有纪律召回。
                if (workflowTargets == null) {
                    // 只有在窄测里才会出现「未装配工作流委托」：明确失败，不伪装成空回答
                    throw new TrialFailure("当前实例未装配工作流运行入口，无法运行该工作流线路");
                }
                WorkflowTargetRunner.WorkflowTargetResult result = workflowTargets.run(intent,
                        hit.workflowTarget(), handedUser, userId, sessionId, deadlineNanos, childProgress);
                turn = result.turn();
                notices = result.notices() == null ? List.of() : new ArrayList<>(result.notices());
                // 卡片终态随本子返回：落库后刷新仍能重建时间轴，而不是只剩一段正文
                workflowView = result.view();
            } else if (AgentRunMode.PLAN_AND_EXECUTE.name().equals(hit.agent().getRunMode())) {
                PlanChildResult planned = runPlanChild(parent, hit, intent, childInput, userId, sessionId,
                        deadlineNanos, childProgress);
                turn = planned.turn();
                notices = planned.notices();
            } else {
                // 记忆段在装配时进链（工具目录之前）；召回用「子问 + 素材」，失败自动回落 MySQL。
                // 只喂子问会漏掉票面里的关键词：判路由常把「这张发票什么时候到期」写成「确认用户诉求」，
                // 拿概述去召回想不起「差旅报销」这类偏好。这里只改匹配用的文本，不改抽取与落库口径。
                String matchText = ChildSubQueryInput.matchText(childInput.displaySubQuery(), material);
                TrialMemoryCoordinator.Augmented recalled = memory.recallDurable(
                        memorySession(rootId(parent), userId, sessionId), matchText);
                /*
                 * 只有真正允许出选项块时才走四参重载：多意图 / 串行交接 / 嵌套内层保持原三参调用，
                 * 提示词与既有行为逐字一致（也让既有单测的装配桩继续命中，不必为这条开关改测）。
                 * 第二个入参同时是 Skill 触发词的匹配文本（TrialPromptFactory.skillsOf），
                 * 因此这里传「子问 + 素材」：票面里命中的触发词才能硬注入对应 Skill。
                 */
                TrialPlan plan = leafChoice
                        ? loader.loadReact(hit.agent(), matchText, recalled.memoryBlock(), true)
                        : loader.loadReact(hit.agent(), matchText, recalled.memoryBlock());
                // 闸门结论工具与选项工具相互独立：检查可以只给结论不出选项，也可以先问用户
                if (gateResult) {
                    plan.setGateResultEnabled(true);
                }
                if (memberConclusion) {
                    // 只给这位非闸门成员装结论工具；单 Agent 的 loadReact 不会走到这个标志
                    plan.setMemberConclusionEnabled(true);
                }
                plan.setToolArgsFacts(recalled.injectedFacts());
                memory.publishInjection(plan);
                long remainingMs = Math.max(1000L, (deadlineNanos - System.nanoTime()) / 1_000_000L);
                loader.tightenTimeout(plan, Math.min(plan.getLimits().timeoutMs(), remainingMs));
                turn = react.execute(plan, childInput.modelText(), userId, sessionId, childProgress);
                notices = plan.getNotices();
            }
            RouterClock.assertBefore(deadlineNanos);
            // 产物在产生处定作者：本子写出的文件记在本参与者名下，内层专家已带身份的不覆盖。
            // 这样直播帧、轮次落库与刷新回放读的是同一个作者，文件不会先挂工作流卡再改挂。
            turn = stampFileOwners(turn, self);
            if (trace != null) {
                SpanClose agentOk = new SpanClose();
                agentOk.setStatus(ObsStatus.OK);
                agentOk.setInputText(childInput.displaySubQuery());
                agentOk.setOutputText("执行完成");
                // 真专家仍是「执行子 Agent」且不打种类；方案 / 工作流外壳另标，供追踪页改标签
                boolean schemeShell = hit.isMaTarget();
                boolean workflowShell = hit.isWorkflowTarget();
                agentOk.setAttrsJson(RouterObs.childAgentAttrs(hit.agent(),
                        RouterObs.shellBrief(schemeShell, workflowShell), childInput.fallback(),
                        RouterObs.withShellRole(extraSpanAttrs, schemeShell, workflowShell)));
                trace.close(agentSpan, agentOk);
            }
            /*
             * 工作流目标的正文载体是它自己的执行卡片（适配层按节点完成顺序增量推 answer），
             * 这里不再补一条 assistant：否则同一段文字会既进卡片、又进一条专家气泡，
             * 回放还会按「###」把它当成多人拼接稿切开。
             *
             * 其余目标：正文出口会在本子结束处把整段结论钉回该参与者；
             * 已经按增量流过正文的路径默认空操作，不会重影。
             * 必须走子包装器：直接打在外层 progress 上，出口补出的正文会被外层改挂成方案。
             * 方案目标的内部子结论和汇总结论由内层执行自己推，这里再推会把子正文复制进方案块。
             */
            if (!hit.isWorkflowTarget() && !(hit.isMaTarget() && !nested.isEmpty())) {
                deliverConclusion(childProgress != null ? childProgress : progress, childRouteLine, turn);
            }
            /*
             * 开过 begin 的参与者必须自己收口：成功路径统一推一条终态。
             * 工作流卡 / 方案外壳（子专家已各自收口）也在这里结束自己的块，页面不再等整轮收尾才停转。
             * 但串行方案里这位刚产出「可点询问」时不能收口：卡片要留在等待态，
             * 问句与选项嵌在同一张卡里；用户回复后续跑的那一次再统一收成完成态。
             */
            boolean awaitingUser = leafChoice && capturedChoice() != null;
            /*
             * 非闸门成员还没交出结论字段：先不要收成完成。外层会挂缺结论停等。
             * 已经问了用户的，沿用原来的「留在等待态」。
             */
            boolean missingConclusion = memberConclusion && !awaitingUser && ClosingSentence.current().isBlank();
            if (!awaitingUser && !missingConclusion) {
                closeParticipant(childProgress != null ? childProgress : progress, self,
                        TrialProgress.PARTICIPANT_DONE, "");
            }
            // 工作流目标：卡片终态随结果交给上层落库；其它分支 workflowView 保持 null
            // 成功结算：只记本线路，整次运行收尾时统一定义上交范围
            WorkspaceRunJournal.success(WorkspaceScopeContext.current());
            if (workflowView != null) {
                return ChildOutcome.okWorkflow(intent, notices, turn, workflowView).withParticipant(self);
            }
            // 目标方案真汇总过：结论名与汇总推理一起交出去，落库后回放才画得出汇总那条
            if (schemeConclusion != null) {
                return ChildOutcome.okScheme(intent, notices, turn, nested, schemeReasoning,
                        schemeConclusion, schemeConclusionReasoning).withParticipant(self);
            }
            return ChildOutcome.ok(intent, notices, turn, nested, schemeReasoning).withParticipant(self);
        } catch (MaPauseSignal pause) {
            /*
             * 停等不是失败：目标方案在自己的串行链里停住了。
             * 这里既不写失败帧、也不把卡片收成 FAILED——那张卡要停在「正在等用户回复」，
             * 由入口落等待态、用户回复后从同一位继续。span 按正常暂停收尾，追踪页不出现假错误。
             */
            if (trace != null && agentSpan != null) {
                SpanClose paused = new SpanClose();
                paused.setStatus(ObsStatus.OK);
                paused.setOutputText("等待用户回复");
                trace.close(agentSpan, paused);
            }
            throw pause;
        } catch (RuntimeException ex) {
            // 子 Agent 失败：完整堆栈由成员执行起源打一次；这里只留一行摘要，并行时被压成失败段
            WorkspaceScope failedScope = WorkspaceScopeContext.current();
            if (TrialFailure.isTimeout(ex) || TrialFailure.isCancelled(ex)) {
                // 超时 / 取消：整次运行不上交，临时目录里的完整文件也不动
                WorkspaceRunJournal.abort(failedScope);
            } else {
                WorkspaceRunJournal.failure(failedScope);
            }
            log.warn("子 Agent 执行失败 agentId={} parallel={} type={} cause={}",
                    rootId(parent), parallelWorker, ex.getClass().getSimpleName(), CauseDigest.of(ex));
            if (trace != null && agentSpan != null) {
                SpanClose agentErr = new SpanClose();
                agentErr.setStatus(ObsStatus.ERROR);
                agentErr.setErrorSummary(ex.getMessage());
                agentErr.setOutputText(ex.getMessage());
                // 失败外壳同样带种类，避免出错的工作流仍被标成 Agent；真专家文案保持「子 Agent 失败」。
                // hit 在 try 内声明，这里用入参再取一次，失败发生在取候选之前时不加种类。
                Candidate failedHit = intent == null ? null : intent.candidate();
                boolean schemeShell = failedHit != null && failedHit.isMaTarget();
                boolean workflowShell = failedHit != null && failedHit.isWorkflowTarget();
                String failBrief = workflowShell ? "工作流失败" : (schemeShell ? "方案失败" : "子 Agent 失败");
                String errAttrs = ObsAttrs.withCause(ObsAttrs.withBrief(null, failBrief), CauseDigest.of(ex));
                Map<String, Object> role = RouterObs.shellRoleFields(schemeShell, workflowShell);
                if (!role.isEmpty()) {
                    errAttrs = ObsAttrs.withFields(errAttrs, role);
                }
                agentErr.setAttrsJson(errAttrs);
                trace.close(agentSpan, agentErr);
            }
            // 并行时单子失败不抛出，写成失败段；单子路径保持抛出（与现网一致）
            String failText = TrialFailure.userText(ex, "子 Agent 执行失败");
            /*
             * 失败 / 中止也要收口：没有这一帧，前端只能等整轮结束才把这张卡从「进行中」放下来，
             * 中途一直是转圈的空壳。状态区分「自身错误」与「被外部打断」。
             */
            /*
             * 只有用户中断才算 aborted；流式空闲 / 墙钟超时是有原因的失败，
             * 卡片必须收成 failed，才能与计划 FAILED、输入框可发下一条同源。
             */
            String failState = Thread.currentThread().isInterrupted() || TrialFailure.isCancelled(ex)
                    ? TrialProgress.PARTICIPANT_ABORTED : TrialProgress.PARTICIPANT_FAILED;
            closeParticipant(childProgress != null ? childProgress : progress, self, failState, failText);
            /*
             * 时限失败不走「并行单子失败继续」：串行已停链，并行也必须停。
             * 已写出的正文与文件已经随 closeParticipant / 快照留下，这里只上抛。
             */
            if (TrialFailure.isTimeout(ex) || TrialFailure.isCancelled(ex)) {
                throw ex;
            }
            if (parallelWorker) {
                // 失败段正文会进终答拼接：边界处清洗，避免路径/端口/异常码被复述给用户
                return ChildOutcome.failed(intent, failText).withParticipant(self);
            }
            throw ex;
        } finally {
            if (trace != null) {
                trace.bindParent(null);
                // 仅池线程需清理；CallerRuns 内联执行时清理会误伤父请求线程的 trace 绑定
                if (parallelWorker && Thread.currentThread() != submitter) {
                    trace.clearThreadLocals();
                    ObsTraceHolder.clear();
                    PromptInjectionHolder.clear();
                }
            }
        }
    }

    /**
     * 跑一个 PLAN_AND_EXECUTE 子：规划 →（可选）冒泡待批 → 逐步执行 → 子内汇总。
     *
     * <p>复用 {@link PlanTrialExecutor} 的单 Agent 实现，不另造平行执行器：
     * 模型/工具/技能装配、逐步串行、单步重试、计费埋点全部同一套；
     * 这里只负责「子模式派发」与「批准冒泡」两件事。
     *
     * <p>批准冒泡（子 require_plan_confirm=true）：
     * <ol>
     *   <li>先抢「批准槽」——同一根会话同时仅 1 个待批子，抢不到就等（不开始规划）；</li>
     *   <li>规划完成后登记待批并推 {@code ma_child_plan_pending}，子线程阻塞等决定；</li>
     *   <li>批准 → 续跑并汇总；拒绝/超时/根取消 → 该子失败占位，其它子继续。</li>
     * </ol>
     *
     * @param parent        编排根（用于日志与记忆会话归属）
     * @param hit           命中的候选（路由行 + 子 Agent）
     * @param intent        子意图（sub_query / route_key）
     * @param childInput    已解析的子输入（隔离 vs 继承父历史）
     * @param deadlineNanos 父墙钟截止
     * @param progress      子增量出口（已按 lane 包装）
     * @return 子终答与装配说明
     * @throws TrialFailure 规划失败、批准超时 / 被取消 / 未获批准、或执行失败
     */
    private PlanChildResult runPlanChild(AgentDef parent, Candidate hit, RoutedIntent intent,
                                         ChildSubQueryInput.Result childInput, long userId, long sessionId,
                                         long deadlineNanos, TrialProgress progress) {
        AgentDef child = hit.agent();
        AgentRuntimeConfig childRuntime = AgentRuntimeConfig.parse(child.getRuntimeConfigJson(), child.getRunMode());
        // A7：是否需人工批准由子自身配置决定，不继承父编排根
        if (!childRuntime.requirePlanConfirmOn()) {
            PlanTrialExecutor.PlannedTurn planned = planRunner.plan(child, childInput.displaySubQuery(),
                    childInput.modelText(), userId, sessionId, progress);
            PendingPlan pending = pendingPlan(planned, sessionId, child.getId(), userId, childInput);
            // openRoot=false：复用调用方已挂的子 AGENT，PLAN 与各步成为串行兄弟，不出现假并行
            PlanTrialExecutor.ExecutedTurn executed = planRunner.execute(child, pending, progress, false);
            return new PlanChildResult(executed.turn(), noticesOf(planned));
        }
        String routeKey = RoutedIntent.routeKeyOf(intent);
        long waitMs = Math.max(0L, (deadlineNanos - System.nanoTime()) / 1_000_000L);
        // 单批准槽：先占槽再规划；占不到说明已有别的子待批，本子排队不启动
        if (!childApprovals.claimSlot(sessionId, waitMs)) {
            throw new TrialFailure("等待子计划批准槽超时：同一时刻仅允许 1 个子计划待批准");
        }
        CompletableFuture<Boolean> decision = new CompletableFuture<>();
        try {
            PlanTrialExecutor.PlannedTurn planned = planRunner.plan(child, childInput.displaySubQuery(),
                    childInput.modelText(), userId, sessionId, progress);
            PendingPlan pending = pendingPlan(planned, sessionId, child.getId(), userId, childInput);
            ChildPlanPendingView view = new ChildPlanPendingView(routeKey, child.getId(), RouterTexts.childLabel(child),
                    planned.planId(), PlanState.PENDING.name(), planned.steps(),
                    ChildPlanPendingView.RUN_STATE_PAUSED);
            childApprovals.publish(new ChildPlanApprovalRegistry.PendingChildPlan(sessionId, routeKey,
                    child.getId(), RouterTexts.childLabel(child), pending, decision, LocalDateTime.now()));
            if (progress != null) {
                progress.childPlanPending(view);
            }
            if (!awaitChildDecision(decision, deadlineNanos)) {
                throw new TrialFailure("计划未获批准：该子已跳过");
            }
            PlanTrialExecutor.ExecutedTurn executed = planRunner.execute(child, pending, progress, false);
            log.info("子计划执行完成 parentId={} childId={} routeKey={} sessionId={}",
                    rootId(parent), child.getId(), routeKey, sessionId);
            return new PlanChildResult(executed.turn(), noticesOf(planned));
        } finally {
            // 无论成功/失败/超时都清登记与槽：否则后续需确认的 P&E 子会一直排在队里
            childApprovals.clear(sessionId, routeKey);
            childApprovals.releaseSlot(sessionId);
        }
    }

    /**
     * 等客户端批准 / 拒绝。分段等待是为了让父墙钟与根取消能及时收口。
     *
     * @param decision      批准(true)/拒绝(false) 的完成信号
     * @param deadlineNanos 父墙钟截止
     * @return true＝批准；false＝拒绝或被取消
     * @throws TrialFailure 超时或被中断
     */
    private boolean awaitChildDecision(CompletableFuture<Boolean> decision, long deadlineNanos) {
        while (true) {
            long remainMs = (deadlineNanos - System.nanoTime()) / 1_000_000L;
            if (remainMs <= 0) {
                throw new TrialFailure("等待子计划批准超时（未在墙钟内批准）", LimitHitReasons.TIMEOUT);
            }
            try {
                return Boolean.TRUE.equals(decision.get(Math.min(remainMs, 1000L), TimeUnit.MILLISECONDS));
            } catch (TimeoutException ex) {
                // 继续等：只是一段观察窗口到期，不代表批准失败
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new TrialFailure("等待子计划批准被中断");
            } catch (ExecutionException | CancellationException ex) {
                return false;
            }
        }
    }

    /** 规划结果 → 可续跑的计划登记项（沿用单 Agent 同一份上下文，禁止重拼记忆）。 */
    private static PendingPlan pendingPlan(PlanTrialExecutor.PlannedTurn planned, long sessionId, Long childAgentId,
                                           long userId, ChildSubQueryInput.Result childInput) {
        return new PendingPlan(planned.planId(), sessionId, childAgentId, userId,
                childInput.displaySubQuery(), childInput.modelText(), planned.steps(), LocalDateTime.now());
    }

    /**
     * @param planned 规划结果
     * @return 装配说明（计划为空或没有说明时为空列表）
     */
    private static List<String> noticesOf(PlanTrialExecutor.PlannedTurn planned) {
        List<String> notices = planned.plan() == null ? null : planned.plan().getNotices();
        return notices == null ? List.of() : new ArrayList<>(notices);
    }

    /**
     * 子 Agent 的记忆会话归属：与父同一个 sessionId，记忆策略由父会话决定。
     *
     * @param agentId   编排根 id
     * @param userId    平台用户
     * @param sessionId 试跑会话
     * @return 记忆会话
     */
    private static RunSession memorySession(Long agentId, long userId, long sessionId) {
        RunSession session = new RunSession();
        session.setId(sessionId);
        session.setAgentId(agentId);
        session.setUserId(userId);
        return session;
    }

    /**
     * 编排根主键：方案试跑没有 Agent 根，返回 null；旧 Agent 试跑返回 Agent 主键。
     *
     * @param parent 旧 Agent 试跑的 ROUTER；可为 null
     * @return Agent 主键或 null
     */
    static Long rootId(AgentDef parent) {
        return parent == null ? null : parent.getId();
    }

    /**
     * 参与者结束后交出成文结论。
     *
     * <p>流式路径的默认实现是空操作（正文已经按 token 出去了）。
     * 静音包装器覆写后会先钉路由行再推整段；**空正文也会调用**——
     * 出口据此给「一个字都没产出」的参与者补一句终态说明，卡片才不会一直转圈。
     *
     * @param progress  本子拿到的进度出口（可能是静音包装）
     * @param routeLine 本子路由行
     * @param turn      本子终答；空正文也照样交出（由出口决定补什么）
     */
    private static void deliverConclusion(TrialProgress progress, String routeLine, TrialTurn turn) {
        if (progress == null) {
            return;
        }
        String text = turn == null ? "" : turn.getAssistantText();
        progress.deliverParticipantConclusion(routeLine, text == null ? "" : text.trim());
    }

    /**
     * 给参与者推一条终态：done / failed / aborted。
     *
     * <p>出口缺失（窄测 / 工作流节点内）时什么都不做；出口抛异常不得影响本子结果，
     * 状态帧是展示旁路，失败了只记 debug。
     *
     * @param progress 本子出口；可空
     * @param self     本子身份；可空
     * @param state    {@link TrialProgress#PARTICIPANT_DONE} 等
     * @param note     终态说明；可空
     */
    private static void closeParticipant(TrialProgress progress, ParticipantView self, String state, String note) {
        if (progress == null || self == null) {
            return;
        }
        try {
            progress.endParticipant(self, state, note);
        } catch (RuntimeException ex) {
            log.debug("参与者终态未写出 participantId={} state={} type={}",
                    self.id(), state, ex.getClass().getSimpleName());
        }
    }

    /**
     * 给本子写出的产物署名（直播帧在包装器里已带，这里补轮次落库用的那一份）。
     *
     * <p>只补空身份：内层专家先署名的文件，外层方案不能再改写成自己；
     * 历史 / 工具标记产生的无主文件按本子身份补齐，回放时才能挂回正确的卡。
     *
     * @param turn  本子结果；可空
     * @param owner 本子参与者身份；可空
     * @return 同一个 turn（便于链式调用）
     */
    private static TrialTurn stampFileOwners(TrialTurn turn, ParticipantView owner) {
        if (turn == null || owner == null) {
            return turn;
        }
        List<GeneratedFile> files = turn.getFiles();
        if (files == null || files.isEmpty()) {
            return turn;
        }
        List<GeneratedFile> stamped = new ArrayList<>(files.size());
        boolean changed = false;
        for (GeneratedFile file : files) {
            if (file == null) {
                continue;
            }
            GeneratedFile next = file.withOwner(owner.id(), owner.name());
            // withOwner 在已有身份时返回自身：按引用判断是否真的补过，避免无谓 setFiles
            changed = changed || next != file;
            stamped.add(next);
        }
        if (changed) {
            turn.setFiles(stamped);
        }
        return turn;
    }

    /**
     * P&E 子执行结果。
     *
     * @param turn    子终答与 token
     * @param notices 子装配说明（源不可用 / 技能截断等）
     */
    private record PlanChildResult(TrialTurn turn, List<String> notices) {
    }
}
