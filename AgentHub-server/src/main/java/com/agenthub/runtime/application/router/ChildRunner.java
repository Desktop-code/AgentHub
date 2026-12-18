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
import com.agenthub.runtime.application.workspace.WorkspaceActiveRunRegistry;
import com.agenthub.runtime.application.workspace.WorkspaceRunJournal;
import com.agenthub.runtime.application.workspace.WorkspaceSeedService;
import com.agenthub.runtime.domain.model.AgentChoice;
import com.agenthub.runtime.domain.model.ChildPlanPendingView;
import com.agenthub.runtime.domain.model.ChoiceCapture;
import com.agenthub.runtime.domain.model.GateResultCapture;
import com.agenthub.runtime.domain.model.MaGateResult;
import com.agenthub.runtime.domain.model.MemberConclusion;
import com.agenthub.runtime.domain.model.MemberConclusionCapture;
import com.agenthub.runtime.domain.model.MaMainNote;
import com.agenthub.runtime.domain.model.MaMainVerdict;
import com.agenthub.runtime.domain.model.MaPauseMember;
import com.agenthub.runtime.domain.model.MaPauseSnapshot;
import com.agenthub.runtime.domain.model.GeneratedFile;
import com.agenthub.runtime.domain.model.MaPlanGate;
import com.agenthub.runtime.domain.model.MaPlanMember;
import com.agenthub.runtime.domain.model.MaRunSpec;
import com.agenthub.runtime.domain.model.ParticipantView;
import com.agenthub.runtime.domain.model.PendingPlan;
import com.agenthub.runtime.domain.model.PlanState;
import com.agenthub.runtime.domain.model.PlanView;
import com.agenthub.runtime.domain.model.RunSession;
import com.agenthub.runtime.domain.model.ScratchBoard;
import com.agenthub.runtime.domain.model.StepView;
import com.agenthub.runtime.domain.model.TrialPlan;
import com.agenthub.runtime.domain.model.TrialTurn;
import com.agenthub.runtime.domain.model.WorkflowRunView;
import com.agenthub.runtime.domain.service.CauseDigest;
import com.agenthub.runtime.domain.service.ClosingSentence;
import com.agenthub.runtime.domain.service.ChildSubQueryInput;
import com.agenthub.runtime.domain.service.ChoiceCaptureHolder;
import com.agenthub.runtime.domain.service.EntryMaterialHolder;
import com.agenthub.runtime.domain.service.FixedSequenceContext;
import com.agenthub.runtime.domain.service.GateResultCaptureHolder;
import com.agenthub.runtime.domain.service.GateVerdictText;
import com.agenthub.runtime.domain.service.MemberConclusionCaptureHolder;
import com.agenthub.runtime.domain.service.limit.LimitHitReasons;
import com.agenthub.runtime.domain.service.PromptInjectionHolder;
import com.agenthub.runtime.domain.service.ScratchContext;
import com.agenthub.runtime.domain.service.SoleChainHolder;
import com.agenthub.runtime.domain.service.TrialFailure;
import com.agenthub.runtime.domain.service.TrialProgress;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceScope;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceScopeContext;
import com.agenthub.runtime.infra.agentscope.ReActTrialExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * 子 Agent 执行：并行扇出 / 串行推进 / P&E 子计划与批准冒泡。所属域：runtime。
 *
 * <p>为什么独立成类：这套逻辑是「跑子」的唯一实现，六套编排模板都只是决定「跑谁、按什么顺序」。
 * 从模板执行器里拆出来后，模板分支与子执行互不干扰，线程与取消规则集中一处。
 * <p>单个子执行（含 P&E 批准）在 {@link ChildExecutor}，本类只保留同签名公开转发。
 *
 * <p><b>不可动的契约</b>（动则易出线上问题）：
 * <ul>
 *   <li>根层并行线程来自注入的 {@code routerTaskExecutor}（有界队列 + CallerRuns）；
 *       嵌套层沿用 {@link #runChildrenInline} 的口径开本轮专属小池，退出即关，不碰容器池；</li>
 *   <li>池满 CallerRuns 时子任务内联跑在请求线程：只有「当前线程 ≠ 提交线程」才清理 ThreadLocal，
 *       否则会把父请求的 trace 绑定一并抹掉；</li>
 *   <li>共享草稿板必须由提交线程用 {@code ScratchContext.callAs} 带进 worker，ThreadLocal 不跨线程继承；</li>
 *   <li>取消顺序：先 cancel 未完成 Future，再按失败段收束；池本身归容器所有。</li>
 * </ul>
 *
 * <p>构造方式：由 {@code RouterTrialExecutor} 在自身构造器内 new（非 Spring Bean），
 * 保持模板执行器的构造器签名不变。
 */
public class ChildRunner {

    private static final Logger log = LoggerFactory.getLogger(ChildRunner.class);

    /** REACT 子执行；主及时纠错与子执行共用这一份 */
    private final ReActTrialExecutor react;

    /** 单个子执行与 P&E 批准；公开 {@code runOneChild} 转发到这里 */
    private final ChildExecutor executor;

    /** 并行子执行池；容器所有，禁止 shutdown */
    private final ThreadPoolTaskExecutor routerTaskExecutor;

    /**
     * 方案判路由 / 汇总模型解析（主及时纠错复用同一份方案模型）。
     * <p>窄测 / 旧装配可空；为空时主及时纠错直接跳过，交接与改前一致。
     */
    private final AnswerAggregator answers;

    /** 并行、内联与线路播种；公开 {@code runChildren} 转发到这里 */
    private final ChildParallelRunner parallel;

    /** 串行队列、闸门回修与主纠错；公开 {@code runFixedSequence} 转发到这里 */
    private final ChildSequenceRunner sequence;

    /** 本轮计划派工；公开 {@code runPlanSteps} 转发到这里 */
    private final ChildPlanScheduler plan;

    /**
     * 兼容构造：未装配工作流委托（大量窄测只验证 Agent / 方案链路）。
     *
     * @param loader             装配 REACT 子计划、收紧超时
     * @param react              REACT 子执行
     * @param memory             记忆召回与注入统计
     * @param planRunner         P&E 子规划与执行
     * @param childApprovals     单批准槽 + 待批登记
     * @param routerTaskExecutor 并行子执行池
     * @param maTargets          目标方案执行委托（刀5）
     */
    public ChildRunner(TrialBindingLoader loader, ReActTrialExecutor react, TrialMemoryCoordinator memory,
                       PlanTrialExecutor planRunner, ChildPlanApprovalRegistry childApprovals,
                       ThreadPoolTaskExecutor routerTaskExecutor, MaTargetRunner maTargets) {
        this(loader, react, memory, planRunner, childApprovals, routerTaskExecutor, maTargets, null);
    }

    /**
     * @param loader             装配 REACT 子计划、收紧超时
     * @param react              REACT 子执行
     * @param memory             记忆召回与注入统计
     * @param planRunner         P&E 子规划与执行
     * @param childApprovals     单批准槽 + 待批登记
     * @param routerTaskExecutor 并行子执行池
     * @param maTargets          目标方案执行委托（刀5）
     * @param workflowTargets    目标工作流执行委托（刀5B）；可空，为空时该候选按「已跳过」处理
     */
    public ChildRunner(TrialBindingLoader loader, ReActTrialExecutor react, TrialMemoryCoordinator memory,
                       PlanTrialExecutor planRunner, ChildPlanApprovalRegistry childApprovals,
                       ThreadPoolTaskExecutor routerTaskExecutor, MaTargetRunner maTargets,
                       WorkflowTargetRunner workflowTargets) {
        this(loader, react, memory, planRunner, childApprovals, routerTaskExecutor, maTargets,
                workflowTargets, null);
    }

    /**
     * 完整装配：额外带上方案模型解析，供「主及时纠错」复用方案主已有模型。
     *
     * @param loader             装配 REACT 子计划、收紧超时
     * @param react              REACT 子执行
     * @param memory             记忆召回与注入统计
     * @param planRunner         P&E 子规划与执行
     * @param childApprovals     单批准槽 + 待批登记
     * @param routerTaskExecutor 并行子执行池
     * @param maTargets          目标方案执行委托（刀5）
     * @param workflowTargets    目标工作流执行委托（刀5B）；可空
     * @param answers            方案判路由 / 汇总模型解析；可空（为空时主及时纠错跳过）
     */
    public ChildRunner(TrialBindingLoader loader, ReActTrialExecutor react, TrialMemoryCoordinator memory,
                       PlanTrialExecutor planRunner, ChildPlanApprovalRegistry childApprovals,
                       ThreadPoolTaskExecutor routerTaskExecutor, MaTargetRunner maTargets,
                       WorkflowTargetRunner workflowTargets, AnswerAggregator answers) {
        this(loader, react, memory, planRunner, childApprovals, routerTaskExecutor, maTargets,
                workflowTargets, answers, null);
    }

    /**
     * 生产装配：额外带线路播种。不播种时并行线路沙箱里没有会话输入，成员会凭空找文件。
     *
     * @param loader             装配 REACT 子计划、收紧超时
     * @param react              REACT 子执行
     * @param memory             记忆召回与注入统计
     * @param planRunner         P&E 子规划与执行
     * @param childApprovals     单批准槽 + 待批登记
     * @param routerTaskExecutor 并行子执行池
     * @param maTargets          目标方案执行委托
     * @param workflowTargets    目标工作流执行委托；可空
     * @param answers            方案判路由 / 汇总模型解析；可空
     * @param workspaceSeed      线路播种；可空（窄测 / 旧装配不播种）
     */
    public ChildRunner(TrialBindingLoader loader, ReActTrialExecutor react, TrialMemoryCoordinator memory,
                       PlanTrialExecutor planRunner, ChildPlanApprovalRegistry childApprovals,
                       ThreadPoolTaskExecutor routerTaskExecutor, MaTargetRunner maTargets,
                       WorkflowTargetRunner workflowTargets, AnswerAggregator answers,
                       WorkspaceSeedService workspaceSeed) {
        this.react = react;
        this.routerTaskExecutor = routerTaskExecutor;
        this.answers = answers;
        // 同一批注入对象交给子执行，不另 new 一套模型执行器
        this.executor = new ChildExecutor(loader, react, memory, planRunner, childApprovals,
                maTargets, workflowTargets);
        this.parallel = new ChildParallelRunner(routerTaskExecutor, workspaceSeed, executor);
        this.sequence = new ChildSequenceRunner(executor, react, answers);
        this.plan = new ChildPlanScheduler(routerTaskExecutor, react, answers, executor, sequence, parallel);
    }


    /**
     * ≥2 并行；=1 与现网一致。失败子写入 outcome.error，不打断其它子。
     *
     * <p>线程来源：全局 {@code routerTaskExecutor}（有界队列 + CallerRuns），本方法<b>不</b>再新建或关闭线程池；
     * 池满时 CallerRuns 会把子任务退回当前请求线程执行，因此本方法在极端压力下仍可能串行完成。
     *
     * @param parent       编排根
     * @param intents      已排好序的参与者
     * @param modelUser    已注入记忆的用户侧文本
     * @param userText     用户原文
     * @param deadlineNanos 父墙钟截止
     * @param progress     可空
     * @param trace        可空
     * @param childParent  子 AGENT 的 parent_id（判路由 LLM，或无 LLM 时的 ROUTE）
     * @param isolateChild 多意图时 true：子仅吃 sub_query
     * @return 与 intents 同序的子结果
     */
    public List<ChildOutcome> runChildren(AgentDef parent, List<RoutedIntent> intents, String modelUser,
                                          String userText, long userId, long sessionId, long deadlineNanos,
                                          TrialProgress progress, ObsTraceScope trace, Long childParent,
                                          boolean isolateChild) {
        return parallel.runChildren(parent, intents, modelUser, userText, userId, sessionId, deadlineNanos, progress, trace, childParent, isolateChild);
    }

    /**
     * 同 {@link #runChildren(AgentDef, List, String, String, long, long, long, TrialProgress, ObsTraceScope,
     * Long, boolean)}；多一个「本轮是否允许该叶子输出可点选项块」。
     *
     * <p>为什么只有单意图才可能开：选项块会让用户停下来拍板，多意图并行时每个子都抛一组选项，
     * 用户无从选择；串行交接同样整链不开。该开关只影响系统提示里是否追一段平台锁定说明，
     * 不改变分派、顺序、静音与汇总口径。
     *
     * @param leafChoice true 表示调用方（工作台）允许本轮唯一叶子输出选项块
     * @return 与 intents 同序的子结果
     */
    public List<ChildOutcome> runChildren(AgentDef parent, List<RoutedIntent> intents, String modelUser,
                                          String userText, long userId, long sessionId, long deadlineNanos,
                                          TrialProgress progress, ObsTraceScope trace, Long childParent,
                                          boolean isolateChild, boolean leafChoice) {
        return parallel.runChildren(parent, intents, modelUser, userText, userId, sessionId, deadlineNanos, progress, trace, childParent, isolateChild, leafChoice);
    }

    /**
     * 同 {@link #runChildren(AgentDef, List, String, String, long, long, long, TrialProgress, ObsTraceScope,
     * Long, boolean, boolean)}；{@code requireConclusion} 决定是否为每个并行子安装成员结论工具。
     *
     * <p>本轮计划的并行波次用 true：每位正常成员都要交一句话结论，缺了由外层挂停等；
     * 其它并行模板保持 false，行为与改前一致。
     *
     * @param requireConclusion true 表示每个子安装结论工具并把结论写回 turn
     * @return 与 intents 同序的子结果
     */
    public List<ChildOutcome> runChildren(AgentDef parent, List<RoutedIntent> intents, String modelUser,
                                          String userText, long userId, long sessionId, long deadlineNanos,
                                          TrialProgress progress, ObsTraceScope trace, Long childParent,
                                          boolean isolateChild, boolean leafChoice, boolean requireConclusion) {
        return parallel.runChildren(parent, intents, modelUser, userText, userId, sessionId, deadlineNanos, progress, trace, childParent, isolateChild, leafChoice, requireConclusion);
    }











































    /**
     * 按方案主锁定的本轮计划执行 DAG：依赖已满足的普通 WORK 步骤并发派工，
     * 询问 / 闸门 / 委托目标作为串行屏障，一次只派一位；有依赖的普通步骤等前置收口后再派。
     *
     * <p>计划卡仍走同一 {@link SchemeRoundPlanTracker}：并行波次逐个推 STEP RUNNING，
     * 收口时原位改 DONE / FAILED，不把并行假排成 1→2→3。屏障步骤复用
     * {@link #runFixedSequenceInternal}，闸门打回、缺结论停等、主及时纠错口径不变。
     *
     * @param intents  已按计划选出的候选意图（key 与计划成员一致）
     * @param members  方案主写出的计划成员（顺序只是名单排列，执行先后看 dependsOn）
     * @param runtime  运行配置
     * @param pauseScope 停等边界；可空
     * @param leafChoice 本链是否允许停等
     * @param gatePolicy 闸门回修策略；可空
     * @param spec     方案执行来源；可空
     * @return 本轮全部成员结果，按发生顺序（执行先后的真实次序）回传；收口汇总另按计划名单顺序取
     */
    public List<ChildOutcome> runPlanSteps(AgentDef parent, String modelUser, String userText, long userId,
                                           long sessionId, long deadlineNanos, TrialProgress progress,
                                           ObsTraceScope trace, Long childParent, List<RoutedIntent> intents,
                                           List<MaPlanMember> members, AgentRuntimeConfig runtime,
                                           MaPauseScope pauseScope, boolean leafChoice,
                                           GateReworkPolicy gatePolicy, MaRunSpec spec) {
        return plan.runPlanSteps(parent, modelUser, userText, userId, sessionId, deadlineNanos, progress, trace, childParent, intents, members, runtime, pauseScope, leafChoice, gatePolicy, spec);
    }

    /**
     * 按方案主锁定的本轮计划执行 DAG（支持动态加人后的续跑种子）。
     *
     * <p>与不带种子的版本共用同一条派工链；种子只补三件事：哪些成员已交卷、他们的结果、
     * 以及补人后闸门必须等谁跑完。已交卷成员不会被重派，也不重写他们的正文 / 卡片。
     *
     * @param continuation 续跑种子；null 表示首次执行整份计划
     * @return 本轮全部成员结果（含种子里已完成的结果），按发生顺序回传
     */
    public List<ChildOutcome> runPlanSteps(AgentDef parent, String modelUser, String userText, long userId,
                                           long sessionId, long deadlineNanos, TrialProgress progress,
                                           ObsTraceScope trace, Long childParent, List<RoutedIntent> intents,
                                           List<MaPlanMember> members, AgentRuntimeConfig runtime,
                                           MaPauseScope pauseScope, boolean leafChoice,
                                           GateReworkPolicy gatePolicy, MaRunSpec spec,
                                           MaPlanContinuation continuation) {
        return plan.runPlanSteps(parent, modelUser, userText, userId, sessionId, deadlineNanos, progress, trace, childParent, intents, members, runtime, pauseScope, leafChoice, gatePolicy, spec, continuation);
    }

    /**
     * 串行：按 intents 顺序依次执行，前一步的终答摘要进下一步输入；单步失败默认继续后续步。
     * <p>固定串行与路由后串行共用本方法：两者的差别只是 intents 的来源
     * （候选 sort_order vs 判路由数组序）与 sub_query（整段原问 vs 判路由切分）。
     *
     * @param intents 已按执行顺序排好的参与者
     * @param runtime 运行配置（决定是否拼前置摘要、单子是否继承父历史）
     * @return 每步结果，顺序与 intents 一致；失败步 turn 为空
     */
    public List<ChildOutcome> runFixedSequence(AgentDef parent, String modelUser, String userText, long userId,
                                               long sessionId, long deadlineNanos, TrialProgress progress,
                                               ObsTraceScope trace, Long childParent, List<RoutedIntent> intents,
                                               AgentRuntimeConfig runtime) {
        return sequence.runFixedSequence(parent, modelUser, userText, userId, sessionId, deadlineNanos, progress, trace, childParent, intents, runtime);
    }

    /**
     * 串行执行（可停等）：固定串行与路由后串行共用。
     *
     * <p>停等只在 {@code pauseScope != null && leafChoice} 时发生：某一步的模型产出了
     * 可点询问（{@code agenthub_choice} / 后端整理），循环立刻抛出 {@link MaPauseSignal}，
     * 把「已完成成员、当前成员、剩余成员、问句选项、已写键」打包成可恢复状态交给入口落库。
     * 不在这里写库、也不在这里收口参与者：那位专家的卡片要保持在「等待」态，
     * 等用户回复后由续跑继续把它收成完成态。
     *
     * @param seedPrior             续跑时已完成成员的结论（拼进下一步输入）；首次为空
     * @param firstModelTextOverride 续跑第一位（刚被询问的那位）的模型输入；非空时不再按前置摘要重拼
     * @param leafChoice             本串行链是否允许成员输出可点询问
     * @return 每位成员的结果，顺序与 intents 一致
     */
    public List<ChildOutcome> runFixedSequence(AgentDef parent, String modelUser, String userText, long userId,
                                               long sessionId, long deadlineNanos, TrialProgress progress,
                                               ObsTraceScope trace, Long childParent, List<RoutedIntent> intents,
                                               AgentRuntimeConfig runtime, MaPauseScope pauseScope,
                                               List<FixedSequenceContext.PriorStep> seedPrior,
                                               String firstModelTextOverride, boolean leafChoice) {
        return sequence.runFixedSequence(parent, modelUser, userText, userId, sessionId, deadlineNanos, progress, trace, childParent, intents, runtime, pauseScope, seedPrior, firstModelTextOverride, leafChoice);
    }

    /**
     * 串行执行（带闸门回修）。固定串行 / 路由后串行共用；只有业务方案绑定了本轮计划且
     * {@code gatePolicy} 非空时才启用回修，其它入口传 null，行为与改前逐字一致。
     *
     * <p>闸门判定不靠方案主再调模型：{@code agenthub_gate_result} 的结构化结论由平台直接读，
     * 通过则继续名单，不通过则在同一 planId 把光标退回已上场的交付者，只补检查列出的缺口，
     * 再回闸门复检。打回有上限，到顶或检查要求问用户时走现有停等。
     *
     * @param gatePolicy 闸门回修策略；null 表示本链没有闸门（行为与旧版一致）
     * @return 每位成员的结果，按实际执行顺序（回修会让同一成员出现多次）
     */
    public List<ChildOutcome> runFixedSequence(AgentDef parent, String modelUser, String userText, long userId,
                                               long sessionId, long deadlineNanos, TrialProgress progress,
                                               ObsTraceScope trace, Long childParent, List<RoutedIntent> intents,
                                               AgentRuntimeConfig runtime, MaPauseScope pauseScope,
                                               List<FixedSequenceContext.PriorStep> seedPrior,
                                               String firstModelTextOverride, boolean leafChoice,
                                               GateReworkPolicy gatePolicy) {
        return sequence.runFixedSequence(parent, modelUser, userText, userId, sessionId, deadlineNanos, progress, trace, childParent, intents, runtime, pauseScope, seedPrior, firstModelTextOverride, leafChoice, gatePolicy);
    }

    /**
     * 串行执行（带闸门回修与主及时纠错）。方案来源非空时才可能做「交卷只判严重偏离」；
     * 开关关闭、旧方案未配置、没有方案模型或本链不允许停等时，判定器为空，行为与改前逐字一致。
     *
     * @param spec 方案执行来源；主及时纠错从这里读开关与方案模型；旧 Agent 路径传 null
     * @return 每位成员的结果，按实际执行顺序（回修 / 主纠错会让同一成员出现多次）
     */
    public List<ChildOutcome> runFixedSequence(AgentDef parent, String modelUser, String userText, long userId,
                                               long sessionId, long deadlineNanos, TrialProgress progress,
                                               ObsTraceScope trace, Long childParent, List<RoutedIntent> intents,
                                               AgentRuntimeConfig runtime, MaPauseScope pauseScope,
                                               List<FixedSequenceContext.PriorStep> seedPrior,
                                               String firstModelTextOverride, boolean leafChoice,
                                               GateReworkPolicy gatePolicy, MaRunSpec spec) {
        return sequence.runFixedSequence(parent, modelUser, userText, userId, sessionId, deadlineNanos, progress, trace, childParent, intents, runtime, pauseScope, seedPrior, firstModelTextOverride, leafChoice, gatePolicy, spec);
    }

    /**
     * 串行执行（续跑可带步骤元数据与「用户答复后放行一次」标记）。
     *
     * @param stepSources      与 intents 同序的停等成员快照；空则一律普通步
     * @param resumePassFirst  true 表示本队列第一位是用户答复后的续跑步，主纠错到顶可放行一次
     * @return 每位成员的结果，按实际执行顺序
     */
    public List<ChildOutcome> runFixedSequence(AgentDef parent, String modelUser, String userText, long userId,
                                               long sessionId, long deadlineNanos, TrialProgress progress,
                                               ObsTraceScope trace, Long childParent, List<RoutedIntent> intents,
                                               AgentRuntimeConfig runtime, MaPauseScope pauseScope,
                                               List<FixedSequenceContext.PriorStep> seedPrior,
                                               String firstModelTextOverride, boolean leafChoice,
                                               GateReworkPolicy gatePolicy, MaRunSpec spec,
                                               List<MaPauseMember> stepSources, boolean resumePassFirst) {
        return sequence.runFixedSequence(parent, modelUser, userText, userId, sessionId, deadlineNanos, progress, trace, childParent, intents, runtime, pauseScope, seedPrior, firstModelTextOverride, leafChoice, gatePolicy, spec, stepSources, resumePassFirst);
    }

    /**
     * 串行执行（续跑可要求第一位改用「本轮已有交付」输入，不再套问句和选项）。
     *
     * @param roundDeliveryInput true 表示第一位用调用方给的输入，复检步也不再改回问句拼接
     * @return 每位成员的结果，按实际执行顺序
     */
    public List<ChildOutcome> runFixedSequence(AgentDef parent, String modelUser, String userText, long userId,
                                               long sessionId, long deadlineNanos, TrialProgress progress,
                                               ObsTraceScope trace, Long childParent, List<RoutedIntent> intents,
                                               AgentRuntimeConfig runtime, MaPauseScope pauseScope,
                                               List<FixedSequenceContext.PriorStep> seedPrior,
                                               String firstModelTextOverride, boolean leafChoice,
                                               GateReworkPolicy gatePolicy, MaRunSpec spec,
                                               List<MaPauseMember> stepSources, boolean resumePassFirst,
                                               boolean roundDeliveryInput) {
        return sequence.runFixedSequence(parent, modelUser, userText, userId, sessionId, deadlineNanos, progress, trace, childParent, intents, runtime, pauseScope, seedPrior, firstModelTextOverride, leafChoice, gatePolicy, spec, stepSources, resumePassFirst, roundDeliveryInput);
    }

    /**
     * 供编排层为「超限已跳过」成员构造同一个快照结构。
     *
     * @param intent 已跳过成员意图
     * @return 快照成员（skipped=true，无 turn）
     */
    public static MaPauseMember pauseMemberOfSkipped(RoutedIntent intent) {
        return ChildPauseSnapshots.pauseMemberOfSkipped(intent);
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
        return executor.runOneChild(parent, intent, modelUser, userText, userId, sessionId, deadlineNanos, progress, trace, childParent, parallelWorker, isolateChild, submitter, modelTextOverride);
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
        return executor.runOneChild(parent, intent, modelUser, userText, userId, sessionId, deadlineNanos, progress, trace, childParent, parallelWorker, isolateChild, submitter, modelTextOverride, extraSpanAttrs);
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
        return executor.runOneChild(parent, intent, modelUser, userText, userId, sessionId, deadlineNanos, progress, trace, childParent, parallelWorker, isolateChild, submitter, modelTextOverride, extraSpanAttrs, leafChoice);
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
        return executor.runOneChild(parent, intent, modelUser, userText, userId, sessionId, deadlineNanos, progress, trace, childParent, parallelWorker, isolateChild, submitter, modelTextOverride, extraSpanAttrs, leafChoice, waitingChoice);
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
        return executor.runOneChild(parent, intent, modelUser, userText, userId, sessionId, deadlineNanos, progress, trace, childParent, parallelWorker, isolateChild, submitter, modelTextOverride, extraSpanAttrs, leafChoice, waitingChoice, gateResult, reworkVisit, memberConclusion);
    }

    /**
     * 子 AGENT 挂点：只认父是本层 ROUTE 的那条 LLM；没有则退回本层 ROUTE。
     * 不读 trace 上「最近一条 LLM」——嵌套或并行外壳会把它改成别的层的模型步。
     *
     * @param trace     当前埋点；可空
     * @param routeSpan 本层 ROUTE 行 id；可空
     * @return 非根挂点；trace/route 皆空时为 null
     */
    public static Long childAgentParent(ObsTraceScope trace, Long routeSpan) {
        return RouterObs.childAgentParent(trace, routeSpan);
    }



    /**
     * 取参与者身份：与开跑时 {@link NestedAttribution#participantOf} 同一套 id / kind / routeKey。
     *
     * <p><b>只在执行现场调用</b>（嵌套深度与 begin 当时一致）。子执行结束、{@link MaNestedContext}
     * 已弹出之后不要再调它——那时深度会退化成 0、父键丢成 root，落库就成了 {@code p-0-root-*}。
     * 结果对象请用 {@link ChildOutcome#withParticipant(ParticipantView)} 带上开跑时算好的那一份。
     *
     * <p>跳过、没有候选时返回 null，不给没开跑的人补一张卡。公开入口留在这里，算法在
     * {@link NestedAttribution#viewOf}。
     *
     * @param intent 子意图；可空
     * @return 参与者身份；无法识别时 null
     */
    public static ParticipantView viewOf(RoutedIntent intent) {
        return NestedAttribution.viewOf(intent);
    }

    /**
     * 拼参与者稳定 id：{@code p-<depth>-<父方案键|root>-<叶子键>}。
     *
     * <p>父方案键来自 {@link MaNestedContext} 的栈顶；根层没有父方案时固定写 root，
     * 保证格式统一、可复现，也避免出现 {@code p-0--policy} 这种双横线。
     *
     * <p>公开给停等补写复用：续跑 / 停等时要用<b>同一个</b>函数算出方案卡 id，
     * 否则回放里会多出一张挂不上父的方案卡。算法在 {@link NestedAttribution#participantIdOf}。
     *
     * @param depth     嵌套层数
     * @param parentKey 当前层方案路由键；根层为空
     * @param leafKey   本子路由键（没有 route_key 时用 Agent 主键）
     * @return 同一轮内唯一的参与者 id
     */
    public static String participantIdOf(int depth, String parentKey, String leafKey) {
        return NestedAttribution.participantIdOf(depth, parentKey, leafKey);
    }


}
