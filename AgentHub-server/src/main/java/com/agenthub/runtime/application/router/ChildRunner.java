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

    /**
     * 「主及时纠错」对同一成员的连续交回上限：到顶仍严重偏离就停等问用户，不自动换人。
     *
     * <p>与闸门回修的 {@code MaPlanGate.maxRounds()} 分开：主纠错次数不占检查的打回名额。
     */
    private static final int MASTER_CORRECTION_CAP = 2;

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

    /** 并行子执行池；容器所有，禁止 shutdown */
    private final ThreadPoolTaskExecutor routerTaskExecutor;

    /**
     * 嵌套方案（目标方案）内并行子执行的最大并发。
     *
     * <p>为什么单独一个常量：这一层不能回到 {@link #routerTaskExecutor}（会与父线程抢池、
     * 形成自等待），但也不能串行（那会把「路由并行」悄悄改成串行）。用本层专属的小池兜住
     * 一层方案的常见子数即可；超出的按 {@code min(子数, 本值)} 分波推进，仍是并发而非串行。
     */
    private static final int INLINE_PARALLELISM = 4;

    /** 目标方案执行委托（刀5）；普通子 Agent 不走这里 */
    private final MaTargetRunner maTargets;

    /** 目标工作流执行委托（刀5B）；普通子 Agent / 方案目标都不走这里 */
    private final WorkflowTargetRunner workflowTargets;

    /**
     * 方案判路由 / 汇总模型解析（主及时纠错复用同一份方案模型）。
     * <p>窄测 / 旧装配可空；为空时主及时纠错直接跳过，交接与改前一致。
     */
    private final AnswerAggregator answers;

    /**
     * 线路播种。所属域 runtime 的 application；为空表示旧装配 / 窄测，不播种。
     * <p>只在并行线路与方案成员上场前调用，不参与提示词装配。
     */
    private final WorkspaceSeedService workspaceSeed;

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
        this.loader = loader;
        this.react = react;
        this.memory = memory;
        this.planRunner = planRunner;
        this.childApprovals = childApprovals;
        this.routerTaskExecutor = routerTaskExecutor;
        this.maTargets = maTargets;
        this.workflowTargets = workflowTargets;
        this.answers = answers;
        this.workspaceSeed = workspaceSeed;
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
        return runChildren(parent, intents, modelUser, userText, userId, sessionId, deadlineNanos, progress, trace,
                childParent, isolateChild, false);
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
        return runChildren(parent, intents, modelUser, userText, userId, sessionId, deadlineNanos, progress,
                trace, childParent, isolateChild, leafChoice, false);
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
        if (intents.size() == 1) {
            /*
             * 单意图内联执行，不经过线程池；submitter 传当前线程即可（清理分支本就不会走到）。
             * 同时标记「本层只派了一位」：嵌套方案要在这条链上建停等边界，多子链一旦停住，
             * 快照里没有其它成员的坐标，续跑会把它们整段丢掉。
             */
            boolean previousSole = SoleChainHolder.allows();
            SoleChainHolder.set(true);
            try {
                return List.of(runOneChildCaptured(parent, intents.get(0), modelUser, userText, userId, sessionId,
                        deadlineNanos, progress, trace, childParent, false, isolateChild, Thread.currentThread(),
                        null, null, leafChoice, requireConclusion));
            } finally {
                SoleChainHolder.restore(previousSole);
            }
        }
        // 嵌套编排（命中 MA 候选后的那一层）不抢同一个池：按序内联推进，
        // 避免「池线程等子任务、子任务排队等线程」的自等待；结果与顺序与并行一致
        if (MaNestedContext.inside()) {
            return runChildrenInline(parent, intents, modelUser, userText, userId, sessionId, deadlineNanos,
                    progress, trace, childParent, isolateChild, requireConclusion);
        }
        List<Future<ChildOutcome>> futures = new ArrayList<>(intents.size());
        // 并行线路一律只吃自己的子问：绝不能把整条父会话历史（含另一路工具入参与文件正文）灌进来
        boolean isolate = isolateChild || intents.size() > 1;
        // 并行子跑池线程：ThreadLocal 不跨线程继承，必须由提交线程把同一块草稿板带进 worker
        ScratchBoard scratch = ScratchContext.board();
        // 本轮素材同理：worker 读不到根线程的 EntryMaterialHolder，必须在提交前取快照显式带进去
        String material = EntryMaterialHolder.current();
        try {
            Thread submitter = Thread.currentThread();
            for (int index = 0; index < intents.size(); index++) {
                RoutedIntent intent = intents.get(index);
                // 并行无依赖：每条线各自沙箱，lane-N 由服务端派工算，模型和前端都拿不到这个号码
                WorkspaceScope laneScope = laneScope(index + 1, intent);
                // 登记线路作用域：运行中下载要先在成员自己的沙箱里找未上交文件
                WorkspaceActiveRunRegistry.bind(sessionId, laneScope);
                // 上场前把本条线该看见的会话输入播进它的沙箱；对不上的文件不拷
                seedParallelLane(laneScope, userText, intent, material);
                futures.add(routerTaskExecutor.submit(
                        () -> WorkspaceScopeContext.callAs(laneScope, () ->
                                ScratchContext.callAs(scratch, scratchOwner(intent), () ->
                                        EntryMaterialHolder.callAs(material, () ->
                                                runOneChildCaptured(parent, intent, modelUser, userText, userId,
                                                        sessionId,
                                                        deadlineNanos, progress, trace, childParent, true,
                                                        isolate,
                                                        submitter, null, null, false, requireConclusion))))));
            }
            List<ChildOutcome> outcomes = new ArrayList<>(intents.size());
            for (int i = 0; i < futures.size(); i++) {
                try {
                    RouterClock.assertBefore(deadlineNanos);
                    long remainMs = Math.max(1L, (deadlineNanos - System.nanoTime()) / 1_000_000L);
                    outcomes.add(futures.get(i).get(remainMs, TimeUnit.MILLISECONDS));
                } catch (TrialFailure ex) {
                    // 父墙钟已到：尽量打断未完成子
                    cancelPending(futures);
                    throw ex;
                } catch (InterruptedException ex) {
                    // 请求线程被中断：先恢复中断标记再按失败收束，避免吞掉停机/取消信号
                    Thread.currentThread().interrupt();
                    cancelPending(futures);
                    outcomes.add(ChildOutcome.failed(intents.get(i), "子 Agent 执行被中断")
                            .withParticipant(viewOf(intents.get(i))));
                } catch (Exception ex) {
                    /*
                     * 单个子失败（含它自己撞上 consecutive_fail_abort）只记这一路失败，
                     * <b>不</b>取消其它仍在跑的子：熔断按专家分开，前一个专家把自己打断，
                     * 后一个专家仍要能读文件、写稿。取消统一交给 finally（只清未完成的）。
                     */
                    // ExecutionException 需剥掉包装层才能拿到业务异常；中断/超时按原样处理
                    Throwable cause = ex instanceof ExecutionException && ex.getCause() != null ? ex.getCause() : ex;
                    /*
                     * 停等不是失败：并行链理论上不会建边界（SoleChainHolder 为 false），
                     * 但更深一层若真的抛出来，必须原样交给入口，绝不能被压成「子 Agent 执行失败」。
                     */
                    if (cause instanceof MaPauseSignal pause) {
                        cancelPending(futures);
                        throw pause;
                    }
                    /*
                     * 时限失败不是「一子失败其它继续」：串行链撞限已停链，并行波次也必须同口径。
                     * 先把已跑完的成员步骤收口，再把失败记到真正被打断的那一位，最后原样上抛，
                     * 让入口按失败收口，不再开下一波、不再交下一位。
                     */
                    if (TrialFailure.isTimeout(cause) || TrialFailure.isCancelled(cause)) {
                        cancelPending(futures);
                        markCompletedPlanSteps(outcomes);
                        failPlanAt(intents.get(i), cause);
                        if (cause instanceof RuntimeException runtime) {
                            throw runtime;
                        }
                        throw new TrialFailure(TrialFailure.userText(cause, "子 Agent 执行失败"),
                                LimitHitReasons.TIMEOUT);
                    }
                    // 包装层会把原始栈吞掉，但成员执行起源已打过完整堆栈；这里只留一行定位摘要
                    log.warn("并行子 Agent 执行失败 sessionId={} index={} type={} cause={}",
                            sessionId, i, cause.getClass().getSimpleName(), CauseDigest.of(cause));
                    // 失败段正文会进终答拼接（用户可见）：统一走边界清洗，不给路径/端口/异常码
                    outcomes.add(ChildOutcome.failed(intents.get(i),
                            TrialFailure.userText(cause, "子 Agent 执行失败"))
                            .withParticipant(viewOf(intents.get(i))));
                }
            }
            return outcomes;
        } finally {
            // 只取消本方法提交的任务，池本身归容器所有，禁止 shutdown
            cancelPending(futures);
        }
    }

    /**
     * 嵌套编排下的多子执行：<b>并行</b>跑，但不用 {@code routerTaskExecutor}。
     *
     * <p>为什么曾经是串行：目标方案已经运行在外层子线程上，再向同一个池提交会在高并发时
     * 形成「池线程等子任务、子任务排队等线程」的自等待。当时的处置是「当前线程按序逐个跑」，
     * 结果把 <b>ROUTER_PARALLEL</b>（含固定并行）语义悄悄改成了串行 ——
     * 用户看到角标写着「路由并行」，泳道上却是「制度专家跑完报告专家才起步」。
     *
     * <p>现在改为：<b>在独立的小并发里并行推进</b>，既不回到外层池（不自等待），
     * 也不牺牲并行语义。并发度取 {@link #INLINE_PARALLELISM}（默认 4，够覆盖一层方案的常见子数），
     * 每轮都用完即关，不共享、不驻留。
     *
     * @param parent        编排根
     * @param intents       已排序的参与者
     * @param modelUser     已注入记忆的用户侧文本
     * @param userText      用户原文
     * @param deadlineNanos 父墙钟截止
     * @param progress      可空
     * @param trace         可空
     * @param childParent   子 AGENT 的 parent_id
     * @param isolateChild  多意图时 true：子仅吃 sub_query
     * @return 与 intents 同序的子结果
     */
    private List<ChildOutcome> runChildrenInline(AgentDef parent, List<RoutedIntent> intents, String modelUser,
                                                 String userText, long userId, long sessionId, long deadlineNanos,
                                                 TrialProgress progress, ObsTraceScope trace, Long childParent,
                                                 boolean isolateChild, boolean requireConclusion) {
        /*
         * 只并行、不换道：目标方案的子必须真正并发（否则「路由并行」名不副实）。
         * 用独立线程池而不是外层 routerTaskExecutor，避免父线程占池 + 子任务排队 = 自等待。
         * 单子时不必开池，直接当前线程跑。
         */
        if (intents.size() <= 1) {
            return runSequentialInline(parent, intents, modelUser, userText, userId, sessionId, deadlineNanos,
                    progress, trace, childParent, isolateChild, requireConclusion);
        }
        ExecutorService lane = Executors.newFixedThreadPool(
                Math.min(intents.size(), INLINE_PARALLELISM), inlineWorkerFactory());
        // 多子并行不是单链：本层显式标 false，避免外层单链的标记被内部成员误读成「可以停等」
        boolean previousSole = SoleChainHolder.allows();
        SoleChainHolder.set(false);
        // 并行无依赖：每路只吃自己的子问，兄弟线路正文 / 工具回执 / 文件内容一律不进提示词
        boolean isolate = isolateChild || intents.size() > 1;
        try {
            List<Future<ChildOutcome>> futures = new ArrayList<>(intents.size());
            ScratchBoard scratch = ScratchContext.board();
            /*
             * 嵌套上下文同样不跨线程：池线程默认 depth=0，会让方案内层子专家的 id 退化回根层，
             * 与根层同名 route_key 撞车。这里把「深度 + 方案键」显式带进任务体，作用域与任务一致。
             */
            int nestedDepth = MaNestedContext.depth();
            String nestedParentKey = MaNestedContext.parentKey();
            // 与草稿板同理：素材也是根线程的 ThreadLocal，泳道线程必须显式带进去
            String material = EntryMaterialHolder.current();
            Thread submitter = Thread.currentThread();
            for (int index = 0; index < intents.size(); index++) {
                RoutedIntent intent = intents.get(index);
                WorkspaceScope laneScope = laneScope(index + 1, intent);
                WorkspaceActiveRunRegistry.bind(sessionId, laneScope);
                seedParallelLane(laneScope, userText, intent, material);
                futures.add(lane.submit(() -> MaNestedContext.callAt(nestedDepth, nestedParentKey, () ->
                        WorkspaceScopeContext.call(laneScope, () ->
                                ScratchContext.callAs(scratch, scratchOwner(intent), () ->
                                        EntryMaterialHolder.callAs(material, () ->
                                                runOneChildCaptured(parent, intent, modelUser, userText, userId,
                                                        sessionId,
                                                        deadlineNanos, progress, trace, childParent, true,
                                                        isolate,
                                                        submitter, null, null, false, requireConclusion)))))));
            }
            List<ChildOutcome> outcomes = new ArrayList<>(intents.size());
            for (int i = 0; i < futures.size(); i++) {
                RouterClock.assertBefore(deadlineNanos);
                try {
                    long remainMs = Math.max(1L, (deadlineNanos - System.nanoTime()) / 1_000_000L);
                    outcomes.add(futures.get(i).get(remainMs, TimeUnit.MILLISECONDS));
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    cancelPending(futures);
                    outcomes.add(ChildOutcome.failed(intents.get(i), "子 Agent 执行被中断")
                            .withParticipant(viewOf(intents.get(i))));
                } catch (Exception ex) {
                    Throwable cause = ex instanceof ExecutionException && ex.getCause() != null ? ex.getCause() : ex;
                    // 与并行链同口径：时限 / 中断立即停链，不能把被打断成员压成失败段继续下一波
                    if (TrialFailure.isTimeout(cause) || TrialFailure.isCancelled(cause)) {
                        cancelPending(futures);
                        markCompletedPlanSteps(outcomes);
                        failPlanAt(intents.get(i), cause);
                        if (cause instanceof RuntimeException runtime) {
                            throw runtime;
                        }
                        throw new TrialFailure(TrialFailure.userText(cause, "子 Agent 执行失败"),
                                LimitHitReasons.TIMEOUT);
                    }
                    log.warn("嵌套并行子执行失败 sessionId={} index={} type={} cause={}",
                            sessionId, i, cause.getClass().getSimpleName(), CauseDigest.of(cause));
                    outcomes.add(ChildOutcome.failed(intents.get(i),
                            TrialFailure.userText(cause, "子 Agent 执行失败"))
                            .withParticipant(viewOf(intents.get(i))));
                }
            }
            return outcomes;
        } finally {
            // 本层专属池：用完即关，不残留线程；已在跑的任务允许跑完（不打断正常收尾）
            lane.shutdown();
            SoleChainHolder.restore(previousSole);
        }
    }

    /**
     * 嵌套编排下的串行执行（单子或显式串行链）：当前线程按 intents 顺序逐个跑。
     *
     * @param parent        编排根
     * @param intents       已排序的参与者
     * @param modelUser     已注入记忆的用户侧文本
     * @param userText      用户原文
     * @param deadlineNanos 父墙钟截止
     * @param progress      可空
     * @param trace         可空
     * @param childParent   子 AGENT 的 parent_id
     * @param isolateChild  多意图时 true：子仅吃 sub_query
     * @return 与 intents 同序的子结果
     */
    private List<ChildOutcome> runSequentialInline(AgentDef parent, List<RoutedIntent> intents, String modelUser,
                                                   String userText, long userId, long sessionId, long deadlineNanos,
                                                   TrialProgress progress, ObsTraceScope trace, Long childParent,
                                                   boolean isolateChild, boolean requireConclusion) {
        List<ChildOutcome> outcomes = new ArrayList<>(intents.size());
        for (RoutedIntent intent : intents) {
            RouterClock.assertBefore(deadlineNanos);
            try {
                outcomes.add(runOneChildCaptured(parent, intent, modelUser, userText, userId, sessionId,
                        deadlineNanos, progress, trace, childParent, false, isolateChild,
                        Thread.currentThread(), null, null, false, requireConclusion));
            } catch (MaPauseSignal pause) {
                // 停等不是失败：单链停止由入口落等待态，这里不能压成「子 Agent 执行失败」
                throw pause;
            } catch (RuntimeException ex) {
                // 时限 / 中断与并行链同口径：立即停链，不能把被打断成员当成失败段继续
                if (TrialFailure.isTimeout(ex) || TrialFailure.isCancelled(ex)) {
                    markCompletedPlanSteps(outcomes);
                    failPlanAt(intent, ex);
                    throw ex;
                }
                // 其余单子失败不打断其它子，正文走边界清洗
                log.warn("嵌套编排子执行失败 agentId={} type={} cause={}",
                        rootId(parent), ex.getClass().getSimpleName(), CauseDigest.of(ex));
                outcomes.add(ChildOutcome.failed(intent, TrialFailure.userText(ex, "子 Agent 执行失败"))
                        .withParticipant(viewOf(intent)));
            }
        }
        return outcomes;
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
        return runPlanSteps(parent, modelUser, userText, userId, sessionId, deadlineNanos, progress, trace,
                childParent, intents, members, runtime, pauseScope, leafChoice, gatePolicy, spec, null);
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
        if (members == null || members.isEmpty()) {
            return List.of();
        }
        SchemeRoundPlanTracker roundPlan = MaRoundPlanScope.current();
        if (roundPlan == null) {
            throw new TrialFailure("本轮计划已锁定，但执行器没有拿到计划坐标，无法按计划派工");
        }
        // 计划成员必须能映射到本轮候选意图：缺人就明确失败，不从平台任意拉人
        Map<String, RoutedIntent> intentByKey = new LinkedHashMap<>();
        if (intents != null) {
            for (RoutedIntent intent : intents) {
                String key = intentKey(intent);
                if (!key.isEmpty()) {
                    intentByKey.put(key, intent);
                }
            }
        }
        for (MaPlanMember member : members) {
            if (!intentByKey.containsKey(member.key())) {
                throw new TrialFailure("本轮计划成员「" + member.key() + "」不在已选候选中，无法派工");
            }
        }
        /*
         * 线路目录按「并行轨道」分配，不按计划步骤下标：
         * 无依赖的普通成员各起一条线，后续成员并入第一个已落线前置的线路，屏障共用前置线路。
         * 这样两路并行只会出现 lane-1、lane-2；起草 → 审校共用同一目录，不会为审校再建一条 lane。
         */
        Map<String, PlanLaneAssignment.Lane> planLanes = PlanLaneAssignment.of(members,
                member -> planNeedsSerial(member, intentByKey.get(member.key())),
                member -> scratchOwner(intentByKey.get(member.key())));
        Map<String, WorkspaceScope> laneScopes = new LinkedHashMap<>();
        for (MaPlanMember member : members) {
            PlanLaneAssignment.Lane lane = planLanes.get(member.key());
            laneScopes.put(member.key(), lane == null || !lane.isolated() ? null
                    : laneScope(lane.index(), lane.memberKey()));
        }
        Set<String> done = continuation == null
                ? new LinkedHashSet<>() : continuation.doneInPlan(members);
        Set<String> inFlight = new LinkedHashSet<>();
        /** 已跑完、但没交出结论的成员：不标完成、不进前置摘要，等正在跑的成员收口后统一停等 */
        Map<String, ChildOutcome> missing = new LinkedHashMap<>();
        List<ChildOutcome> all = continuation == null
                ? new ArrayList<>() : new ArrayList<>(continuation.safeOutcomes());
        List<FixedSequenceContext.PriorStep> prior = new ArrayList<>();
        Map<String, Integer> priorIndex = new LinkedHashMap<>();
        /*
         * 动态加人后的续跑：已完成成员的结论要重新进前置摘要，补进来的成员才能读到；
         * 只按计划顺序回放，避免并行完成顺序改变交接文本。
         */
        if (continuation != null) {
            for (MaPlanMember member : members) {
                if (!done.contains(member.key())) {
                    continue;
                }
                ChildOutcome seeded = latestOutcome(all, member.key());
                RoutedIntent seededIntent = intentByKey.get(member.key());
                if (seeded != null && seededIntent != null) {
                    updatePrior(prior, priorIndex, normalSequenceStep(seededIntent), seeded,
                            gatePolicy != null);
                }
            }
        }
        boolean previousSole = SoleChainHolder.allows();
        SoleChainHolder.set(members.size() == 1);
        /*
         * 主及时纠错：依赖派工的普通成员走 dispatchPlanWork，不再经过 runFixedSequenceInternal，
         * 判定必须在这里补回。装配条件与串行核心完全一致（开关锁定、允许停等、单链）：
         * 开关关闭 / 旧方案未配置 / 没有方案模型时为 null，派工与交接与改前逐字一致。
         * 并行成员各自在线程里判，只挡住自己的后续依赖，不把无关线路串起来。
         */
        MaMainCorrection correction = roundPlan.maMainCorrectionOn() && pauseScope != null && leafChoice
                ? MaMainCorrection.create(answers, react, parent, spec, userId, sessionId, deadlineNanos)
                : null;
        // 方案主展示名：短交接与判定思考都用它署名（与计划 / 停等快照同一份）
        String schemeName = pauseScope == null || pauseScope.schemeName() == null
                ? "" : pauseScope.schemeName();
        /*
         * 并行子不能抢父线程所在的 routerTaskExecutor：嵌套方案会形成「池线程等子任务」的自等待。
         * 嵌套层用本轮专属小池，退出即关；根层仍复用容器池，与现有并行链同口径。
         */
        ExecutorService lane = MaNestedContext.inside()
                ? Executors.newFixedThreadPool(Math.min(Math.max(1, members.size()), INLINE_PARALLELISM),
                inlineWorkerFactory())
                : null;
        Executor executor = lane == null ? routerTaskExecutor : lane;
        // 只有普通执行成员异步提交；屏障在调用线程原地跑，保留请求级线程上下文
        ExecutorCompletionService<List<ChildOutcome>> completions = new ExecutorCompletionService<>(executor);
        /** 已提交、尚未收口的普通执行成员：完成一位就按依赖重新取就绪集合 */
        Map<Future<List<ChildOutcome>>, PlanWork> workByFuture = new LinkedHashMap<>();
        int nestedDepth = MaNestedContext.depth();
        String nestedParentKey = MaNestedContext.parentKey();
        ScratchBoard scratch = ScratchContext.board();
        String material = EntryMaterialHolder.current();
        Thread submitter = Thread.currentThread();
        try {
            while (done.size() < members.size()) {
                // 用户中断要在下一波派工前生效：停止标记落下后不再开新成员
                if (Thread.currentThread().isInterrupted()) {
                    Thread.interrupted();
                    throw new TrialFailure("已中断", LimitHitReasons.CANCELLED);
                }
                /*
                 * 缺结论停等必须等正在跑的成员全部收口：
                 * 否则中断同批任务会让它们的正文丢失，续跑重复派工还会产生重复副作用。
                 */
                if (!missing.isEmpty() && inFlight.isEmpty()) {
                    throw planMissingPause(members, done, missing, intentByKey, roundPlan, gatePolicy, intents,
                            pauseScope, leafChoice, all, sessionId, progress);
                }
                /*
                 * 每次只按「依赖已满足且尚未提交」取就绪集合：
                 * 普通执行成员按这份集合同时派工；屏障优先且同一时刻最多一位。
                 * 不要求 inFlight 为空，否则另一路已经开跑的普通成员会被误当成「整条队」堵住。
                 */
                List<MaPlanMember> ready = readyPlanMembers(members, done).stream()
                        .filter(member -> !missing.containsKey(member.key()))
                        .filter(member -> !inFlight.contains(member.key()))
                        // 动态加人：补进来的交付者没交卷前，闸门不能先复检
                        .filter(member -> continuation == null || !continuation.blocked(member.key(), done))
                        .toList();
                // 屏障优先：询问 / 闸门 / 委托目标单独一波，不与普通执行同批提交
                MaPlanMember nextBarrier = ready.stream()
                        .filter(member -> planNeedsSerial(member, intentByKey.get(member.key())))
                        .findFirst().orElse(null);
                if (nextBarrier != null) {
                    /*
                     * 屏障在调用线程原地跑：询问 / 闸门依赖请求级 ThreadLocal（选项采集、计划旁路、
                     * 轮次笔记等），不能丢到池线程。另一路已经在跑的普通成员继续在池里跑，
                     * 收口后回到这里；屏障期间不再补派新的普通执行，保持「一次只派一位」。
                     * 闸门回修 / 缺结论停等 / 主纠错全部复用原串行核心，不另写一套闸门逻辑。
                     */
                    MaPlanMember barrier = nextBarrier;
                    RoutedIntent barrierIntent = intentByKey.get(barrier.key());
                    // 屏障与它检查的线路共用沙箱：有前置就进前置线路，没有前置仍用运行根；
                    // 不再让闸门 / 审校落在运行根上把 lane-* 当普通子目录读穿
                    WorkspaceScope barrierScope = laneScopes.get(barrier.key());
                    inFlight.add(barrier.key());
                    List<ChildOutcome> finishedOutcomes;
                    try {
                        if (barrierScope != null) {
                            WorkspaceActiveRunRegistry.bind(sessionId, barrierScope);
                            seedPlanMemberLane(barrierScope, barrier, barrierIntent, userText,
                                    material, laneScopes);
                        }
                        Supplier<List<ChildOutcome>> runBarrier = () -> runFixedSequenceInternal(
                                parent, modelUser, userText, userId,
                                sessionId, deadlineNanos, progress, trace, childParent,
                                List.of(barrierIntent), runtime, pauseScope, new ArrayList<>(prior), null,
                                leafChoice, gatePolicy, spec, null, false, List.copyOf(all), true, intents,
                                nextPlanMemberLabel(members, barrier.key()), barrierBusyKeys(inFlight, missing));
                        finishedOutcomes = barrierScope == null
                                ? runBarrier.get()
                                : WorkspaceScopeContext.call(barrierScope, runBarrier);
                    } catch (MaPauseSignal pause) {
                        // 停等不是失败：原样交给入口，续跑仍在同一 planId 上按依赖继续
                        throw pause;
                    } catch (RuntimeException cause) {
                        // 与串行核心同口径：先记失败步骤，再上抛时限 / 取消 / 非时限异常
                        failPlanAt(barrierIntent, cause);
                        throw cause;
                    } finally {
                        inFlight.remove(barrier.key());
                    }
                    // 闸门可能因打回产出多段结果（原交付 + 复核）；按原顺序并入统一结果集
                    all.addAll(finishedOutcomes);
                    for (ChildOutcome outcome : finishedOutcomes) {
                        RoutedIntent stepIntent = intentOfOutcome(outcome, intentByKey);
                        if (stepIntent != null) {
                            updatePrior(prior, priorIndex, normalSequenceStep(stepIntent), outcome,
                                    gatePolicy != null);
                            /*
                             * 闸门回修按当前计划顺序回放，会把计划里排在交付者与闸门之间的成员一起带上，
                             * 其中可能包括这一轮更早已上场、已经记成完成的成员；他们在这里又跑过一次，
                             * 必须保持完成状态（重复加入无副作用），否则下一轮就绪集合会把同一位再派一次。
                             */
                            String stepKey = intentKey(stepIntent);
                            if (!stepKey.isEmpty() && intentByKey.containsKey(stepKey)) {
                                done.add(stepKey);
                            }
                        }
                    }
                    done.add(barrier.key());
                    continue;
                }
                // 没有屏障待上场：所有依赖已满足的普通执行成员同时派工
                List<MaPlanMember> readyWork = ready.stream()
                        .filter(member -> !planNeedsSerial(member, intentByKey.get(member.key())))
                        .toList();
                if (!readyWork.isEmpty()) {
                    for (MaPlanMember member : readyWork) {
                        dispatchPlanWork(member, intentByKey.get(member.key()), members, prior, priorIndex,
                                userText, parent, modelUser, userId, sessionId, deadlineNanos, progress,
                                trace, childParent, roundPlan, completions, workByFuture, inFlight,
                                nestedDepth, nestedParentKey, scratch, material, submitter,
                                laneScopes.get(member.key()), laneScopes, correction, schemeName);
                    }
                    continue;
                }
                if (inFlight.isEmpty()) {
                    // 校验阶段本应拦住成环 / 指向计划外；这里兜底为明确失败，绝不偷偷改名单
                    throw new TrialFailure("本轮计划存在无法满足的依赖或成环，无法继续执行");
                }
                /*
                 * 有成员在跑：等最近一位收口，立刻重新计算就绪集合并补派，不等无关分支。
                 * 超时 / 取消按既有口径停链，绝不把另一路已经在跑的成员误交接。
                 */
                Future<List<ChildOutcome>> finished;
                try {
                    RouterClock.assertBefore(deadlineNanos);
                    long remainMs = Math.max(1L, (deadlineNanos - System.nanoTime()) / 1_000_000L);
                    finished = completions.poll(remainMs, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    cancelPlanWork(workByFuture);
                    throw new TrialFailure("子 Agent 执行被中断", LimitHitReasons.CANCELLED);
                }
                if (finished == null) {
                    cancelPlanWork(workByFuture);
                    throw new TrialFailure("子 Agent 执行超时", LimitHitReasons.TIMEOUT);
                }
                PlanWork work = workByFuture.remove(finished);
                if (work == null) {
                    continue;
                }
                inFlight.remove(work.member().key());
                List<ChildOutcome> finishedOutcomes;
                try {
                    finishedOutcomes = finished.get();
                } catch (InterruptedException ex) {
                    // 已经完成的 future 仍可能在取结果时撞上中断：按取消停链，不继续派工
                    Thread.currentThread().interrupt();
                    cancelPlanWork(workByFuture);
                    throw new TrialFailure("子 Agent 执行被中断", LimitHitReasons.CANCELLED);
                } catch (ExecutionException ex) {
                    Throwable cause = ex.getCause() == null ? ex : ex.getCause();
                    /*
                     * 主纠错停等：先把停等前已经交卷的访次记进本轮结果，再按计划坐标收口。
                     * 停等快照需要本轮 done / 前置结果的一致视图，只能在这里构造。
                     */
                    if (cause instanceof PlanMemberPause memberPause) {
                        all.addAll(memberPause.visits);
                        cancelPlanWork(workByFuture);
                        throw planMainPause(members, done, intentByKey, intents, roundPlan, gatePolicy,
                                pauseScope, all, sessionId, work.member(), memberPause);
                    }
                    /*
                     * 停等不是失败：更深一层若抛出停等信号，必须原样交给入口，
                     * 不能被压成「子 Agent 执行失败」。
                     */
                    if (cause instanceof MaPauseSignal pause) {
                        cancelPlanWork(workByFuture);
                        throw pause;
                    }
                    // 时限 / 中断同现有并行链：先停链，再把失败记到真正被打断的成员
                    if (TrialFailure.isTimeout(cause) || TrialFailure.isCancelled(cause)) {
                        cancelPlanWork(workByFuture);
                        failPlanAt(work.intent(), cause);
                        if (cause instanceof RuntimeException runtimeEx) {
                            throw runtimeEx;
                        }
                        throw new TrialFailure(TrialFailure.userText(cause, "子 Agent 执行失败"),
                                LimitHitReasons.TIMEOUT);
                    }
                    log.warn("并行计划成员执行失败 sessionId={} member={} type={} cause={}",
                            sessionId, work.member().key(), cause.getClass().getSimpleName(),
                            CauseDigest.of(cause));
                    finishedOutcomes = List.of(ChildOutcome.failed(work.intent(),
                            TrialFailure.userText(cause, "子 Agent 执行失败"))
                            .withParticipant(viewOf(work.intent())));
                }
                ChildOutcome outcome = finishedOutcomes.isEmpty() ? null : finishedOutcomes.get(0);
                if (outcome == null) {
                    outcome = ChildOutcome.failed(work.intent(), "子 Agent 执行失败")
                            .withParticipant(viewOf(work.intent()));
                    finishedOutcomes = List.of(outcome);
                }
                /*
                 * 同一位成员可能因主纠错交回产生多个访次：全部按发生顺序入账，
                 * 前置摘要 / 计划 STEP / 落库都取最后一个访次，缺结论也只认最后这一版。
                 */
                ChildOutcome lastVisit = finishedOutcomes.get(finishedOutcomes.size() - 1);
                // 缺结论先攒着，等同批其它成员收口后再停等，避免把已完成成员重置
                if (lastVisit.turn() != null && !lastVisit.skipped() && isBlankMemberConclusion(lastVisit)) {
                    missing.put(work.member().key(), lastVisit);
                    // 停等前已交出的访次仍要进时间线，否则直播看过、回放只剩停等卡
                    for (int i = 0; i < finishedOutcomes.size() - 1; i++) {
                        ChildOutcome visit = finishedOutcomes.get(i);
                        all.add(visit);
                        roundPlan.afterStepAt(work.member().key(), visit);
                    }
                    continue;
                }
                done.add(work.member().key());
                for (ChildOutcome visit : finishedOutcomes) {
                    all.add(visit);
                    roundPlan.afterStepAt(work.member().key(), visit);
                    updatePrior(prior, priorIndex, normalSequenceStep(work.intent()), visit,
                            gatePolicy != null);
                    // 与串行同口径：真正跑完的成员才写结果旁路；停等中的成员由快照统一补写
                    MaRoundOutcomeJournal.record(visit);
                }
            }
            /*
             * 按发生顺序回传，不再按计划名单下标重排。
             *
             * <p>为什么不能排：同一位成员可能因闸门回修 / 主纠错产生多个访次（原交卷、被交回后再交）。
             * 按计划下标排会把同一成员的几版拢到一起，方案主的判定 / 交接短句就被顶到它发生的位置之外，
             * 落库块序与刷新回放不再是直播那条时序（直播是边跑边推，本来就是发生顺序）。
             *
             * <p>收口汇总不受影响：{@code RoundPlanClosing} 按计划名单（roster）逐位取该成员最后一次结果，
             * 与这里的列表顺序无关；计划状态、路由计数同样与顺序无关。
             */
            return all;
        } catch (RuntimeException ex) {
            // 任何异常都要先停掉还在跑的子任务，避免请求结束后池线程继续写旧会话
            cancelPlanWork(workByFuture);
            throw ex;
        } finally {
            if (lane != null) {
                // 本轮专属池：用完即关；已在跑的成员允许收尾，不打断正常返回
                lane.shutdown();
            }
            SoleChainHolder.restore(previousSole);
        }
    }

    /**
     * 一位正在跑的普通计划成员。
     *
     * @param member 计划成员
     * @param intent 本轮派工意图
     */
    private record PlanWork(MaPlanMember member, RoutedIntent intent) {
    }

    /**
     * 提交一位普通执行成员；前置结论只带本成员 dependsOn 指向的那些，不带整条数组前缀。
     *
     * @param member         计划成员
     * @param intent         本轮意图
     * @param members        完整计划成员
     * @param prior          已完成成员的前置摘要
     * @param priorIndex     成员键 → prior 下标
     * @param roundPlan      计划跟踪器（推 STEP RUNNING）
     * @param completions    完成服务
     * @param workByFuture   future → 成员登记
     * @param inFlight       正在跑的成员键
     * @param nestedDepth    嵌套深度
     * @param nestedParentKey 嵌套方案键
     * @param scratch        共享草稿板
     * @param material       入口素材
     * @param submitter      提交线程
     * @param laneScope      本成员的线路沙箱；null 表示不拆线（沿用当前运行根）
     * @param laneScopes     成员键 → 线路沙箱；播种依赖产物时按线路取，不再按计划下标推算
     * @param correction     主及时纠错判定器；开关关闭 / 不可停等时为 null
     * @param schemeName     方案主展示名（短交接与判定思考署名）
     */
    private void dispatchPlanWork(MaPlanMember member, RoutedIntent intent, List<MaPlanMember> members,
                                  List<FixedSequenceContext.PriorStep> prior, Map<String, Integer> priorIndex,
                                  String userText, AgentDef parent, String modelUser, long userId, long sessionId,
                                  long deadlineNanos, TrialProgress progress, ObsTraceScope trace, Long childParent,
                                  SchemeRoundPlanTracker roundPlan, ExecutorCompletionService<List<ChildOutcome>> completions,
                                  Map<Future<List<ChildOutcome>>, PlanWork> workByFuture, Set<String> inFlight,
                                  int nestedDepth, String nestedParentKey, ScratchBoard scratch, String material,
                                  Thread submitter, WorkspaceScope laneScope,
                                  Map<String, WorkspaceScope> laneScopes,
                                  MaMainCorrection correction, String schemeName) {
        // 先推 STEP RUNNING：直播 / 回放能同时看到多位成员正在跑，而不是假串行进度
        roundPlan.beginStepAt(member.key());
        String dependentText = dependentModelTextOf(member, intent, members, prior, priorIndex, userText);
        inFlight.add(member.key());
        // 线路号由 PlanLaneAssignment 统一算好：并行起点从 1 连续编号，同线成员复用同一目录
        if (laneScope != null) {
            WorkspaceActiveRunRegistry.bind(sessionId, laneScope);
            // 成员上场前播种：本条任务点名的会话文件 + 直接依赖的产物（依赖已跑完才轮到它）
            seedPlanMemberLane(laneScope, member, intent, userText, material, laneScopes);
        }
        Future<List<ChildOutcome>> future = completions.submit(() ->
                MaNestedContext.callAt(nestedDepth, nestedParentKey, () ->
                        WorkspaceScopeContext.call(laneScope, () ->
                                ScratchContext.callAs(scratch, scratchOwner(intent), () ->
                                        EntryMaterialHolder.callAs(material, () ->
                                                runPlanMemberVisits(parent, member, intent, members, modelUser,
                                                        userText, userId, sessionId, deadlineNanos, progress,
                                                        trace, childParent, submitter, dependentText,
                                                        roundPlan, correction, schemeName))))));
        workByFuture.put(future, new PlanWork(member, intent));
    }

    /**
     * 跑一位普通计划成员，并在交卷后补上主及时纠错（依赖派工路径）。
     *
     * <p>为什么放在这里：本轮计划按 {@code dependsOn} 派工，普通成员走
     * {@link #dispatchPlanWork} → 本方法，不再经过 {@link #runFixedSequenceInternal}；
     * 若不在这一层补判定，打开「主及时纠错」的方案在依赖派工下会静默跳过全部判定。
     *
     * <p>并行口径：判定只针对刚交卷的这一位，且本方法返回前不会把成员标完成，
     * 调用方的 {@code done} 集合也就不会释放下游；另一条互不依赖的线路仍在自己的
     * Future 里跑，不会被这次判定拖住。交回也只重跑刚交卷的这位。
     *
     * <p>结论口径与串行核心一致：对齐 → 短交接「无严重偏离，交给 X」+ 判定思考；
     * 偏离 → 交回这位（最多 {@link #MASTER_CORRECTION_CAP} 次）后再判；到顶 / 理解有误
     * → 抛 {@link PlanMemberPause}，由调用方按计划坐标生成停等快照。开关关闭时
     * {@code correction} 为 null，只跑一次就返回，派工与交接与改前逐字一致。
     *
     * @param parent        编排根
     * @param member        计划成员
     * @param intent        本轮派工意图
     * @param members       完整计划成员（用于确定短句接收方）
     * @param modelUser     父模型用户文本
     * @param userText      用户原文
     * @param dependentText 已拼好的「本成员任务 + 直接依赖结论」；可空
     * @param roundPlan     计划跟踪器
     * @param correction    主及时纠错判定器；null 表示开关关闭 / 不可停等
     * @param schemeName    方案主展示名（短交接与判定思考署名）
     * @return 本成员本次产生的全部访次（原交卷，可能还有主纠错交回后的再交卷），按发生顺序
     */
    private List<ChildOutcome> runPlanMemberVisits(AgentDef parent, MaPlanMember member, RoutedIntent intent,
                                                   List<MaPlanMember> members, String modelUser, String userText,
                                                   long userId, long sessionId, long deadlineNanos,
                                                   TrialProgress progress, ObsTraceScope trace, Long childParent,
                                                   Thread submitter, String dependentText,
                                                   SchemeRoundPlanTracker roundPlan,
                                                   MaMainCorrection correction, String schemeName) {
        List<ChildOutcome> visits = new ArrayList<>();
        ChildOutcome outcome = runOneChildCaptured(parent, intent, modelUser, userText, userId, sessionId,
                deadlineNanos, progress, trace, childParent, true, true, submitter, dependentText, null,
                false, true);
        visits.add(outcome);
        /*
         * 只有真正交卷、有下一位可交、且不是「只负责询问」的成员才判定。
         * 队列最后一位与串行口径一致不判；询问成员本来就不产出成文交接。
         */
        String nextLabel = nextPlanMemberLabel(members, member.key());
        if (correction == null || nextLabel.isBlank() || intent.candidate() == null
                || SchemePlanRoster.isAskOnly(intent.candidate())) {
            return visits;
        }
        // 缺结论 / 失败 / 跳过不判：先按原口径停等或记失败，不能拿空交付物喂判定模型
        while (outcome.turn() != null && !outcome.skipped() && !isBlankMemberConclusion(outcome)) {
            // 用户已点停止：不再判、不再交回，交给上层统一按取消收口
            if (Thread.currentThread().isInterrupted()) {
                Thread.interrupted();
                throw new TrialFailure("已中断", LimitHitReasons.CANCELLED);
            }
            int mains = roundPlan.mainCorrectionCount(member.key());
            MaMainVerdict verdict = correction.judge(questionOf(intent, userText), labelOf(intent),
                    assistantOf(outcome));
            // 每条交接一个稳定 id：直播与回放同形，前一条的思考不会串到后一条
            String mainId = participantIdOf(MaNestedContext.depth(), MaNestedContext.parentKey(), "main")
                    + "-" + member.key() + "-" + (mains + 1);
            if (verdict.needUser()) {
                // 偏离大到可能是任务理解错：不擅自打回、不换人，按计划坐标停等问用户
                throw new PlanMemberPause(MaMainCorrectionTexts.misunderstoodChoice(labelOf(intent),
                        verdict.reason()), intent, outcome, visits, "", verdict.reason());
            }
            if (verdict.deviated() && mains >= MASTER_CORRECTION_CAP) {
                // 连续交回到顶仍严重偏离：停下来问用户；不复用闸门计数，也不无限循环
                throw new PlanMemberPause(MaMainCorrectionTexts.exhaustedChoice(labelOf(intent), mains,
                        verdict.reason()), intent, outcome, visits,
                        MaDynamicAddTexts.TRIGGER_MAIN_EXHAUSTED, verdict.reason());
            }
            if (!verdict.deviated()) {
                // 没有严重偏离：只署短交接把下一位带上场，思考挂在这条短句下面
                MaMainNote note = new MaMainNote(mainId, schemeName,
                        MaMainCorrectionTexts.alignedLine(nextLabel), verdict.thinking());
                outcome = outcome.withMainNote(note);
                visits.set(visits.size() - 1, outcome);
                emitMainNote(progress, note);
                return visits;
            }
            /*
             * 严重偏离：先把「存在严重偏离，交回 X」+ 判定思考挂在刚交卷的这一版下面，
             * 再让同一位成员只补偏离。交回次数照旧记在计划跟踪器上，到顶停问。
             */
            MaMainNote note = new MaMainNote(mainId, schemeName,
                    mains == 0 ? MaMainCorrectionTexts.deviationLine(labelOf(intent))
                            : MaMainCorrectionTexts.deviationAgainLine(labelOf(intent)),
                    verdict.thinking(), verdict.reason());
            outcome = outcome.withMainNote(note);
            visits.set(visits.size() - 1, outcome);
            emitMainNote(progress, note);
            if (roundPlan.beginMainCorrection(member.key()) == null) {
                throw new TrialFailure("主及时纠错要交回成员，但计划里找不到该成员");
            }
            String fixText = MaMainCorrectionTexts.fixInput(questionOf(intent, userText), assistantOf(outcome),
                    verdict.reason() == null ? List.of() : List.of(verdict.reason()));
            RoutedIntent fixIntent = withRouteLine(intent, MaMainCorrectionTexts.deviationLine(labelOf(intent)));
            // 同一 planId 原位再上场：另起一张卡，短句与思考才不会挂到上一版正文后面
            roundPlan.beginStepAt(member.key());
            outcome = runOneChildCaptured(parent, fixIntent, modelUser, userText, userId, sessionId, deadlineNanos,
                    progress, trace, childParent, true, true, submitter, fixText, null, false, true, true);
            visits.add(outcome);
        }
        return visits;
    }

    /**
     * 计划里「这次交卷之后会被释放」的那位展示名。
     *
     * <p>先认显式依赖：短句接收方应该是真的因这次交卷而上场的那位；没有依赖时退回名单下一位。
     * 只用于短交接文案，不参与派工顺序。
     *
     * @param members 计划成员（依赖合法的拓扑序）
     * @param key     刚交卷成员路由键
     * @return 下一位展示名；空表示没有可交接的下一位
     */
    private static String nextPlanMemberLabel(List<MaPlanMember> members, String key) {
        if (members == null || key == null || key.isBlank()) {
            return "";
        }
        int index = -1;
        for (int i = 0; i < members.size(); i++) {
            if (members.get(i).key().equals(key)) {
                index = i;
                break;
            }
        }
        if (index < 0) {
            return "";
        }
        for (MaPlanMember candidate : members) {
            if (!candidate.key().equals(key) && candidate.dependsOn().contains(key)) {
                return candidate.title().isBlank() ? candidate.key() : candidate.title();
            }
        }
        for (int i = index + 1; i < members.size(); i++) {
            MaPlanMember next = members.get(i);
            if (!next.key().isBlank()) {
                return next.title().isBlank() ? next.key() : next.title();
            }
        }
        return "";
    }

    /**
     * 依赖派工下主纠错停等的载体。
     *
     * <p>在成员工作线程里抛出，由 {@link #runPlanSteps} 的收口线程按计划坐标组装
     * {@link MaPauseSignal}；不直接构造快照，是因为快照需要本轮 {@code done} / 前置结果的
     * 最新一致视图，只有收口线程拿得到。
     */
    private static final class PlanMemberPause extends RuntimeException {

        /** 停等选项（理解有误 / 交回到顶）。 */
        private final AgentChoice choice;

        /** 被停住的成员意图。 */
        private final RoutedIntent intent;

        /** 被停住的成员最终交卷结果（含停等前的正文）。 */
        private final ChildOutcome outcome;

        /** 该成员本次已产生的全部访次，按发生顺序。 */
        private final List<ChildOutcome> visits;

        /**
         * 动态加人触发类型；空表示这次停等不尝试补人（理解有误 / 普通询问）。
         * 只有「缺人且走过继续尝试仍走不下去」的交回到顶才打标。
         */
        private final String dynamicAddTrigger;

        /** 触发原因摘要（已脱敏）；只进补人提示词与短句，不落库。 */
        private final String dynamicAddReason;

        private PlanMemberPause(AgentChoice choice, RoutedIntent intent, ChildOutcome outcome,
                                List<ChildOutcome> visits, String dynamicAddTrigger, String dynamicAddReason) {
            super("plan member paused", null, false, false);
            this.choice = choice;
            this.intent = intent;
            this.outcome = outcome;
            this.visits = List.copyOf(visits);
            this.dynamicAddTrigger = dynamicAddTrigger == null ? "" : dynamicAddTrigger.trim();
            this.dynamicAddReason = dynamicAddReason == null ? "" : dynamicAddReason.trim();
        }
    }

    /**
     * 把依赖派工下的主纠错停等收口成标准快照。
     *
     * @param members     计划成员
     * @param done        已真正完成的成员键（不含被停住的这位）
     * @param intentByKey 成员键 → 本轮意图
     * @param roster      完整候选表
     * @param roundPlan   计划跟踪器
     * @param gatePolicy  闸门策略
     * @param pauseScope  停等边界
     * @param all         已产出的全部结果（含被停住成员在停等前交出的访次）
     * @param sessionId   会话
     * @param member      被停住的成员
     * @param pause       工作线程抛出的停等载荷
     * @return 停等信号
     */
    private static MaPauseSignal planMainPause(List<MaPlanMember> members, Set<String> done,
                                               Map<String, RoutedIntent> intentByKey,
                                               List<RoutedIntent> roster, SchemeRoundPlanTracker roundPlan,
                                               GateReworkPolicy gatePolicy, MaPauseScope pauseScope,
                                               List<ChildOutcome> all, long sessionId, MaPlanMember member,
                                               PlanMemberPause pause) {
        if (pauseScope == null) {
            throw new TrialFailure("主及时纠错需要停等，但当前运行不允许停等");
        }
        /*
         * 未完成成员全部进剩余队列：包含计划里排在停等成员之前的独立线路
         * （并行时可能还在跑，被取消后必须能在续跑时接回来），续跑仍按依赖恢复。
         */
        List<SequenceStep> remaining = new ArrayList<>();
        for (MaPlanMember candidate : members) {
            if (done.contains(candidate.key()) || candidate.key().equals(member.key())) {
                continue;
            }
            RoutedIntent next = intentByKey.get(candidate.key());
            if (next != null) {
                remaining.add(normalSequenceStep(next));
            }
        }
        return buildPlanPauseSnapshot(pauseScope, roundPlan, gatePolicy, roster,
                normalSequenceStep(pause.intent), remaining, pause.outcome, pause.choice, all, sessionId,
                new LinkedHashSet<>(done), pause.dynamicAddTrigger, pause.dynamicAddReason);
    }

    /**
     * 拼「本成员任务 + 它 dependsOn 的前置结论」。
     *
     * <p>只带直接依赖，不把数组里排在前面、但与本成员无关的成员结论灌进来；
     * 没有依赖时返回 null，沿用并行子只吃自己 sub_query 的既有口径。
     *
     * @param member     计划成员
     * @param intent     本轮意图
     * @param members    完整计划成员
     * @param prior      已完成成员的前置摘要
     * @param priorIndex 成员键 → prior 下标
     * @param userText   用户原文
     * @return 模型输入；无依赖时 null
     */
    private static String dependentModelTextOf(MaPlanMember member, RoutedIntent intent, List<MaPlanMember> members,
                                               List<FixedSequenceContext.PriorStep> prior,
                                               Map<String, Integer> priorIndex, String userText) {
        if (member.dependsOn().isEmpty()) {
            return null;
        }
        List<FixedSequenceContext.PriorStep> deps = new ArrayList<>();
        for (MaPlanMember candidate : members) {
            if (!member.dependsOn().contains(candidate.key())) {
                continue;
            }
            Integer at = priorIndex.get(candidate.key());
            if (at != null && at >= 0 && at < prior.size()) {
                deps.add(prior.get(at));
            }
        }
        return deps.isEmpty() ? null : FixedSequenceContext.render(questionOf(intent, userText), deps);
    }

    /**
     * 缺结论停等：按计划顺序取第一位缺结论的成员，未完成成员全部进剩余队列。
     *
     * @param members    计划成员
     * @param done       已真正完成的成员键
     * @param missing    缺结论成员
     * @param intents    成员键 → 意图
     * @param roundPlan  计划跟踪器
     * @param gatePolicy 闸门策略
     * @param roster     完整候选表
     * @param pauseScope 停等边界
     * @param leafChoice 是否允许停等
     * @param all        已完成结果
     * @param sessionId  会话
     * @param progress   本轮增量出口；可空（同步 / 窄测）
     * @return 停等信号
     */
    private static MaPauseSignal planMissingPause(List<MaPlanMember> members, Set<String> done,
                                                  Map<String, ChildOutcome> missing,
                                                  Map<String, RoutedIntent> intents,
                                                  SchemeRoundPlanTracker roundPlan, GateReworkPolicy gatePolicy,
                                                  List<RoutedIntent> roster, MaPauseScope pauseScope,
                                                  boolean leafChoice, List<ChildOutcome> all, long sessionId,
                                                  TrialProgress progress) {
        MaPlanMember paused = null;
        for (MaPlanMember member : members) {
            if (missing.containsKey(member.key())) {
                paused = member;
                break;
            }
        }
        if (paused == null) {
            throw new TrialFailure("成员没有给出结论，但计划里已找不到该成员");
        }
        RoutedIntent intent = intents.get(paused.key());
        AgentChoice choice = MemberConclusionTexts.missingChoice(labelOf(intent),
                roundPlan.missingVerdictCount(paused.key()));
        publishChoice(choice, progress);
        if (pauseScope == null || !leafChoice) {
            throw new TrialFailure("成员没有给出结论，但当前运行不允许停等");
        }
        // 未完成成员（含其它缺结论者）全部进剩余队列，续跑按依赖关系继续派
        List<SequenceStep> remaining = new ArrayList<>();
        for (MaPlanMember member : members) {
            if (done.contains(member.key()) || member.key().equals(paused.key())) {
                continue;
            }
            RoutedIntent next = intents.get(member.key());
            if (next != null) {
                remaining.add(normalSequenceStep(next));
            }
        }
        return buildPlanPauseSnapshot(pauseScope, roundPlan, gatePolicy, roster,
                normalSequenceStep(intent), remaining, missing.get(paused.key()), choice, all,
                sessionId, new LinkedHashSet<>(done));
    }

    /**
     * 取消所有仍在跑的计划成员；只取消 Future，不动容器池。
     *
     * @param workByFuture future → 成员登记
     */
    private static void cancelPlanWork(Map<Future<List<ChildOutcome>>, PlanWork> workByFuture) {
        for (Future<List<ChildOutcome>> future : new ArrayList<>(workByFuture.keySet())) {
            future.cancel(true);
        }
        workByFuture.clear();
    }

    /**
     * @param members 本轮计划成员
     * @param done    已完成成员键
     * @return 依赖已满足、尚未完成的成员（保持计划顺序）
     */
    private static List<MaPlanMember> readyPlanMembers(List<MaPlanMember> members, Set<String> done) {
        List<MaPlanMember> ready = new ArrayList<>();
        for (MaPlanMember member : members) {
            if (done.contains(member.key())) {
                continue;
            }
            boolean satisfied = true;
            for (String dependency : member.dependsOn()) {
                if (!done.contains(dependency)) {
                    satisfied = false;
                    break;
                }
            }
            if (satisfied) {
                ready.add(member);
            }
        }
        return ready;
    }

    /**
     * 屏障回修时不能重跑的成员键：正在跑的和已经跑完但缺结论的。
     *
     * <p>闸门回修会按当前计划顺序把排在它前面、还没上场的成员一起带上；但正在跑的那位
     * 已经在自己那一路里执行，缺结论的那位正等停等，二者都不能在这一段里再派一次。
     *
     * @param inFlight 正在跑的成员键；可空
     * @param missing  跑完但没有交出结论的成员；可空
     * @return 成员键集合
     */
    private static Set<String> barrierBusyKeys(Set<String> inFlight, Map<String, ChildOutcome> missing) {
        Set<String> keys = new LinkedHashSet<>();
        if (inFlight != null) {
            keys.addAll(inFlight);
        }
        if (missing != null) {
            keys.addAll(missing.keySet());
        }
        return keys;
    }

    /**
     * 只有询问 / 闸门 / 委托目标才是串行屏障；普通成员即使有 dependsOn，
     * 只要前置已满足也按就绪集合并发派工，不能把「有依赖」误当成「整条串行」。
     *
     * @param member 计划成员
     * @param intent 对应意图
     * @return true 表示必须单独派、不与普通执行混在同一波
     */
    private static boolean planNeedsSerial(MaPlanMember member, RoutedIntent intent) {
        return planBarrier(intent);
    }

    /**
     * @param intent 候选意图
     * @return true 表示该成员要等前面结果，不能与并行波次一起跑
     */
    private static boolean planBarrier(RoutedIntent intent) {
        Candidate candidate = intent == null ? null : intent.candidate();
        return candidate != null && (SchemePlanRoster.isAskOnly(candidate) || SchemePlanRoster.isGate(candidate)
                || candidate.delegatedTarget());
    }

    /**
     * @param outcome 成员结果
     * @param intents 候选意图表
     * @return 对应意图；找不到时 null
     */
    private static RoutedIntent intentOfOutcome(ChildOutcome outcome, Map<String, RoutedIntent> intents) {
        if (outcome == null || outcome.key() == null) {
            return null;
        }
        return intents.get(outcome.key());
    }

    /**
     * @param intent 成员意图
     * @return 普通步（用于前置摘要与计划步骤收口）
     */
    private static SequenceStep normalSequenceStep(RoutedIntent intent) {
        return new SequenceStep(intent, intentKey(intent), SequenceKind.NORMAL, "", "", List.of(), "", false);
    }

    /**
     * 把失败收口到真正被打断的那一位成员的计划步骤上。
     *
     * <p>只在有本轮计划坐标时生效；单 Agent / 普通路由没有计划卡，不必造一步。
     *
     * @param intent 被打断的成员意图；空则只按最后一步收口
     * @param cause  失败原因
     */
    private static void failPlanAt(RoutedIntent intent, Throwable cause) {
        SchemeRoundPlanTracker plan = MaRoundPlanScope.current();
        if (plan != null) {
            plan.failAt(intent == null ? null : intentKey(intent), cause);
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
    private static void markCompletedPlanSteps(List<ChildOutcome> outcomes) {
        SchemeRoundPlanTracker plan = MaRoundPlanScope.current();
        if (plan == null || outcomes == null || outcomes.isEmpty()) {
            return;
        }
        for (ChildOutcome outcome : outcomes) {
            if (outcome == null || outcome.intent() == null) {
                continue;
            }
            plan.afterStepAt(intentKey(outcome.intent()), outcome);
        }
    }

    /**
     * @param outcome 成员结果
     * @return true 表示正常成员没交出一句话结论
     */
    private static boolean isBlankMemberConclusion(ChildOutcome outcome) {
        String line = outcome == null || outcome.turn() == null ? "" : outcome.turn().getMemberConclusion();
        return line == null || line.isBlank();
    }

    /**
     * @param intent 候选意图
     * @return 候选 route_key；缺失时为空串
     */
    private static String intentKey(RoutedIntent intent) {
        return intent == null || intent.candidate() == null || intent.candidate().route() == null
                ? "" : intent.candidate().route().getRouteKey();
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
        return runFixedSequence(parent, modelUser, userText, userId, sessionId, deadlineNanos, progress, trace,
                childParent, intents, runtime, null, List.of(), null, false, null);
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
        return runFixedSequence(parent, modelUser, userText, userId, sessionId, deadlineNanos, progress, trace,
                childParent, intents, runtime, pauseScope, seedPrior, firstModelTextOverride, leafChoice, null);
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
        return runFixedSequence(parent, modelUser, userText, userId, sessionId, deadlineNanos, progress, trace,
                childParent, intents, runtime, pauseScope, seedPrior, firstModelTextOverride, leafChoice,
                gatePolicy, null);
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
        // 首轮 / 未带步骤元数据时一律普通步；续跑由重载传入 stepSources 重建补课 / 复检 / 主纠错
        return runFixedSequence(parent, modelUser, userText, userId, sessionId, deadlineNanos, progress,
                trace, childParent, intents, runtime, pauseScope, seedPrior, firstModelTextOverride,
                leafChoice, gatePolicy, spec, null, false);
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
        return runFixedSequenceInternal(parent, modelUser, userText, userId, sessionId, deadlineNanos, progress,
                trace, childParent, intents, runtime, pauseScope, seedPrior, firstModelTextOverride, leafChoice,
                gatePolicy, spec, stepSources, resumePassFirst, null, false, null, null, null);
    }

    /**
     * 串行执行核心（供原串行链与本轮计划的闸门 / 询问屏障复用）。
     *
     * <p>本轮计划的并行波次由 {@link #runPlanSteps} 负责；屏障步骤仍走这里，保证
     * 闸门打回、缺结论停等、主及时纠错的口径与改前逐字一致。分段执行时用
     * {@code seedOutcomes} 把此前成员结果带进来定位回修目标，用 {@code forceHandoff}
     * 让单步屏障仍按「多步串行」拼前置摘要，用 {@code pauseRoster} 让停等快照拿到完整候选表。
     *
     * @param seedOutcomes 分段执行前已完成的结果；只用于回修 / 复检定位，不重复返回
     * @param forceHandoff true 表示即使本次只跑一步，也按多步串行拼交接输入
     * @param pauseRoster  停等快照可用的完整候选意图；空则沿用 {@code intents}
     * @param handoffNextLabel 本队列跑完后由计划继续释放的下一位展示名；用于单步屏障仍能
     *                         给出「无严重偏离，交给 X」的短交接。空则只按队列内下一位判断
     * @param reworkBusyKeys 正在跑 / 缺结论的成员键：闸门回修按计划顺序回放时不再重跑他们
     * @return 本次新增的成员结果，按实际执行顺序
     */
    private List<ChildOutcome> runFixedSequenceInternal(AgentDef parent, String modelUser, String userText,
                                                        long userId, long sessionId, long deadlineNanos,
                                                        TrialProgress progress, ObsTraceScope trace, Long childParent,
                                                        List<RoutedIntent> intents, AgentRuntimeConfig runtime,
                                                        MaPauseScope pauseScope,
                                                        List<FixedSequenceContext.PriorStep> seedPrior,
                                                        String firstModelTextOverride, boolean leafChoice,
                                                        GateReworkPolicy gatePolicy, MaRunSpec spec,
                                                        List<MaPauseMember> stepSources, boolean resumePassFirst,
                                                        List<ChildOutcome> seedOutcomes, boolean forceHandoff,
                                                        List<RoutedIntent> pauseRoster, String handoffNextLabel,
                                                        Set<String> reworkBusyKeys) {
        List<SequenceStep> queue = buildResumeQueue(intents, stepSources, resumePassFirst);
        List<ChildOutcome> outcomes = new ArrayList<>();
        // 分段执行时把历史结果带进来：闸门回修要按成员键找到上一版交付物；
        // 返回时只截取本次新增段，避免上层把同一成员的结果重复汇总
        int outcomeBase = 0;
        if (seedOutcomes != null && !seedOutcomes.isEmpty()) {
            outcomes.addAll(seedOutcomes);
            outcomeBase = outcomes.size();
        }
        List<FixedSequenceContext.PriorStep> prior = new ArrayList<>(
                seedPrior == null ? List.of() : seedPrior);
        // 单子串行没有「前置」，与现网单意图对齐：允许继承父历史，否则硬隔离
        boolean single = intents.size() == 1;
        // 计划屏障即使只跑一步，也要把此前成员的结论拼进输入；单 Agent 路径 forceHandoff 恒为 false
        boolean handoffMulti = !single || forceHandoff;
        /*
         * 本层是不是单链：只有单链才允许下一层（目标方案）建停等边界。
         * 多子串行一旦停在某一位，快照里没有兄弟步的坐标，续跑只会把被停住的那条链跑完，
         * 其余成员整段丢失——所以这里按本层成员数显式标一次。
         */
        boolean previousSole = SoleChainHolder.allows();
        SoleChainHolder.set(single);
        // 方案本轮计划：只观察串行步骤，不改变任何派工 / 交接口径；未绑定时为 null，行为与现网一致
        SchemeRoundPlanTracker roundPlan = MaRoundPlanScope.current();
        // 闸门回修按计划步骤原位更新，前置摘要也必须按成员键替换，不能把同一人追加两遍
        Map<String, Integer> priorIndex = seedPriorIndex(roundPlan, seedPrior, gatePolicy != null);
        /*
         * 主及时纠错：只看方案本轮计划锁定的开关与本链是否允许停等，与「有没有闸门声明」无关。
         * 它是独立的方案级开关，不是验收闸门：没有检查 / 验收角色的方案打开它也必须判断偏离；
         * 闸门回修仍由 gateStep + gatePolicy 控制，没有闸门时不会凭空补检查、也不会进入打回路径。
         * 开关关闭 / 旧方案未配置 / 没有方案模型时 correction 为 null，交接仍走机械短句，
         * 不产生任何额外模型调用，名单、检查上场与闸门打回与改前逐字一致。
         */
        MaMainCorrection correction = roundPlan != null && roundPlan.maMainCorrectionOn()
                && pauseScope != null && leafChoice
                ? MaMainCorrection.create(answers, react, parent, spec, userId, sessionId, deadlineNanos)
                : null;
        // 方案主展示名：短交接与判定思考都用它署名（与计划 / 停等快照同一份）
        String schemeName = pauseScope == null || pauseScope.schemeName() == null
                ? "" : pauseScope.schemeName();
        try {
            for (int index = 0; index < queue.size(); index++) {
                /*
                 * 用户中断必须在本步开跑前就生效：上一位刚收尾时停止标记可能已经落下，
                 * 若这里不拦，下一位仍会开跑，用户看到的就是「点了停止还在往下交」。
                 */
                if (Thread.currentThread().isInterrupted()) {
                    Thread.interrupted();
                    throw new TrialFailure("已中断", LimitHitReasons.CANCELLED);
                }
                SequenceStep step = queue.get(index);
                RoutedIntent intent = step.intent();
                RouterClock.assertBefore(deadlineNanos);
                boolean planBound = roundPlan != null && roundPlan.depth() == MaNestedContext.depth();
                // 只观察与本跟踪器同层的串行链：嵌套方案会再次进入本方法，不能把外层计划改乱
                if (planBound && !step.stepKey().isEmpty()) {
                    roundPlan.beginStepAt(step.stepKey());
                }
                // 每步先推本步分块标题；串行下后续 reasoning/tool 自然落进该块，不需要 lane 重推
                if (progress != null && intent.routeLine() != null) {
                    progress.route(intent.routeLine());
                }
                // 多步串行的输入固定为「本步子问 + 前面专家的成文结论」，不看上下文策略开关，
                // 也不把工具 JSON / 父历史灌进去；并行不走本方法。单步交回既有解析。
                String stepModelText = stepModelTextOf(step, userText, prior, outcomes, gatePolicy,
                        handoffMulti, firstModelTextOverride, index);
                boolean isolate;
                if (step.isRework()) {
                    // 补课 / 复检只给结构化缺口与上一轮产出，不允许再吃父历史
                    isolate = true;
                } else if (stepModelText != null) {
                    isolate = true;
                } else {
                    isolate = !runtime.allowParentHistoryWhenSingleOn();
                }
                boolean gateStep = gatePolicy != null && gatePolicy.isGate(intent);
                /*
                 * 除询问与闸门外，名单上的每一位继续往下走时都要一句话结论：设计 / 实现说明交付了什么，
                 * 点评 / 说明交一句总评，否则收口汇总里最后一位会缺席。检查的结论由闸门结果生成，不装这个工具。
                 * 委托目标（目标方案 / 工作流）与 P&E 子在这里不装配 ReAct，工具装不进去，
                 * 也就不要求它们交，免得在这一步误判缺结论停等。单 Agent 不进本轮计划，行为不变。
                 */
                Candidate candidate = intent.candidate();
                boolean reactChild = candidate != null && !candidate.delegatedTarget()
                        && !AgentRunMode.PLAN_AND_EXECUTE.name().equals(
                        candidate.agent() == null ? null : candidate.agent().getRunMode());
                boolean conclusionStep = planBound && !gateStep && reactChild
                        && SchemePlanRoster.requiresMemberConclusion(candidate);
                // 补课 / 复检不能让上一轮残留的选项影响本轮判定；闸门开始前也清一次
                if (gateStep || step.kind() == SequenceKind.REWORK || step.kind() == SequenceKind.MAIN_FIX) {
                    clearCapturedChoice();
                }
                GateResultCapture gateCapture = gateStep ? GateResultCaptureHolder.begin() : null;
                MemberConclusionCapture memberCapture = conclusionStep
                        ? MemberConclusionCaptureHolder.begin() : null;
                ChildOutcome outcome;
                try {
                    outcome = runOneChild(parent, intent, modelUser, userText, userId, sessionId, deadlineNanos,
                            progress, trace, childParent, false, isolate, Thread.currentThread(), stepModelText,
                            null, (step.kind() == SequenceKind.REWORK || step.kind() == SequenceKind.MAIN_FIX)
                                    ? false : leafChoice,
                            pauseScope != null, gateStep, step.isRework(), conclusionStep);
                } catch (MaPauseSignal pause) {
                    /*
                     * 停等不是失败：这条串行链下面的目标方案停住了，信号必须原样穿出去。
                     * 压成占位段会让外层以为「该成员失败」，用户看到一处假错误、且永远等不到续跑。
                     */
                    throw pause;
                } catch (RuntimeException ex) {
                    /*
                     * 用户中断不是「失败继续」：必须原样穿出，让串行循环立即结束。
                     *
                     * 上一版把它和普通失败一起压成占位段，结果被中断的成员被当成已交卷，
                     * 下面还会继续评估交接 / 主纠错，下一位就上场了；补写的「已中断」也和
                     * 占位失败说明叠成两行。这里只对真正的执行失败保留「失败继续」口径。
                     */
                    if (TrialFailure.isCancelled(ex) || Thread.currentThread().isInterrupted()) {
                        log.info("固定串行收到用户中断，立即结束本轮 agentId={} step={}",
                                rootId(parent), step.stepKey());
                        throw ex;
                    }
                    /*
                     * 时限（流式空闲超时 / 墙钟超时）也不是「失败继续」：
                     * 这一位终答已经写不完，继续跑会把它当「已完成」交给检查，甚至再交回一张空白卡。
                     * 已流出的正文保留在卡上，串行在本步停下，由入口按失败收口。
                     */
                    if (TrialFailure.isTimeout(ex)) {
                        /*
                         * 先把计划卡收在真正被打断的这一步：入口拓扑只能拿到 lastStepIndex，
                         * 并行波次里那个值可能是同批最后 begin 的成员，不在这里按 stepKey 定位就会记错人。
                         */
                        if (planBound && !step.stepKey().isEmpty()) {
                            roundPlan.failAt(step.stepKey(), ex);
                        }
                        log.warn("固定串行撞限，立即结束本轮 agentId={} step={} type={} cause={}",
                                rootId(parent), step.stepKey(), ex.getClass().getSimpleName(),
                                CauseDigest.of(ex));
                        throw ex;
                    }
                    // 其余执行失败保留「失败继续」：压成占位段，后续步仍能看到「该步未完成」而不是整条序列中断
                    log.warn("固定串行第 {} 步失败 agentId={} type={} cause={}", index + 1,
                            rootId(parent), ex.getClass().getSimpleName(), CauseDigest.of(ex));
                    outcome = ChildOutcome.failed(intent, TrialFailure.userText(ex, "子 Agent 执行失败"))
                            .withParticipant(viewOf(intent));
                } finally {
                    if (gateStep) {
                        GateResultCaptureHolder.end();
                    }
                    if (conclusionStep) {
                        MemberConclusionCaptureHolder.end();
                    }
                }
                MaGateResult gateResult = gateCapture == null ? null : gateCapture.take();
                MemberConclusion memberLine = memberCapture == null ? null : memberCapture.take();
                /*
                 * 结论工具是首选来源，但检查也可能把「通过：/不通过：」直接写在结论字段或正文开头。
                 * 这种已经写出规范结论的检查不能再当成「没给可执行结论」停等；只认行首前缀与原因，
                 * 不在长文中间捞，也不把任意长文当通过。
                 */
                if (gateResult == null && gateStep && outcome != null && outcome.turn() != null) {
                    String conclusionField = memberLine != null
                            ? memberLine.text() : outcome.turn().getMemberConclusion();
                    MaGateResult textual = GateVerdictText.parse(conclusionField,
                            outcome.turn().getAssistantText());
                    if (textual != null) {
                        gateResult = textual;
                        log.info("闸门文本结论已识别 step={} verdict={}", step.stepKey(), textual.verdict());
                    }
                }
                outcomes.add(outcome);
                /*
                 * 停止可能刚好落在这一位模型返回之后：模型已经正常收卷，但用户已经点了停止。
                 * 此时不能继续走主纠错 / 交接，更不能写出「已完成，交给下一成员」；
                 * 立即按中断收口，本轮结束，下一位不上场。
                 */
                if (Thread.currentThread().isInterrupted()) {
                    Thread.interrupted();
                    throw new TrialFailure("已中断", LimitHitReasons.CANCELLED);
                }
                /*
                 * 成员刚问完：整条串行立即挂起。检测放在 outcome 收集之后、下一步之前，
                 * 保证停等快照里能看到这位成员的完整终稿与身份；并行 / 未开放停等的链传的 scope 为 null，
                 * 不会走到这里，行为与现网一致。
                 */
                boolean pausedAtMember = pauseScope != null && leafChoice && capturedChoice() != null;
                if (!pausedAtMember && gateResult != null && gateResult.displayLine().length() > 0
                        && outcome.turn() != null) {
                    // 检查的展示句由验收结果加原因生成，不另存一篇散文
                    outcome.turn().setMemberConclusion(gateResult.displayLine());
                }
                GateReworkPolicy.Decision gateDecision = null;
                /*
                 * 动态加人触发标记：只有「缺人且继续尝试仍走不下去」的停等才打标
                 * （闸门回修到顶 / 主纠错到顶）；缺结论、理解有误、普通询问都保持空标记。
                 */
                String dynamicAddTrigger = "";
                String dynamicAddReason = "";
                if (!pausedAtMember && gateStep) {
                    int reworks = roundPlan == null ? 0 : roundPlan.reworkCount(step.stepKey());
                    int missingRetries = roundPlan == null ? 0 : roundPlan.missingVerdictCount(step.stepKey());
                    /*
                     * 到顶卡只能用一次：用户在上面点过「让检查再判一次」后，这次复检仍不通过
                     * 不能再弹同一张卡。标记随回修计数落库，续跑不会重新获得这张卡。
                     */
                    boolean capRechecked = roundPlan != null && roundPlan.capRechecked(step.stepKey());
                    gateDecision = gatePolicy.decide(step.stepKey(), gateResult, reworks, missingRetries,
                            capRechecked);
                    if (gateDecision.action() == GateReworkPolicy.Action.CONCLUDE) {
                        /*
                         * 按当前结论收束：不再推选择卡，只把停等坐标交给拓扑落点。
                         * 触发标记照到顶卡同一口径打上；拓扑若还能补人仍先出确认卡，
                         * 补不了（开关关 / 没有可补候选）就用这份结论结束本轮。
                         */
                        dynamicAddTrigger = MaDynamicAddTexts.TRIGGER_GATE_EXHAUSTED;
                        dynamicAddReason = gateResult == null || gateResult.unmet().isEmpty()
                                ? assistantOf(outcome) : String.join("；", gateResult.unmet());
                        List<SequenceStep> remainingSteps = index + 1 < queue.size()
                                ? new ArrayList<>(queue.subList(index + 1, queue.size())) : List.of();
                        MaPauseSignal concluded = buildPlanPauseSnapshot(pauseScope, roundPlan, gatePolicy,
                                pauseRoster != null ? pauseRoster : intents, step, remainingSteps, outcome,
                                gateDecision.choice(), outcomes, sessionId, null,
                                dynamicAddTrigger, dynamicAddReason);
                        // 拓扑只在补人落点读这两个标记；没有选择卡可推，等待行也不会落这一帧
                        concluded.state().setGateCapConsumed(true);
                        concluded.state().setGateConclusion(gateDecision.note());
                        concluded.state().setChoice(null);
                        throw concluded;
                    }
                    if (gateDecision.action() == GateReworkPolicy.Action.PAUSE) {
                        // 缺结论 / 回修到顶：沿用现有选项。需用户但没有问题和选项，也走缺结论卡
                        AgentChoice gateChoice = gateDecision.choice();
                        if (gateChoice == null && "NEED_USER".equals(gateDecision.note())) {
                            AgentChoice asked = capturedChoice();
                            gateChoice = asked != null && asked.usable()
                                    ? asked : GateReworkPolicy.missingChoice(missingRetries);
                        }
                        publishChoice(gateChoice, progress);
                        pausedAtMember = pauseScope != null && leafChoice && capturedChoice() != null;
                        /*
                         * 回修轮次到顶才算「缺人且走不下去」：缺结构化结论 / 需用户确认 /
                         * 缺未满足条件都可以靠补一句结论继续，不触发动态加人。
                         */
                        if (MaDynamicAddTexts.TRIGGER_GATE_EXHAUSTED_NOTE.equals(gateDecision.note())) {
                            dynamicAddTrigger = MaDynamicAddTexts.TRIGGER_GATE_EXHAUSTED;
                            // 原因只带检查列出的未满足条件：补人提示词要的是缺口，不是整篇检查正文
                            dynamicAddReason = gateResult == null || gateResult.unmet().isEmpty()
                                    ? assistantOf(outcome) : String.join("；", gateResult.unmet());
                        }
                        if (!pausedAtMember) {
                            throw new TrialFailure("检查需要用户确认，但当前运行不允许停等");
                        }
                    }
                } else if (!pausedAtMember && conclusionStep && outcome.turn() != null && !outcome.skipped()) {
                    /*
                     * 非闸门成员继续往下走：结论字段空就停在当前这位，不从正文截一句，也不先交给下一位。
                     * 点评 / 说明同样按这条停等，但它不是闸门，不消耗回修次数、也不生成闸门声明。
                     * 工具入参超长或含换行时不会被截成前半段放行，这里同样当成没给出结论。
                     * 文案与检查缺结论分开。已经用选项问了用户的，上面 pausedAtMember 会拦住这里。
                     */
                    if (memberLine == null || !memberLine.present()) {
                        int missingRetries = roundPlan == null ? 0 : roundPlan.missingVerdictCount(step.stepKey());
                        publishChoice(MemberConclusionTexts.missingChoice(labelOf(intent), missingRetries), progress);
                        pausedAtMember = pauseScope != null && leafChoice && capturedChoice() != null;
                        if (!pausedAtMember) {
                            throw new TrialFailure("成员没有给出结论，但当前运行不允许停等");
                        }
                    } else {
                        outcome.turn().setMemberConclusion(memberLine.text());
                    }
                } else if (pausedAtMember && gateStep && gateResult == null) {
                    /*
                     * 检查先用选项问了用户，但还没给结构化结论：先让用户答完这一问，
                     * 绝不能在这里标完成或交给下一位；续跑后仍会走上面的缺结论判定。
                     */
                    log.info("闸门成员先问用户、结论未采集，停在本步补答 gate={}", step.stepKey());
                }
                // 停等中的成员不能先标完成再复活：只有真正跑完的步骤才推进计划 STEP 终态
                /*
                 * 主及时纠错：非闸门成员刚交卷、后面还有名单成员时，让方案主只判一次是否严重偏离。
                 * 成员刚问完、本轮已停等问用户的（pausedAtMember）不再叠一次判断；闸门结论仍由检查
                 * 角色决定，主不评价检查。判定结果只出结构化结论：对齐 → 短交接给下一位；
                 * 偏离 → 交回刚交卷的人；理解有误 / 到顶 → 复用现有 MA 选项卡停等，不自动换人。
                 */
                MaMainNote mainNote = null;
                boolean mainRework = false;
                String mainReason = null;
                /*
                 * 短交接的接收方：队列里还有下一位就用它；单步屏障的队列只有自己时，
                 * 用计划随后释放的那位（handoffNextLabel）兜底，保证屏障里交卷的成员
                 * 打开主纠错后也能出「无严重偏离，交给 X」，而不是静默少一条短句。
                 */
                String handoffLabel = index + 1 < queue.size()
                        ? labelOf(queue.get(index + 1).intent())
                        : (handoffNextLabel == null ? "" : handoffNextLabel.trim());
                if (correction != null && !gateStep && !pausedAtMember
                        && (step.kind() == SequenceKind.NORMAL || step.kind() == SequenceKind.MAIN_FIX)
                        && !SchemePlanRoster.isAskOnly(intent.candidate())
                        && !handoffLabel.isBlank()
                        && outcome.turn() != null && !outcome.skipped()) {
                    // 同一成员已交回次数：与闸门回修分开计，到顶就不再自动打回
                    int mains = roundPlan.mainCorrectionCount(step.stepKey());
                    MaMainVerdict verdict = correction.judge(questionOf(intent, userText), labelOf(intent),
                            assistantOf(outcome));
                    // 每条交接一个稳定 id：直播与回放同形，前一条的思考不会串到后一条
                    String mainId = participantIdOf(MaNestedContext.depth(), MaNestedContext.parentKey(), "main")
                            + "-" + step.stepKey() + "-" + (mains + 1);
                    if (verdict.needUser()) {
                        // 偏离大到可能是任务被理解错：不擅自打回、不换人，先问用户
                        AgentChoice ask = MaMainCorrectionTexts.misunderstoodChoice(labelOf(intent),
                                verdict.reason());
                        pauseAtMainChoice(ask, pauseScope, leafChoice, progress);
                        pausedAtMember = true;
                    } else if (verdict.deviated() && mains >= MASTER_CORRECTION_CAP
                            && !(step.resumePassOnce() && step.kind() == SequenceKind.NORMAL)) {
                        /*
                         * 连续交回到顶仍严重偏离：停下来问用户，不换人、不无限循环。
                         * 例外只有一种：用户已经明确答复后、由续跑入口打上 resumePassOnce 的那一步普通步，
                         * 让这位成员先按用户的话再交一次；之后补偏离仍到顶就照常停问。
                         * 禁止用 index==0 推断——新计划第一位到顶必须停问，中间位置续跑也不能漏放。
                         */
                        AgentChoice ask = MaMainCorrectionTexts.exhaustedChoice(labelOf(intent), mains,
                                verdict.reason());
                        pauseAtMainChoice(ask, pauseScope, leafChoice, progress);
                        pausedAtMember = true;
                        dynamicAddTrigger = MaDynamicAddTexts.TRIGGER_MAIN_EXHAUSTED;
                        dynamicAddReason = verdict.reason();
                    } else if (verdict.deviated()) {
                        mainReason = verdict.reason();
                        mainNote = new MaMainNote(mainId, schemeName,
                                mains == 0 ? MaMainCorrectionTexts.deviationLine(labelOf(intent))
                                        : MaMainCorrectionTexts.deviationAgainLine(labelOf(intent)),
                                verdict.thinking(), verdict.reason());
                        mainRework = true;
                    } else {
                        // 没有严重偏离：只署短交接把名单下一位带上场，不写长审稿、不跳过检查
                        mainNote = new MaMainNote(mainId, schemeName,
                                MaMainCorrectionTexts.alignedLine(handoffLabel),
                                verdict.thinking());
                    }
                    if (mainNote != null) {
                        // 思考挂在短交接下面：直播与回放都先出这条短句，再出判定思考
                        outcome = outcome.withMainNote(mainNote);
                        outcomes.set(outcomes.size() - 1, outcome);
                        emitMainNote(progress, mainNote);
                    }
                }
                if (planBound && !pausedAtMember && !step.stepKey().isEmpty()) {
                    roundPlan.afterStepAt(step.stepKey(), outcome);
                }
                if (pausedAtMember) {
                    if (planBound) {
                        // 剩余队列按 SequenceStep 原样进快照，续跑才能重建补课 / 复检 / 主纠错
                        List<SequenceStep> remainingSteps = index + 1 < queue.size()
                                ? new ArrayList<>(queue.subList(index + 1, queue.size()))
                                : List.of();
                        throw buildPlanPauseSnapshot(pauseScope, roundPlan, gatePolicy,
                                pauseRoster != null ? pauseRoster : intents, step,
                                remainingSteps, outcome, capturedChoice(), outcomes, sessionId, null,
                                dynamicAddTrigger, dynamicAddReason);
                    }
                    throw buildPauseSnapshot(pauseScope, intentsOf(queue), index, outcomes, capturedChoice(), sessionId);
                }
                // 只交接成文结论：展示名不含 route_key；失败步只有一句短说明，不带异常原文和工具 JSON；
                // 产物路径随结论一起交给下一手，工具原始日志 / 思考过程不进交接上下文
                updatePrior(prior, priorIndex, step, outcome, gatePolicy != null);
                /*
                 * 抄一份已完成结果：续跑中途失败时，入口靠它把前面跑完的设计 / 实现 / 检查补落库。
                 * 必须在停等判定之后抄：停等那一轮的成员由快照统一补写，再抄一遍会出现重复段。
                 */
                MaRoundOutcomeJournal.record(outcomes.get(outcomes.size() - 1));
                /*
                 * 补课成员自己没跑出结论（撞限 / 空产出）：降级为这一步的可见失败段，并停止本轮串行。
                 *
                 * <p>为什么不再 throw：抛出去会把前面设计 / 实现 / 检查已经跑完的结果一起丢掉，
                 * 续跑入口只剩一条失败说明，刷新后后半段卡片全没（直播看过、回放看不见）。
                 * 为什么不能继续：下一步是复检，拿空产出只会判成通过，等于把失败伪装成验收通过。
                 * 该步 STEP 已在上方收成 FAILED，outcome 带着失败摘要落成「子 Agent 失败：…」，
                 * 本轮失败收口由续跑入口按 stop 原因统一写 ERROR。
                 */
                if (step.kind() == SequenceKind.REWORK && (outcome.turn() == null || outcome.skipped())) {
                    String reason = "检查不通过后，交付者修复未完成：" + safeOutcomeError(outcome);
                    log.warn("补课未完成，本轮串行就此停止 planId={} step={} cause={}",
                            roundPlan == null ? "" : roundPlan.planId(), step.stepKey(), reason);
                    MaRoundOutcomeJournal.stop(reason);
                    break;
                }
                if (mainRework) {
                    // 主纠错交回：同一 planId 原地把光标退回刚交卷的成员，不重派询问 / 前置步骤
                    SchemeRoundPlanTracker.MainTicket ticket = roundPlan.beginMainCorrection(step.stepKey());
                    if (ticket == null) {
                        throw new TrialFailure("主及时纠错要交回成员，但计划里找不到该成员");
                    }
                    RoutedIntent fixVisit = withRouteLine(intent,
                            MaMainCorrectionTexts.deviationLine(labelOf(intent)));
                    queue.add(index + 1, new SequenceStep(fixVisit, step.stepKey(), SequenceKind.MAIN_FIX,
                            "", step.stepKey(), mainReason == null ? List.of() : List.of(mainReason),
                            assistantOf(outcome), false));
                    log.info("主及时纠错交回 planId={} member={} round={}", roundPlan.planId(),
                            ticket.memberKey(), ticket.round());
                }
                if (gateDecision != null && gateDecision.action() == GateReworkPolicy.Action.REWORK) {
                    if (roundPlan == null) {
                        throw new TrialFailure("检查不通过，但本轮没有可回修的计划");
                    }
                    SchemeRoundPlanTracker.ReworkTicket ticket = roundPlan.beginRework(step.stepKey());
                    RoutedIntent deliverer = ticket == null ? null : gatePolicy.intentOf(ticket.reworkToKey());
                    RoutedIntent gate = ticket == null ? null : gatePolicy.intentOf(ticket.gateKey());
                    if (ticket == null || deliverer == null || gate == null) {
                        // 交回目标无法定位：明确失败，禁止静默空声明后当普通成员假通过
                        String missing = ticket == null ? "计划里没有可交回的交付者"
                                : (deliverer == null
                                ? ("交回目标「" + ticket.reworkToKey() + "」已停用或被移出方案，无法继续检查回修")
                                : ("闸门「" + ticket.gateKey() + "」已停用或被移出方案，无法继续复检"));
                        throw new TrialFailure("检查不通过，但" + missing);
                    }
                    /*
                     * 按当前生效的那份计划继续：交付者修复、计划里排在交付者与闸门之间的成员、
                     * 最后回到同一道检查复检。回放顺序由 {@link PlanReworkReplay} 从当前计划算：
                     * 中间成员即使这一轮更早已上场，也随这次修复再按计划走一遍；交付者之前的步骤不重跑。
                     * 只排除正在跑 / 缺结论的成员；不另插落盘 / 写文件步，需要写文件就由轮到的那位成员自己写。
                     */
                    List<SequenceStep> reworkSteps = reworkReplaySteps(roundPlan, gatePolicy,
                            pauseRoster != null ? pauseRoster : intents, ticket, gateResult,
                            latestOutcome(outcomes, ticket.reworkToKey()), outcome, deliverer, gate,
                            reworkBusyKeys, completedKeysOf(outcomes));
                    mergeReworkSteps(queue, index + 1, reworkSteps);
                    log.info("闸门回修 planId={} gate={} reworkTo={} round={} unmet={} steps={}",
                            roundPlan.planId(), ticket.gateKey(), ticket.reworkToKey(), ticket.round(),
                            gateResult == null ? 0 : gateResult.unmet().size(), reworkSteps.size());
                }
            }
            // 分段执行只把本次新增段交回上层；历史结果已经由调用方掌握
            return new ArrayList<>(outcomes.subList(outcomeBase, outcomes.size()));
        } finally {
            SoleChainHolder.restore(previousSole);
        }
    }

    /**
     * 生成一次闸门回修要接进队列的步骤。
     *
     * <p>顺序就是当前生效的那份计划顺序：交付者修复在前、同一道检查复检在后，
     * 中间带上计划里排在交付者与闸门之间的普通成员。回放顺序由
     * {@link PlanReworkReplay#order} 从计划算出：中间成员即使在这一轮更早的时候已经上场，
     * 也随这次修复再按计划走一遍；交付者之前的步骤不重跑，正在跑 / 缺结论的成员不在这段重派。
     * 计划里定位不到这两步（旧计划 / 名单已改）时退回原来的「修复 + 复检」两步，行为与改前一致。
     *
     * @param roundPlan           本轮计划跟踪器
     * @param gatePolicy          闸门策略（成员池与计划同源）
     * @param roster              当前可定位的完整名单（计划成员都在里面）
     * @param ticket              回修票据（闸门 / 交付者 / 轮次）
     * @param gateResult          本次检查结论；可空
     * @param previousDeliverable 交付者上一版结果；只把缺口给它，不整份重写
     * @param gateOutcome         检查本次结果；复检对照用
     * @param deliverer           交付者意图（已确认可定位）
     * @param gate                闸门意图（已确认可定位）
     * @param busyKeys            正在跑 / 缺结论的成员键；这一段回放里不再重派
     * @param completedKeys       本轮已经交卷的成员键；询问型成员已答过就不再问第二遍
     * @return 与计划顺序一致的步骤；至少两步
     */
    private static List<SequenceStep> reworkReplaySteps(SchemeRoundPlanTracker roundPlan,
                                                        GateReworkPolicy gatePolicy, List<RoutedIntent> roster,
                                                        SchemeRoundPlanTracker.ReworkTicket ticket,
                                                        MaGateResult gateResult, ChildOutcome previousDeliverable,
                                                        ChildOutcome gateOutcome, RoutedIntent deliverer,
                                                        RoutedIntent gate, Set<String> busyKeys,
                                                        Set<String> completedKeys) {
        List<String> unmet = gateResult == null ? List.of() : gateResult.unmet();
        // 补课 / 复检换机械短标题：直播与回放靠它切出同一位成员的又一次上场
        RoutedIntent deliverVisit = withRouteLine(deliverer, GateReworkTexts.reworkLine(labelOf(deliverer)));
        RoutedIntent recheckVisit = withRouteLine(gate, GateReworkTexts.recheckLine(labelOf(gate)));
        List<MaPlanMember> order = PlanReworkReplay.order(roundPlan.plan().members(), ticket.reworkToKey(),
                ticket.gateKey(), busyKeys);
        List<SequenceStep> steps = new ArrayList<>(Math.max(2, order.size()));
        for (MaPlanMember member : order) {
            if (member.key().equals(ticket.reworkToKey())) {
                // previousGateText 存交付者上一版正文：续跑时靠它只补缺口
                steps.add(new SequenceStep(deliverVisit, ticket.reworkToKey(), SequenceKind.REWORK,
                        ticket.gateKey(), ticket.reworkToKey(), unmet, assistantOf(previousDeliverable), false));
                continue;
            }
            if (member.key().equals(ticket.gateKey())) {
                steps.add(new SequenceStep(recheckVisit, ticket.gateKey(), SequenceKind.RECHECK,
                        ticket.gateKey(), ticket.reworkToKey(), unmet, assistantOf(gateOutcome), false));
                continue;
            }
            RoutedIntent intent = planIntentOf(gatePolicy, roster, member.key());
            if (intent == null) {
                // 本轮候选里定位不到这一位（已停用 / 被移出方案）：不凭空造步骤，也不改名单
                continue;
            }
            /*
             * 询问型成员已答过就不再问一遍：这是既有「已有答案不要再问」，
             * 不是给回修另加的例外。没答过、或普通成员 / 另一道检查 / 委托目标，
             * 都按当前计划原位再上场；前置交付变了，它们的输入也随之更新。
             */
            if (SchemePlanRoster.isAskOnly(intent.candidate())
                    && completedKeys.contains(member.key())) {
                continue;
            }
            // 计划里排在交付者与闸门之间的成员：按原位再上场一次，不占回修轮次
            steps.add(normalSequenceStep(intent));
        }
        if (steps.isEmpty()) {
            steps.add(new SequenceStep(deliverVisit, ticket.reworkToKey(), SequenceKind.REWORK, ticket.gateKey(),
                    ticket.reworkToKey(), unmet, assistantOf(previousDeliverable), false));
            steps.add(new SequenceStep(recheckVisit, ticket.gateKey(), SequenceKind.RECHECK, ticket.gateKey(),
                    ticket.reworkToKey(), unmet, assistantOf(gateOutcome), false));
        }
        return steps;
    }

    /**
     * 收集一段执行里已经交卷的成员键。
     *
     * <p>只用于「已答复的询问不再问」：普通成员是否重跑仍由计划回放决定，
     * 不拿这张表当「跑过就跳过」的名单。
     *
     * @param outcomes 已完成结果；可空
     * @return 成员路由键集合
     */
    private static Set<String> completedKeysOf(List<ChildOutcome> outcomes) {
        Set<String> keys = new LinkedHashSet<>();
        if (outcomes == null) {
            return keys;
        }
        for (ChildOutcome outcome : outcomes) {
            if (outcome != null && outcome.key() != null && !outcome.key().isBlank()) {
                keys.add(outcome.key());
            }
        }
        return keys;
    }

    /**
     * 把回放步骤接在当前步之后，并去掉原先排在队尾、但已经按计划顺序回放的同一个成员。
     *
     * <p>为什么必须去重：续跑队列与计划顺序不一定同源（例如停等快照把闸门排在最前、
     * 其余成员按快照顺序跟在后面），同一位成员既在回放里、又在队尾时，不去重就会在一轮里跑两遍。
     * 主纠错步（{@code MAIN_FIX}）保留：它带着自己的偏离原因，不是普通计划步。
     *
     * @param queue    串行队列（原地改写）
     * @param insertAt 插入位置
     * @param replay   计划顺序的回放步骤
     */
    private static void mergeReworkSteps(List<SequenceStep> queue, int insertAt, List<SequenceStep> replay) {
        if (queue == null || replay == null || replay.isEmpty()) {
            return;
        }
        Set<String> replayKeys = new LinkedHashSet<>();
        for (SequenceStep step : replay) {
            if (step != null && !step.stepKey().isEmpty()) {
                replayKeys.add(step.stepKey());
            }
        }
        int head = Math.max(0, Math.min(insertAt, queue.size()));
        List<SequenceStep> merged = new ArrayList<>(queue.size() + replay.size());
        merged.addAll(queue.subList(0, head));
        merged.addAll(replay);
        for (int i = head; i < queue.size(); i++) {
            SequenceStep leftover = queue.get(i);
            if (leftover != null && leftover.kind() != SequenceKind.MAIN_FIX
                    && replayKeys.contains(leftover.stepKey())) {
                continue;
            }
            merged.add(leftover);
        }
        queue.clear();
        queue.addAll(merged);
    }

    /**
     * 串行队列的一步。补课 / 复检插在闸门后面，但仍指向原计划步骤，不新增计划成员。
     *
     * @param intent            该步意图（补课 / 复检会换一条机械短标题）
     * @param stepKey           原计划成员路由键
     * @param kind              普通 / 补课 / 复检 / 主纠错
     * @param gateKey           所属闸门路由键；普通步为空
     * @param delivererKey      被打回的交付者路由键；普通步为空
     * @param unmet             检查列出的未满足条件
     * @param previousGateText  检查上一轮成文结论；复检时用于对照
     * @param resumePassOnce    用户答复后续跑的第一步；主纠错到顶可放行一次，用完即消（插入步不带）
     */
    private record SequenceStep(RoutedIntent intent, String stepKey, SequenceKind kind,
                                String gateKey, String delivererKey, List<String> unmet,
                                String previousGateText, boolean resumePassOnce) {

        private SequenceStep {
            unmet = unmet == null ? List.of() : List.copyOf(unmet);
            previousGateText = previousGateText == null ? "" : previousGateText;
        }

        /**
         * @return true 表示这一步来自闸门回修或主纠错（补课 / 复检 / 主偏离）
         */
        private boolean isRework() {
            return kind != SequenceKind.NORMAL;
        }
    }

    /** 串行队列步骤类型。 */
    private enum SequenceKind {
        /** 原名单步骤 */
        NORMAL,
        /** 检查不通过后交回交付者补课 */
        REWORK,
        /** 补课后回闸门复检 */
        RECHECK,
        /**
         * 缺结论停等后用户选「让检查重新检查」：同一检查再跑一次。
         *
         * <p>不是闸门打回、也不是补课后的复检：不消耗回修次数，输入仍是用户这次答复。
         * 单独成一种步骤，是为了让续跑入口给这次重检一条新的机械路由行，
         * 上一轮停等卡和新结论卡才能分开投影。
         */
        CHECK_RETRY,
        /**
         * 主及时纠错把刚交卷的成员交回补偏离。
         *
         * <p>沿用补课的隔离与「不给父历史」口径，但不是闸门打回：不认闸门、
         * 不占闸门回修次数，补完后由方案主再判一次。
         */
        MAIN_FIX
    }

    /**
     * 按停等快照重建串行队列：步骤类型 / 未满足项 / 上一轮检查文本随 MaPauseMember 恢复。
     *
     * @param intents          续跑意图（与 stepSources 同序）
     * @param stepSources      停等成员快照；空则一律普通步
     * @param resumePassFirst  第一位是否用户答复后的续跑步
     * @return 队列
     */
    private static List<SequenceStep> buildResumeQueue(List<RoutedIntent> intents,
                                                       List<MaPauseMember> stepSources,
                                                       boolean resumePassFirst) {
        List<RoutedIntent> safe = intents == null ? List.of() : intents;
        List<SequenceStep> queue = new ArrayList<>(safe.size());
        for (int i = 0; i < safe.size(); i++) {
            RoutedIntent intent = safe.get(i);
            MaPauseMember source = stepSources != null && i < stepSources.size() ? stepSources.get(i) : null;
            SequenceKind kind = kindOf(source);
            String gateKey = source == null || source.getGateKey() == null ? "" : source.getGateKey().trim();
            String delivererKey = source == null || source.getDelivererKey() == null
                    ? "" : source.getDelivererKey().trim();
            List<String> unmet = source == null || source.getUnmet() == null ? List.of() : source.getUnmet();
            String previous = source == null || source.getPreviousGateText() == null
                    ? "" : source.getPreviousGateText();
            queue.add(new SequenceStep(intent, routeKeyOf(intent), kind, gateKey, delivererKey, unmet,
                    previous, resumePassFirst && i == 0));
        }
        return queue;
    }

    /**
     * 从停等成员快照还原步骤类型；缺字段或非法值按普通步，兼容老等待行。
     *
     * @param source 快照成员；可空
     * @return 步骤类型
     */
    private static SequenceKind kindOf(MaPauseMember source) {
        if (source == null || source.getStepKind() == null || source.getStepKind().isBlank()) {
            return SequenceKind.NORMAL;
        }
        try {
            return SequenceKind.valueOf(source.getStepKind().trim());
        } catch (IllegalArgumentException ex) {
            return SequenceKind.NORMAL;
        }
    }

    /**
     * 把当前 SequenceStep 的类型与输入写进停等成员，续跑才能重建补课 / 复检 / 主纠错。
     *
     * @param member 停等成员
     * @param step   当前步骤；可空
     */
    private static void stampStep(MaPauseMember member, SequenceStep step) {
        if (member == null || step == null) {
            return;
        }
        member.setStepKind(step.kind().name());
        member.setGateKey(step.gateKey());
        member.setDelivererKey(step.delivererKey());
        member.setUnmet(new ArrayList<>(step.unmet()));
        member.setPreviousGateText(step.previousGateText());
    }

    /**
     * 组本步模型输入：普通步沿用原前置摘要；补课 / 复检只给结构化缺口与上一轮产出。
     *
     * @param step                  队列步骤
     * @param userText              用户原文
     * @param prior                 前置摘要
     * @param outcomes              已执行结果（含本次回修的补课产出）
     * @param gatePolicy            闸门策略
     * @param multiHandoff true 表示按「本步问题 + 前置结论」拼输入；false 表示普通单步，沿用既有父历史解析
     * @param firstModelTextOverride 续跑第一位覆盖
     * @param index                 队列下标
     * @return 模型输入；普通单步返回 null（沿用既有父历史解析）
     */
    private static String stepModelTextOf(SequenceStep step, String userText,
                                          List<FixedSequenceContext.PriorStep> prior,
                                          List<ChildOutcome> outcomes, GateReworkPolicy gatePolicy,
                                          boolean multiHandoff, String firstModelTextOverride, int index) {
        if (step.kind() == SequenceKind.REWORK) {
            ChildOutcome before = latestOutcome(outcomes, step.stepKey());
            RoutedIntent gate = gatePolicy == null ? null : gatePolicy.intentOf(step.gateKey());
            // 续跑时本轮 outcomes 还没有上一版：回退快照里的 previousGateText，避免整份重写
            String previous = assistantOf(before);
            if (previous.isBlank()) {
                previous = step.previousGateText();
            }
            return GateReworkTexts.reworkInput(questionOf(step.intent(), userText), previous,
                    labelOf(gate), step.unmet(), artifactsOf(before));
        }
        if (step.kind() == SequenceKind.MAIN_FIX) {
            // 主纠错补偏离：只给任务、上一版交卷与主指出的偏离点，要求保留对的部分、不整份重写
            ChildOutcome before = latestOutcome(outcomes, step.stepKey());
            String previous = assistantOf(before);
            if (previous.isBlank()) {
                previous = step.previousGateText();
            }
            return MaMainCorrectionTexts.fixInput(questionOf(step.intent(), userText), previous,
                    step.unmet());
        }
        if (step.kind() == SequenceKind.RECHECK) {
            ChildOutcome deliverable = latestOutcome(outcomes, step.delivererKey());
            RoutedIntent deliverer = gatePolicy == null ? null : gatePolicy.intentOf(step.delivererKey());
            String patched = assistantOf(deliverable);
            // 复检若紧挨着补课停等后续跑，交付者产出可能还在快照 remaining 之外；无产出时仍带上一轮检查正文与 unmet
            return GateReworkTexts.recheckInput(questionOf(step.intent(), userText), step.previousGateText(),
                    step.unmet(), patched, labelOf(deliverer), artifactsOf(deliverable));
        }
        // 续跑第一位：把「子问 + 询问前终答 + 用户回复」一次交给同一位专家，不再重拼前置摘要
        if (index == 0 && firstModelTextOverride != null && !firstModelTextOverride.isBlank()) {
            return firstModelTextOverride;
        }
        if (multiHandoff) {
            /*
             * 本步的问题基座取 intent.subQuery()：
             * - 固定串行里 sub_query 恒等于用户原问（不做切分）；
             * - 路由后串行里它是判路由切给该子的子问题，不能再拿整段合问。
             */
            return FixedSequenceContext.render(questionOf(step.intent(), userText), prior);
        }
        return null;
    }

    /**
     * 动态加人触发原因裁剪：只留给补人提示词与方案主短句，不把整段检查正文 / 交卷正文塞进去。
     *
     * @param reason 原始原因；可空
     * @return 不超过 200 字的单行摘要
     */
    private static String clipDynamicAddReason(String reason) {
        String text = reason == null ? "" : reason.trim().replaceAll("\\s+", " ");
        if (text.isEmpty()) {
            return "";
        }
        return text.length() <= 200 ? text : text.substring(0, 199) + "…";
    }

    /**
     * 主及时纠错把「任务可能理解有误 / 交回次数到顶」交给用户确认。
     *
     * <p>复用现有 MA 选项卡与停等快照：点选后从同一计划继续，不新开一轮、不重走路由。
     * 当前运行不允许停等时明确失败，不静默吞掉主结论。
     *
     * @param choice   问句与选项
     * @param scope    停等边界；可为空
     * @param leafChoice 本链是否允许成员输出可点询问
     * @param progress 本轮增量出口；可空
     */
    private static void pauseAtMainChoice(AgentChoice choice, MaPauseScope scope, boolean leafChoice,
                                          TrialProgress progress) {
        publishChoice(choice, progress);
        if (scope == null || !leafChoice || capturedChoice() == null) {
            throw new TrialFailure("主及时纠错需要用户确认，但当前运行不允许停等");
        }
    }

    /**
     * 直播侧落一条方案主短交接：身份 + 短句 + 判定思考。
     *
     * <p>顺序与回放一致（身份 → 短句 → 思考）：前端才能把这思考挂在这条短句下面。
     * 每条交接用独立参与者 id，前一条的思考不会被后一条接走。
     *
     * @param progress 增量出口；可空
     * @param note     短交接记录；可空
     */
    static void emitMainNote(TrialProgress progress, MaMainNote note) {
        if (progress == null || note == null || note.line().isBlank()) {
            return;
        }
        ParticipantView who = MaMainCorrection.noteParticipant(note);
        /*
         * 留一条可检索的短句出站记录：手测「开关开着却只看到机械交接」时，
         * 先看这条日志能不能证明判定短句真的发给了直播出口，再决定查前端投影还是查判定。
         * 只写身份、短句与思考长度，不写思考正文。
         */
        log.info("主及时纠错短句出站 participant={} kind={} line={} reasonChars={} reasoningChars={}",
                who.id(), who.kind(), note.line(),
                note.reason() == null ? 0 : note.reason().length(),
                note.reasoning() == null ? 0 : note.reasoning().length());
        /*
         * 这一单元自带身份，不许被外层参与者包装器改挂。
         *
         * <p>短句常常是从外层方案的包装器里发出来的：包装器会在每次转发前先声明「这段是方案的」，
         * 短句帧因此被改挂回方案，随后紧跟的确认卡也继承方案身份。投影按「成员访次 / 短句身份」
         * 认人，两边都对不上就会把卡丢掉——现象正是「直播里名单出来了，名单下面没有确认卡，
         * 刷新回放却有」。这里把「身份 → 短句 → 判定思考 → 终态」整段夹住，
         * 期间任何包装器只转发、不改挂，直播与落库读到的都是这条短句自己的身份。
         */
        NestedAttribution.pin(() -> {
            progress.beginParticipant(who);
            progress.attributeParticipant(who.id());
            // 严重偏离时把判定依据接在短句后面同一路下发：前端按同一段正文渲染在短句下方
            progress.route(note.displayLine());
            if (note.reasoning() != null) {
                // 判定思考是整段收完的，不该按流式跟滚铺开；与汇总结论的思考同一出口
                progress.reasoningPinned(note.reasoning());
            }
            progress.endParticipant(who, "done", null);
        });
    }

    /**
     * 直播侧落一条方案主短交接，并在同一身份下挂它的停等选项。
     *
     * <p>为什么选项要跟短句一起发：动态补人的确认卡问的是「要不要补这位」，
     * 它不是任何成员访次，只能挂在「准备补谁 + 这一版名单」那条短句下面。
     * 两张帧必须在同一个身份单元里写出：短句发完就解开会话身份的话，
     * 紧接着的选项会被外层包装器改挂回方案，投影认不出这条短句，卡就被丢掉
     * （直播没有、刷新却有）。这里把选项并进同一段夹持，直播与刷新回放读同一份位置。
     *
     * @param progress 增量出口；可空
     * @param note     短交接记录；可空
     * @param choice   紧跟短句的停等选项；空表示只发短句
     */
    static void emitMainNote(TrialProgress progress, MaMainNote note, AgentChoice choice) {
        if (choice == null) {
            emitMainNote(progress, note);
            return;
        }
        if (progress == null || note == null || note.line().isBlank()) {
            return;
        }
        ParticipantView who = MaMainCorrection.noteParticipant(note);
        log.info("主及时纠错短句出站 participant={} kind={} line={} reasonChars={} reasoningChars={} choice=1",
                who.id(), who.kind(), note.line(),
                note.reason() == null ? 0 : note.reason().length(),
                note.reasoning() == null ? 0 : note.reasoning().length());
        // 与两参版本同一段夹持：身份 → 短句 → 思考 → 终态 → 选项，全程只转发不改挂
        NestedAttribution.pin(() -> {
            progress.beginParticipant(who);
            progress.attributeParticipant(who.id());
            progress.route(note.displayLine());
            if (note.reasoning() != null) {
                progress.reasoningPinned(note.reasoning());
            }
            progress.endParticipant(who, "done", null);
            /*
             * 选项排在终态之后：投影按帧顺序读时，「短句 → 名单 → 卡」与刷新回放完全一致，
             * 不会因为卡先到、短句后到而在直播里短暂画到别处。
             */
            progress.choice(choice);
        });
    }

    /**
     * 续跑时把已完成的 seedPrior 对回计划成员，后续按成员键原位替换摘要。
     *
     * @param roundPlan 计划跟踪器
     * @param seedPrior 续跑前置摘要
     * @param managed   是否按成员键管理
     * @return 成员键 → prior 下标
     */
    private static Map<String, Integer> seedPriorIndex(SchemeRoundPlanTracker roundPlan,
                                                       List<FixedSequenceContext.PriorStep> seedPrior,
                                                       boolean managed) {
        Map<String, Integer> map = new LinkedHashMap<>();
        if (!managed || roundPlan == null || seedPrior == null || seedPrior.isEmpty()) {
            return map;
        }
        int count = Math.min(seedPrior.size(), roundPlan.plan().size());
        for (int i = 0; i < count; i++) {
            MaPlanMember member = roundPlan.plan().memberAt(i + 1);
            if (member != null) {
                map.putIfAbsent(member.key(), i);
            }
        }
        return map;
    }

    /**
     * 把本步结论写进前置摘要。有计划的链按成员键替换，回修时不会把同一人追加两遍。
     *
     * @param prior       前置摘要
     * @param indexByKey  成员键 → 下标
     * @param step        队列步骤
     * @param outcome     该步结果
     * @param managed     是否按成员键管理
     */
    private static void updatePrior(List<FixedSequenceContext.PriorStep> prior, Map<String, Integer> indexByKey,
                                    SequenceStep step, ChildOutcome outcome, boolean managed) {
        FixedSequenceContext.PriorStep entry = new FixedSequenceContext.PriorStep(
                labelOf(step.intent()), assistantOf(outcome), outcome == null || outcome.turn() == null,
                artifactsOf(outcome));
        if (!managed || step.stepKey().isEmpty()) {
            prior.add(entry);
            return;
        }
        Integer at = indexByKey.get(step.stepKey());
        if (at != null && at >= 0 && at < prior.size()) {
            prior.set(at, entry);
            return;
        }
        indexByKey.put(step.stepKey(), prior.size());
        prior.add(entry);
    }

    /**
     * @param outcomes 已执行结果
     * @param key      成员路由键
     * @return 该成员最后一次结果；没有时 null
     */
    private static ChildOutcome latestOutcome(List<ChildOutcome> outcomes, String key) {
        if (outcomes == null || key == null || key.isBlank()) {
            return null;
        }
        for (int i = outcomes.size() - 1; i >= 0; i--) {
            ChildOutcome outcome = outcomes.get(i);
            if (outcome != null && key.equals(outcome.key())) {
                return outcome;
            }
        }
        return null;
    }

    /**
     * @param outcome 成员结果
     * @return 成文结论；没有时为空串
     */
    private static String assistantOf(ChildOutcome outcome) {
        return outcome == null || outcome.turn() == null ? "" : outcome.turn().getAssistantText();
    }

    /**
     * @param outcome 成员结果
     * @return 可读失败说明
     */
    private static String safeOutcomeError(ChildOutcome outcome) {
        if (outcome == null) {
            return "无结果";
        }
        return outcome.error() == null || outcome.error().isBlank() ? "无成文结论" : outcome.error();
    }

    /**
     * @param intent 成员意图
     * @return 展示名；缺失时为空串
     */
    private static String labelOf(RoutedIntent intent) {
        if (intent == null || intent.candidate() == null || intent.candidate().agent() == null) {
            return "";
        }
        return RouterTexts.childLabel(intent.candidate().agent());
    }

    /**
     * @param intent   成员意图
     * @param userText 用户原文
     * @return 本步问题基座
     */
    private static String questionOf(RoutedIntent intent, String userText) {
        return intent == null || intent.subQuery() == null || intent.subQuery().isBlank()
                ? userText : intent.subQuery();
    }

    /**
     * 给补课 / 复检换一条机械短标题：直播与回放都靠它切出同一位成员的第二次上场，
     * 文案本身不渲染成「路由 / 派发」。
     *
     * @param intent 原意图
     * @param line   短标题
     * @return 新意图
     */
    private static RoutedIntent withRouteLine(RoutedIntent intent, String line) {
        return new RoutedIntent(intent.candidate(), intent.subQuery(), intent.reason(), line,
                intent.continuesPrevious());
    }

    /**
     * @param queue 串行队列
     * @return 与队列同序的意图
     */
    private static List<RoutedIntent> intentsOf(List<SequenceStep> queue) {
        List<RoutedIntent> intents = new ArrayList<>(queue.size());
        for (SequenceStep step : queue) {
            intents.add(step.intent());
        }
        return intents;
    }

    /**
     * 把平台生成的停等选项写进本轮采集槽，并当场推进直播。
     *
     * <p>为什么不能只写采集槽：直播里的 choice 帧此前只来自成员叶子那条
     * {@code ReActTrialExecutor.settleChoice}；闸门停等 / 缺结论 / 主纠错到顶走的是本方法，
     * 于是平台选项在运行中根本看不到，只能等落库后的收尾合并补插——锚点又会落在更早的
     * 同名检查卡后面，看起来「选项卡事后插到上面」。这里在产生的这一刻就推一帧，
     * 位置紧跟当前访次；落库仍由 {@code pauseRun} 统一写，直播与回放各一份、顺序一致。
     *
     * @param choice   问句与选项；为空时不动
     * @param progress 本轮增量出口；可空（同步 / 窄测）
     */
    private static void publishChoice(AgentChoice choice, TrialProgress progress) {
        if (choice == null) {
            return;
        }
        ChoiceCapture capture = ChoiceCaptureHolder.current();
        if (capture != null) {
            capture.accept(choice);
        }
        /*
         * 统一按「等待用户」推送：这三条路径产生选项后必然停等（补人成功时会 choiceRetract）。
         * 不标 waiting 的话前端不会把下一句当回复，卡片也点不动。
         */
        if (progress != null) {
            progress.choice(choice.awaiting());
        }
    }

    /**
     * 清掉上一轮残留的选项：补课 / 复检开始前必须清，否则会把旧选项误判成本轮发问。
     */
    private static void clearCapturedChoice() {
        ChoiceCapture capture = ChoiceCaptureHolder.current();
        if (capture != null) {
            capture.clear();
        }
    }

    /**
     * 按成员路由键定位计划成员意图。
     *
     * <p>闸门策略带着名单时优先用它；没有闸门声明（{@code gatePolicy} 为空）时回落到本次
     * 执行的完整名单。主及时纠错与闸门无关，停等快照不能因为「没有闸门」就缺成员或丢计数。
     *
     * @param gatePolicy 闸门策略；可空
     * @param roster     本次执行的完整名单；可空
     * @param key        成员路由键
     * @return 成员意图；两处都定位不到时 null
     */
    private static RoutedIntent planIntentOf(GateReworkPolicy gatePolicy, List<RoutedIntent> roster, String key) {
        RoutedIntent fromPolicy = gatePolicy == null ? null : gatePolicy.intentOf(key);
        if (fromPolicy != null) {
            return fromPolicy;
        }
        if (roster == null || key == null || key.isBlank()) {
            return null;
        }
        String wanted = key.trim();
        for (RoutedIntent intent : roster) {
            if (intent != null && wanted.equals(routeKeyOf(intent))) {
                return intent;
            }
        }
        return null;
    }

    /**
     * 本轮计划路径的停等快照：步骤类型、闸门次数、门禁声明一并写入。
     *
     * <p>主及时纠错与闸门无关：没有闸门声明时也要能落这份快照（{@code main_reworks_json} /
     * 开关锁定 / 同一 planId 不能丢），因此成员定位不能只依赖 {@link GateReworkPolicy}。
     *
     * @param scope          停等边界
     * @param roundPlan      本轮计划跟踪器
     * @param gatePolicy     闸门策略（与计划声明同一份）；没有闸门时可为空
     * @param roster         本次执行的完整名单（与 intents 同源）；闸门策略没覆盖到成员时按它兜底
     * @param pausedStep     当前停住的队列步骤（含类型与补课输入）
     * @param remainingSteps 队列里尚未执行的步骤
     * @param pausedOutcome  停住成员的结果
     * @param choice         问句与选项
     * @param outcomes       已执行结果
     * @param sessionId      会话
     * @return 控制流信号
     */
    private static MaPauseSignal buildPlanPauseSnapshot(MaPauseScope scope, SchemeRoundPlanTracker roundPlan,
                                                        GateReworkPolicy gatePolicy, List<RoutedIntent> roster,
                                                        SequenceStep pausedStep,
                                                        List<SequenceStep> remainingSteps,
                                                        ChildOutcome pausedOutcome, AgentChoice choice,
                                                        List<ChildOutcome> outcomes, long sessionId) {
        return buildPlanPauseSnapshot(scope, roundPlan, gatePolicy, roster, pausedStep, remainingSteps,
                pausedOutcome, choice, outcomes, sessionId, null);
    }

    /**
     * 同 {@link #buildPlanPauseSnapshot(MaPauseScope, SchemeRoundPlanTracker, GateReworkPolicy,
     * List, SequenceStep, List, ChildOutcome, AgentChoice, List, long)}；
     * 并行波次停等时额外带上「已真正完成」的成员键，避免把同批未完成 / 缺结论的成员误记成 done。
     *
     * @param completedKeys 已真正完成的成员键；空表示按 outcomes 反推（串行链沿用旧口径）
     */
    private static MaPauseSignal buildPlanPauseSnapshot(MaPauseScope scope, SchemeRoundPlanTracker roundPlan,
                                                        GateReworkPolicy gatePolicy, List<RoutedIntent> roster,
                                                        SequenceStep pausedStep,
                                                        List<SequenceStep> remainingSteps,
                                                        ChildOutcome pausedOutcome, AgentChoice choice,
                                                        List<ChildOutcome> outcomes, long sessionId,
                                                        Set<String> completedKeys) {
        return buildPlanPauseSnapshot(scope, roundPlan, gatePolicy, roster, pausedStep, remainingSteps,
                pausedOutcome, choice, outcomes, sessionId, completedKeys, "", "");
    }

    /**
     * 同 {@link #buildPlanPauseSnapshot(MaPauseScope, SchemeRoundPlanTracker, GateReworkPolicy,
     * List, SequenceStep, List, ChildOutcome, AgentChoice, List, long, Set)}；
     * 额外带上「动态加人」的触发标记：只有闸门回修到顶 / 主纠错到顶这类「缺人且走不下去」
     * 的停等才打标，拓扑据此在落定点尝试补人；其余停等（缺结论 / 理解有误）保持空标记。
     *
     * @param dynamicAddTrigger 触发类型；空表示本次停等不尝试补人
     * @param dynamicAddReason  触发原因摘要（已脱敏）；只进补人提示词与短句
     */
    private static MaPauseSignal buildPlanPauseSnapshot(MaPauseScope scope, SchemeRoundPlanTracker roundPlan,
                                                        GateReworkPolicy gatePolicy, List<RoutedIntent> roster,
                                                        SequenceStep pausedStep,
                                                        List<SequenceStep> remainingSteps,
                                                        ChildOutcome pausedOutcome, AgentChoice choice,
                                                        List<ChildOutcome> outcomes, long sessionId,
                                                        Set<String> completedKeys,
                                                        String dynamicAddTrigger, String dynamicAddReason) {
        String pausedKey = pausedStep.stepKey();
        MaPauseSnapshot state = baseSnapshot(scope, sessionId);
        List<MaPauseMember> done = new ArrayList<>(scope.seedDone());
        Set<String> doneKeys = new LinkedHashSet<>();
        for (MaPauseMember member : done) {
            addKey(doneKeys, member.getRouteKey());
        }
        int pausedPlanIndex = roundPlan.stepIndexOf(pausedKey);
        /*
         * 并行波次可能让「计划序号在停等成员之后」的独立步骤先完成，
         * 因此 done 不能只扫停等位之前：按计划顺序扫全表，只收真正完成的成员。
         */
        for (int i = 1; i <= roundPlan.plan().size(); i++) {
            MaPlanMember member = roundPlan.plan().memberAt(i);
            if (member == null || i == pausedPlanIndex || doneKeys.contains(member.key())) {
                continue;
            }
            boolean completed = completedKeys == null
                    ? latestOutcome(outcomes, member.key()) != null
                    : completedKeys.contains(member.key());
            if (!completed) {
                continue;
            }
            ChildOutcome outcome = latestOutcome(outcomes, member.key());
            RoutedIntent intent = planIntentOf(gatePolicy, roster, member.key());
            if (outcome == null || intent == null) {
                continue;
            }
            done.add(pauseMemberOf(outcome, intent));
            doneKeys.add(member.key());
        }
        state.setDone(done);
        stampPlanIndexes(roundPlan, done);
        state.setSeedDoneSize(scope.seedDone().size());
        RoutedIntent pausedIntent = pausedStep.intent() != null
                ? pausedStep.intent() : planIntentOf(gatePolicy, roster, pausedKey);
        MaPauseMember paused = pauseMemberOf(pausedOutcome, pausedIntent);
        // 补课 / 复检 / 主纠错的类型与输入必须随 paused 落库，续跑不能一律建成普通步
        stampStep(paused, pausedStep);
        stampPlanIndex(roundPlan, paused);
        state.setPausedMember(paused);
        state.setPausedAnswer(assistantOf(pausedOutcome));
        // 动态加人触发标记：只在缺人且继续尝试仍走不下去的停等打标，普通询问不打标
        state.setMaDynamicAddTrigger(dynamicAddTrigger == null ? "" : dynamicAddTrigger.trim());
        state.setMaDynamicAddReason(clipDynamicAddReason(dynamicAddReason));
        state.setChoice(choice.awaiting());
        /*
         * 剩余队列优先按 SequenceStep 写入：复检、后续补课与主纠错不能丢。
         * 队列里没有、但计划里仍排在后面的普通成员再补上，避免名单缩水。
         */
        Set<String> remainingKeys = new LinkedHashSet<>();
        List<MaPauseMember> remaining = new ArrayList<>();
        if (remainingSteps != null) {
            for (SequenceStep next : remainingSteps) {
                if (next == null || next.intent() == null) {
                    continue;
                }
                MaPauseMember member = pauseMemberOf(next.intent());
                stampStep(member, next);
                remaining.add(member);
                addKey(remainingKeys, next.stepKey());
                addKey(remainingKeys, routeKeyOf(next.intent()));
            }
        }
        Set<String> skippedKeys = new LinkedHashSet<>();
        for (MaPauseMember skip : scope.skipped()) {
            addKey(skippedKeys, skip.getRouteKey());
        }
        /*
         * 剩余队列就是「当前计划里还没完成的步骤」，不按停等位置截断：
         * 闸门回修会按计划顺序把排在它前面、还没上场的成员一起带上，
         * 停等落在这里时若只从停等位置往后收，这些人续跑就再也不会出现。
         * 已完成的成员不进剩余队列，续跑不会重跑他们已经跑过的步骤。
         */
        for (int i = 1; i <= roundPlan.plan().size(); i++) {
            if (i == pausedPlanIndex) {
                continue;
            }
            MaPlanMember member = roundPlan.plan().memberAt(i);
            if (member == null || skippedKeys.contains(member.key())
                    || remainingKeys.contains(member.key()) || doneKeys.contains(member.key())) {
                continue;
            }
            RoutedIntent intent = planIntentOf(gatePolicy, roster, member.key());
            if (intent != null) {
                remaining.add(pauseMemberOf(intent));
                remainingKeys.add(member.key());
            }
        }
        state.setRemaining(remaining);
        stampPlanIndexes(roundPlan, remaining);
        /*
         * 按计划步序号重排：续跑第一步应当是当前计划里排在最前、还没完成的步骤，
         * 而不是「先入队的那条」。稳定排序保证同一步上的修复 / 复检仍保持先修复后复检。
         */
        remaining.sort(Comparator.comparingInt(member -> member.getPlanIndex() == null
                ? Integer.MAX_VALUE : member.getPlanIndex()));
        Set<String> written = new LinkedHashSet<>(scope.writtenKeys());
        for (MaPauseMember member : done) {
            addKey(written, member.getRouteKey());
        }
        addKey(written, paused.getRouteKey());
        for (MaPauseMember skip : scope.skipped()) {
            addKey(written, skip.getRouteKey());
        }
        state.setWrittenKeys(written);
        // 回修计数随快照落库：续跑恢复后，到顶的闸门不会重新获得自动打回次数
        state.setGateReworks(roundPlan.reworkCounts());
        // 主纠错次数单独落库；续跑恢复后不会无限交回同一位成员
        state.setMainReworks(roundPlan.mainCorrectionCounts());
        // 缺结论重试次数随快照落库：避免每次续跑又能空转「重新检查」
        state.setGateMissingRetries(roundPlan.missingVerdictCounts());
        // 本轮开关的生效值锁定在这里：停等期间改方案配置不影响续跑行为
        state.setMaMainCorrection(roundPlan.maMainCorrectionOn());
        // 门禁声明锁定进快照：续跑按这一份恢复，不因已完成成员停用而清空
        state.setPlanGates(new ArrayList<>(roundPlan.gates() == null ? List.of() : roundPlan.gates()));
        return new MaPauseSignal(state);
    }

    /**
     * 停等快照的公共字段：方案 / 层级 / 用户原文 / 计划坐标。
     *
     * @param scope     停等边界
     * @param sessionId 会话
     * @return 已填公共字段的快照
     */
    private static MaPauseSnapshot baseSnapshot(MaPauseScope scope, long sessionId) {
        MaPauseSnapshot state = new MaPauseSnapshot();
        state.setSessionId(sessionId);
        state.setMaDefId(scope.maDefId());
        state.setSchemeName(scope.schemeName());
        state.setTemplate(scope.template());
        state.setDepth(scope.depth());
        state.setParentKey(scope.parentKey());
        state.setUserText(scope.userText());
        state.setModelUser(scope.modelUser());
        state.setGateway(scope.gateway());
        state.setJudgeReasoning(scope.judgeReasoning());
        state.setDecisionBlock(scope.decisionBlock());
        // 计划 id / 版本随停等快照落库：续跑沿用同一张计划卡，不另开时间线
        state.setMaPlanId(scope.planId());
        state.setMaPlanVersion(scope.planVersion());
        // 续跑沿用同一张计划卡的多路 / 单列口径，旧等待行缺省为 false
        SchemeRoundPlanTracker currentPlan = MaRoundPlanScope.current();
        state.setMaPlanDependencyDispatch(currentPlan != null && currentPlan.plan().dependencyDispatch());
        state.setSkipped(scope.skipped());
        state.setPreWrittenKeys(scope.writtenKeys());
        return state;
    }

    /**
     * 当前请求里模型产出的可点询问。没有开启捕获（调试 / 并行 / 嵌套）时为空。
     *
     * @return 捕获到的选项；没有时为空
     */
    private static AgentChoice capturedChoice() {
        ChoiceCapture capture = ChoiceCaptureHolder.current();
        return capture == null ? null : capture.choice();
    }

    /**
     * 把「停在第 index 位」打包成可恢复快照。
     *
     * <p>done 只放**已经跑完**的成员（含 seedDone），paused 单独放当前询问者；
     * writtenKeys 记录本次停等之后视为已写身份 / 路由的键，续跑时据此避免重复 begin。
     *
     * @param scope     停等边界
     * @param intents   本轮串行意图（含续跑时已跑完的前缀）
     * @param index     停在 intents 的哪一位
     * @param outcomes  与 intents 同序的已执行结果（至少到 index）
     * @param choice    模型给出的问句与选项
     * @param sessionId 会话
     * @return 控制流信号
     */
    private static MaPauseSignal buildPauseSnapshot(MaPauseScope scope, List<RoutedIntent> intents, int index,
                                                    List<ChildOutcome> outcomes, AgentChoice choice,
                                                    long sessionId) {
        MaPauseSnapshot state = new MaPauseSnapshot();
        state.setSessionId(sessionId);
        state.setMaDefId(scope.maDefId());
        state.setSchemeName(scope.schemeName());
        state.setTemplate(scope.template());
        state.setDepth(scope.depth());
        state.setParentKey(scope.parentKey());
        state.setUserText(scope.userText());
        state.setModelUser(scope.modelUser());
        state.setGateway(scope.gateway());
        state.setJudgeReasoning(scope.judgeReasoning());
        state.setDecisionBlock(scope.decisionBlock());
        // 计划 id / 版本随停等快照落库：续跑沿用同一张计划卡，不另开时间线
        state.setMaPlanId(scope.planId());
        state.setMaPlanVersion(scope.planVersion());
        // 续跑沿用同一张计划卡的多路 / 单列口径，旧等待行缺省为 false
        SchemeRoundPlanTracker currentPlan = MaRoundPlanScope.current();
        state.setMaPlanDependencyDispatch(currentPlan != null && currentPlan.plan().dependencyDispatch());
        state.setSkipped(scope.skipped());
        state.setPreWrittenKeys(scope.writtenKeys());
        List<MaPauseMember> done = new ArrayList<>(scope.seedDone());
        // 前缀这一段在上一轮停等时已经写过，再次停等只作续跑摘要，不重复补事件
        state.setSeedDoneSize(done.size());
        // 本次续跑里已经完成的成员（paused 之前）也要进 done，续跑时作为前置摘要与本轮拼接稿
        for (int i = 0; i < index && i < outcomes.size(); i++) {
            done.add(pauseMemberOf(outcomes.get(i), intents.get(i)));
        }
        state.setDone(done);
        MaPauseMember paused = pauseMemberOf(outcomes.get(index), intents.get(index));
        state.setPausedMember(paused);
        state.setPausedAnswer(outcomes.get(index).turn() == null
                ? "" : outcomes.get(index).turn().getAssistantText());
        state.setChoice(choice.awaiting());
        List<MaPauseMember> remaining = new ArrayList<>();
        for (int i = index + 1; i < intents.size(); i++) {
            remaining.add(pauseMemberOf(intents.get(i)));
        }
        state.setRemaining(remaining);
        // 本次停等之后：已完成 + 当前询问者 + 已跳过 + 本次之前已写，都视为已写身份 / 路由
        Set<String> written = new LinkedHashSet<>(scope.writtenKeys());
        for (MaPauseMember member : done) {
            addKey(written, member.getRouteKey());
        }
        addKey(written, paused.getRouteKey());
        for (MaPauseMember skip : scope.skipped()) {
            addKey(written, skip.getRouteKey());
        }
        state.setWrittenKeys(written);
        return new MaPauseSignal(state);
    }

    /**
     * 已执行成员 → 停等快照成员。
     *
     * @param outcome 成员结果
     * @param intent  成员意图
     * @return 快照成员
     */
    private static MaPauseMember pauseMemberOf(ChildOutcome outcome, RoutedIntent intent) {
        MaPauseMember member = pauseMemberOf(intent);
        if (outcome == null) {
            return member;
        }
        member.setAnswer(outcome.turn() == null ? null : outcome.turn().getAssistantText());
        member.setError(outcome.error());
        member.setFailed(!outcome.skipped() && outcome.turn() == null);
        member.setSkipped(outcome.skipped());
        member.setTurn(outcome.turn());
        member.setReasoning(outcome.reasoning());
        member.setWorkflow(outcome.workflow());
        member.setChildren(outcome.children());
        member.setConclusionName(outcome.conclusionName());
        member.setConclusionReasoning(outcome.conclusionReasoning());
        // 主纠错的短句与判定思考一并进快照：停等时补写事件才带得出来，刷新 / 回放不丢
        member.setMainNote(outcome.mainNote());
        return member;
    }

    /**
     * 只有路由信息的成员（未执行 / 已跳过）。
     *
     * @param intent 成员意图
     * @return 快照成员
     */
    private static MaPauseMember pauseMemberOf(RoutedIntent intent) {
        MaPauseMember member = new MaPauseMember();
        ParticipantView participant = participantOf(intent, intent.candidate());
        member.setRouteKey(intent.candidate().route().getRouteKey());
        member.setParticipantId(participant.id());
        member.setParticipantName(participant.name());
        member.setParticipantKind(participant.kind());
        member.setParticipantDepth(participant.depth());
        member.setSubQuery(intent.subQuery());
        member.setReason(intent.reason());
        member.setRouteLine(intent.routeLine());
        return member;
    }

    /**
     * 供编排层为「超限已跳过」成员构造同一个快照结构。
     *
     * @param intent 已跳过成员意图
     * @return 快照成员（skipped=true，无 turn）
     */
    public static MaPauseMember pauseMemberOfSkipped(RoutedIntent intent) {
        MaPauseMember member = pauseMemberOf(intent);
        member.setSkipped(true);
        member.setError(intent.routeLine());
        return member;
    }

    /**
     * 给停等成员标上原计划步序号，供续跑按计划顺序重排；不在计划里的成员跳过。
     *
     * @param roundPlan 本轮计划跟踪器
     * @param members   快照成员
     */
    private static void stampPlanIndexes(SchemeRoundPlanTracker roundPlan, List<MaPauseMember> members) {
        if (members == null || members.isEmpty()) {
            return;
        }
        for (MaPauseMember member : members) {
            stampPlanIndex(roundPlan, member);
        }
    }

    /**
     * 给单个停等成员标上原计划步序号与直接依赖；找不到时保持空，老快照行为不变。
     *
     * <p>依赖必须随快照落库：续跑会用这份成员表重建计划帧，缺 dependsOn 时前端算路会
     * 从两路塌成一段主轴，交接句按「上一条消息」串到另一条线路。计划里没有这位成员
     * （老快照 / 脏数据）时保持原值，不在这里猜。
     *
     * @param roundPlan 本轮计划跟踪器
     * @param member    快照成员
     */
    private static void stampPlanIndex(SchemeRoundPlanTracker roundPlan, MaPauseMember member) {
        if (roundPlan == null || member == null || member.getRouteKey() == null) {
            return;
        }
        int index = roundPlan.stepIndexOf(member.getRouteKey());
        if (index > 0) {
            member.setPlanIndex(index);
        }
        // 同一 route_key 在计划里的直接前置；空依赖成员保持空数组
        MaPlanMember planMember = roundPlan.plan().memberAt(index);
        if (planMember != null && planMember.dependsOn() != null && !planMember.dependsOn().isEmpty()) {
            member.setDependsOn(new ArrayList<>(planMember.dependsOn()));
        }
    }

    /**
     * 只收非空路由键；空键不参与去重（否则所有无名成员会被当成同一位）。
     *
     * @param keys 集合
     * @param key  路由键
     */
    private static void addKey(Set<String> keys, String key) {
        if (key != null && !key.isBlank()) {
            keys.add(key.trim());
        }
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
    private ChildOutcome runOneChildCaptured(AgentDef parent, RoutedIntent intent, String modelUser,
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
    private ChildOutcome runOneChildCaptured(AgentDef parent, RoutedIntent intent, String modelUser,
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
        ScratchContext.bindOwner(scratchOwner(intent));
        /*
         * 参与者身份与已包装的出口必须活到 catch：失败 / 中止也要给这条 begin 收口。
         *
         * <p>身份在进入 try 之前就算好：墙钟超时可能在「推完本步路由行、还没开始跑」之间触发，
         * 若那时 self 仍是 null，catch 里收不了口，页面就会留下一张只有头像和名称、一直转的空白卡。
         */
        Candidate hit = intent.candidate();
        ParticipantView self = hit == null ? null : participantOf(intent, hit);
        TrialProgress childProgress = null;
        try {
            // 本轮入口预处理素材（识图 / 抽字 / 转写）。没有预处理的轮次为空串，下面各处的行为与原来逐字一致
            String material = EntryMaterialHolder.current();
            // 多意图：仅 sub_query；单意图：可保留父历史前缀。span 展示一律只用 sub_query
            // 素材单独传进去：sub_query 常是判路由写的一句概述，不能让票面跟着被替换掉
            ChildSubQueryInput.Result childInput = modelTextOverride != null
                    ? new ChildSubQueryInput.Result(
                            ChildSubQueryInput.matchText(modelTextOverride, material), intent.subQuery(), false)
                    : ChildSubQueryInput.resolve(modelUser, userText, intent.subQuery(), isolateChild, material);
            // 串行交接已经把「子问 + 前置结论」拼进 modelTextOverride。
            // 方案 / 工作流目标不走 ReAct 的 modelText，必须把这份文本当成它们的用户问题，否则下一位方案仍只看见原问。
            // 多意图 / 一条消息多问时（isolateChild=true）每个目标只吃自己的子问：
            // 把整条消息交给方案或工作流，会让它们把别的问题也一并处理（等于第二问串味）。
            String handedUser = modelTextOverride != null && !modelTextOverride.isBlank()
                    ? modelTextOverride
                    : (isolateChild ? childInput.modelText() : userText);
            String handedModel = modelTextOverride != null && !modelTextOverride.isBlank()
                    ? modelTextOverride
                    : (isolateChild ? childInput.modelText() : modelUser);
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
                            : participantBound(schemeBase, selfView, childRouteLine, waitingChoice);
                    // 路由行只推一次，并且从本方案自己的包装器出去：
                    // 外层若再包着别的方案，不会把这条改挂回去。
                    TrialProgress routeOutlet = childProgressView != null ? childProgressView : progress;
                    routeOutlet.route(childRouteLine);
                } else {
                    childProgressView = participantBound(progress, selfView, childRouteLine, waitingChoice);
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
        String routeKey = routeKeyOf(intent);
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

    /**
     * 子 AGENT 挂点：只认父是本层 ROUTE 的那条 LLM；没有则退回本层 ROUTE。
     * 不读 trace 上「最近一条 LLM」——嵌套或并行外壳会把它改成别的层的模型步。
     *
     * @param trace     当前埋点；可空
     * @param routeSpan 本层 ROUTE 行 id；可空
     * @return 非根挂点；trace/route 皆空时为 null
     */
    public static Long childAgentParent(ObsTraceScope trace, Long routeSpan) {
        if (trace != null && routeSpan != null) {
            Long judgeLlm = trace.llmUnder(routeSpan);
            if (judgeLlm != null) {
                return judgeLlm;
            }
        }
        return routeSpan;
    }

    /**
     * 只取消本方法提交的任务；已完成的不动，池本身归容器所有。
     *
     * @param futures 本次提交的任务
     */
    private static void cancelPending(List<Future<ChildOutcome>> futures) {
        for (Future<ChildOutcome> future : futures) {
            if (future != null && !future.isDone()) {
                future.cancel(true);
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
     * 一位成员交给下一手的产物路径：只取文件名，不带工作区绝对路径、工具入参或结果原文。
     *
     * @param outcome 成员结果；可空
     * @return 产物文件名列表；没有产物时为空列表
     */
    private static List<String> artifactsOf(ChildOutcome outcome) {
        if (outcome == null || outcome.turn() == null || outcome.turn().getFiles() == null) {
            return List.of();
        }
        return outcome.turn().getFiles().stream()
                .map(file -> file == null || file.fileName() == null ? "" : file.fileName().trim())
                .filter(name -> !name.isEmpty())
                .distinct()
                .toList();
    }

    /**
     * @param intent 子意图
     * @return route_key；缺失为空串
     */
    private static String routeKeyOf(RoutedIntent intent) {
        String key = intent.candidate().route().getRouteKey();
        return key == null ? "" : key.trim();
    }

    /**
     * 共享草稿区的写入归属：route_key 优先，评审环等无 key 场景退子 Agent 名。
     *
     * <p>只用于「冲突时告诉模型是谁先写的」与 obs，不参与键名拼接——
     * 用户 key 就是全局的本轮键，不做按 route 的命名空间前缀。
     *
     * @param intent 子意图
     * @return 非空归属标签；极端情况下退空串
     */
    private static String scratchOwner(RoutedIntent intent) {
        String key = routeKeyOf(intent);
        if (!key.isBlank()) {
            return key;
        }
        AgentDef agent = intent.candidate().agent();
        return agent == null || agent.getName() == null ? "" : agent.getName();
    }

    /**
     * 为并行线路生成作用域。没有外层运行作用域时返回 null，保持旧路径不变；
     * 线路号按服务端派工顺序从 1 开始，成员键只进清单署名，不进目录。
     *
     * <p>已经在线路里（内层方案 / 子编排）：成员与这条线共用目录，不再叠一层 lane-，
     * 否则内层成员的 lane-N 会和外层的 lane-N 撞在同一个运行根下。
     *
     * @param laneIndex 1..N
     * @param intent    子意图
     * @return 线路作用域；无外层作用域时为空
     */
    private static WorkspaceScope laneScope(int laneIndex, RoutedIntent intent) {
        return laneScope(laneIndex, intent == null ? "" : scratchOwner(intent));
    }

    /**
     * 线路作用域重载：线路号与署名由 {@link PlanLaneAssignment} 统一给出，
     * 同一线路上的后续成员拿到的链键与开线成员完全一致，播种基线 / 结算记录不会分裂。
     *
     * @param laneIndex 1..N；≤0 表示不拆线
     * @param memberKey 线路署名（开线成员的草稿归属）
     * @return 线路作用域；无外层作用域或已在线路内时保持当前作用域
     */
    private static WorkspaceScope laneScope(int laneIndex, String memberKey) {
        WorkspaceScope scope = WorkspaceScopeContext.current();
        if (scope == null || laneIndex <= 0) {
            return scope;
        }
        if (scope.parallelLane()) {
            return scope;
        }
        return scope.lane(laneIndex, memberKey);
    }

    /**
     * 并行线路播种：用户原话 + 本条子问 + 入口素材作为命中文本。
     * 没有装配播种服务（窄测 / 旧装配）时直接跳过。
     *
     * @param lane     线路作用域
     * @param userText 用户原文
     * @param intent   本条线意图
     * @param material 入口素材
     */
    private void seedParallelLane(WorkspaceScope lane, String userText, RoutedIntent intent, String material) {
        if (workspaceSeed == null || lane == null) {
            return;
        }
        workspaceSeed.seedLane(lane, joinHints(userText, intent == null ? null : intent.subQuery(), material), null);
    }

    /**
     * 方案成员播种：本条任务 + 用户原话 + 入口素材命中会话文件；
     * 直接依赖的成员已跑完，把它的产物从上游线路拷进本线路，依赖不再靠共享目录暗中传递。
     *
     * @param lane    本成员线路
     * @param member  计划成员
     * @param intent  本轮意图
     * @param userText 用户原文
     * @param material 入口素材
     * @param laneScopes 成员键 → 线路沙箱；依赖产物按前置真正所在的线路拷，不再按下标推算
     */
    private void seedPlanMemberLane(WorkspaceScope lane, MaPlanMember member,
                                    RoutedIntent intent, String userText, String material,
                                    Map<String, WorkspaceScope> laneScopes) {
        if (workspaceSeed == null || lane == null || member == null) {
            return;
        }
        List<WorkspaceScope> upstream = new ArrayList<>();
        for (String dep : member.dependsOn()) {
            WorkspaceScope depScope = laneScopes == null ? null : laneScopes.get(dep);
            if (depScope != null && !depScope.chainKey().equals(lane.chainKey())) {
                upstream.add(depScope);
            }
        }
        workspaceSeed.seedLane(lane, joinHints(userText, member.title(), member.task(), material), upstream);
    }

    /**
     * 拼播种命中文本：只用于「文件名是否被提到」的包含匹配，不参与提示词。
     */
    private static String joinHints(String... parts) {
        StringBuilder text = new StringBuilder();
        for (String part : parts) {
            if (part == null || part.isBlank()) {
                continue;
            }
            if (text.length() > 0) {
                text.append('\n');
            }
            text.append(part);
        }
        return text.toString();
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
    private static Long rootId(AgentDef parent) {
        return parent == null ? null : parent.getId();
    }

    /**
     * 嵌套并行用的线程工厂：守护线程 + 可读线程名。
     *
     * <p>用守护线程：这是本层临时池，停机时不应因某个子还在等模型响应而拖住 JVM 退出；
     * 线程名带 {@code ma-inline-} 前缀，排障时能与 {@code router-task-} 区分开。
     *
     * @return 线程工厂
     */
    private static ThreadFactory inlineWorkerFactory() {
        AtomicInteger seq = new AtomicInteger();
        return runnable -> {
            Thread thread = new Thread(runnable, "ma-inline-" + seq.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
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
     * 把一位参与者的增量绑上身份：开跑时先推 begin，之后每次转发前声明归属。
     *
     * <p>为什么不再像旧实现那样在每个增量前重推「路由到」：那条是用户可见文案，
     * 每帧重推会让方案自己的思考与子专家的事件互相打断（页面表现为串块）。
     * 现在身份走独立的 participant 帧（不产生可见文字），文案只推一次。
     *
     * @param progress      下游推送
     * @param participant   本参与者身份
     * @param routeLine     本子路由行；仅用于归属前的可见依据（由调用方单独推一次）
     * @param waitingChoice true 表示本子属于可停等串行链：它产出的选项要标成「等待用户」，
     *                      前端据此把下一句当作回复而不是新一轮提问
     * @return 包装后的推送；progress 为空时返回 null
     */
    private TrialProgress participantBound(TrialProgress progress, ParticipantView participant, String routeLine,
                                           boolean waitingChoice) {
        if (progress == null) {
            return null;
        }
        // 先声明「这一步开始」：前端据此立刻出块，先于任何思考 / 工具
        progress.beginParticipant(participant);
        String id = participant.id();
        // 只有「再跑一层业务方案」才有本轮计划 / 步骤；计划帧是方案段与成员卡的触发点
        boolean schemeLayer = ParticipantView.KIND_SCHEME.equals(participant.kind());
        return new TrialProgress() {
            /**
             * 这次增量归本包装器。内层已经声明过时只转发，不再改挂成自己。
             *
             * @param forward 交给下游的动作
             */
            private void emit(Runnable forward) {
                NestedAttribution.emit(() -> progress.attributeParticipant(id), forward);
            }

            @Override
            public void phase(String phase) {
                progress.phase(phase);
            }

            @Override
            public void route(String summary) {
                emit(() -> progress.route(summary));
            }

            @Override
            public void reasoning(String delta) {
                emit(() -> progress.reasoning(delta));
            }

            /** 汇总这类「先推标记再推思考」的增量同样要带归属，但不再重推泳道文案。 */
            @Override
            public void reasoningPinned(String delta) {
                emit(() -> progress.reasoningPinned(delta));
            }

            /** 更深一层的参与者（方案内部子专家）开始：必须原样透传，否则内层块出不来。 */
            @Override
            public void beginParticipant(ParticipantView nested) {
                progress.beginParticipant(nested);
            }

            /**
             * 内层方案的本轮计划：必须原样转发给直播出口。
             *
             * <p>为什么必须覆写：默认实现是空操作。内层方案的计划帧只走
             * {@code MaRoundPlanJournal} 落库，实时画面完全依赖这一路；漏掉后入口卡之后
             * 不再出本轮方案段，正在跑的成员卡也跟着消失，而刷新回放（读落库事件）却完整——
             * 正是「直播丢段、回放却有」。只对方案参与者转发，单 Agent / 工作流保持原口径。
             *
             * @param plan 计划快照
             */
            @Override
            public void plan(PlanView plan) {
                if (schemeLayer) {
                    progress.plan(plan);
                }
            }

            /**
             * 内层方案的单步推进：与计划同一路，直播里的计划光标与步骤状态才会前进。
             *
             * @param step 单步快照
             */
            @Override
            public void step(StepView step) {
                if (schemeLayer) {
                    progress.step(step);
                }
            }

            /** 更深一层的归属切换：原样透传，重叠的 id 由下游实现去重。 */
            @Override
            public void attributeParticipant(String participantId) {
                progress.attributeParticipant(participantId);
            }

            @Override
            public void toolStart(String name) {
                emit(() -> progress.toolStart(name));
            }

            @Override
            public void tool(String name, String arguments, String result, boolean success) {
                emit(() -> progress.tool(name, arguments, result, success));
            }

            @Override
            public void assistant(String delta) {
                emit(() -> progress.assistant(delta));
            }

            /**
             * 撤回一段已按正文推出去的字：同样先切回本子，前端才知道从哪张卡上抹。
             *
             * <p>漏掉这个覆写，静音包装/参与者包装就会把撤回吞掉，
             * 中途说明会一直留在成员卡正文里，直到收尾才被整段结论盖住。
             *
             * @param text 需要从正文尾部撤回的文本
             */
            @Override
            public void assistantRetracted(String text) {
                emit(() -> progress.assistantRetracted(text));
            }

            /** 参与者整段结论：先切回本子，正文才会挂到这个名字下。 */
            @Override
            public void deliverParticipantConclusion(String conclusionLine, String text) {
                emit(() -> progress.deliverParticipantConclusion(conclusionLine, text));
            }

            /**
             * 参与者终态：原样透传，但先切回本子。
             *
             * <p>为什么必须覆写：默认实现是空操作，漏了它「开过 begin 的块」永远收不了口，
             * 页面只能等整轮 done 才把所有卡一起放下来——正是「汇总落屏、前面空壳同时闪现」。
             * 不在这里补自己的 done：收口时机由上层（成功收尾 / 失败分支）统一给，
             * 避免同一位参与者被推两条终态。
             */
            @Override
            public void endParticipant(ParticipantView finished, String state, String note) {
                ParticipantView who = finished == null ? participant : finished;
                emit(() -> progress.endParticipant(who, state, note));
            }

            /** 内层方案的收口通道不绕过归属控制：外层自己会在需要时再包一层。 */
            @Override
            public TrialProgress conclusionChannel() {
                return progress;
            }

            /**
             * 产物：先切回本子再透传，并在产生处补上作者。
             *
             * <p>工具回调只拿得到文件名与体积；直播帧若不带身份，前端只能按
             * 「最后一位参与者」猜宿主，文件就会先挂到工作流卡上再改挂。
             * 这里补的是同一份身份，落库侧由 {@code stampFileOwners} 再确保一次。
             */
            @Override
            public void file(GeneratedFile file) {
                GeneratedFile owned = file == null ? null : file.withOwner(id, participant.name());
                emit(() -> progress.file(owned));
            }

            /**
             * 结构化选项：与文件同一套归属纪律——先切回本子再透传，
             * chips 才会挂到这一位专家的气泡下面，而不是上位块。
             */
            @Override
            public void choice(AgentChoice choice) {
                choice(choice, null);
            }

            @Override
            public void choice(AgentChoice choice, Long eventId) {
                // 可停等串行链：直播帧也标 waiting，前端才能把下一句识别成对这位专家的回复
                AgentChoice payload = waitingChoice && choice != null ? choice.awaiting() : choice;
                emit(() -> progress.choice(payload, eventId));
            }

            @Override
            public void choiceRetract() {
                emit(progress::choiceRetract);
            }

            /**
             * 工作流执行卡片：先切回本子再透传，卡片才会挂在这一位工作流名下。
             *
             * <p>工作流没有 token，卡片是它在消息流里的**唯一可见载体**；
             * 漏掉这个覆写会让整张卡片在实时流里凭空消失（落库回放却有）。
             */
            @Override
            public void workflow(WorkflowRunView view) {
                emit(() -> progress.workflow(view));
            }

            /** 子计划待批也是本子的事件：先切回本子再透传。 */
            @Override
            public void childPlanPending(ChildPlanPendingView pending) {
                emit(() -> progress.childPlanPending(pending));
            }
        };
    }

    /**
     * 取参与者身份：与开跑时 {@link #participantOf} 同一套 id / kind / routeKey。
     *
     * <p><b>只在执行现场调用</b>（嵌套深度与 begin 当时一致）。子执行结束、{@link MaNestedContext}
     * 已弹出之后不要再调它——那时深度会退化成 0、父键丢成 root，落库就成了 {@code p-0-root-*}。
     * 结果对象请用 {@link ChildOutcome#withParticipant(ParticipantView)} 带上开跑时算好的那一份。
     *
     * <p>跳过、没有候选时返回 null，不给没开跑的人补一张卡。
     *
     * @param intent 子意图；可空
     * @return 参与者身份；无法识别时 null
     */
    public static ParticipantView viewOf(RoutedIntent intent) {
        if (intent == null || intent.candidate() == null) {
            return null;
        }
        return participantOf(intent, intent.candidate());
    }

    /**
     * 取一次子调用的参与者身份。
     *
     * <p>类型决定前端角标与分块：方案（MA）单列一块、工作流只报状态、其余按专家。
     *
     * <p>id 必须带「深度 + 父方案路由键 + 本子路由键」：两层方案都分了同名子专家（如 policy）时，
     * 只用 {@code p-policy} 会被实时写侧的 {@code participants.putIfAbsent} 当成同一个人，
     * 第二张卡永远收不到 begin，页面就只能等收尾回放补。同一套算法用于直播、落库与回放，
     * 不在前端补 id。
     *
     * @param intent 子意图（含 route_key）
     * @param hit    命中的候选
     * @return 参与者身份
     */
    private static ParticipantView participantOf(RoutedIntent intent, Candidate hit) {
        String key = intent.candidate().route().getRouteKey();
        String trimmedKey = key == null ? "" : key.trim();
        String leaf = !trimmedKey.isEmpty() ? trimmedKey : commonIdOf(hit);
        String id = participantIdOf(MaNestedContext.depth(), MaNestedContext.parentKey(), leaf);
        String name = RouterTexts.childLabel(hit.agent());
        int depth = MaNestedContext.depth();
        if (hit.isMaTarget()) {
            return ParticipantView.scheme(id, name, key, depth);
        }
        if (hit.isWorkflowTarget()) {
            return new ParticipantView(id, name, ParticipantView.KIND_WORKFLOW, key, depth);
        }
        return ParticipantView.agent(id, name, key, depth);
    }

    /**
     * 拼参与者稳定 id：{@code p-<depth>-<父方案键|root>-<叶子键>}。
     *
     * <p>父方案键来自 {@link MaNestedContext} 的栈顶；根层没有父方案时固定写 root，
     * 保证格式统一、可复现，也避免出现 {@code p-0--policy} 这种双横线。
     *
     * <p>公开给停等补写复用：续跑 / 停等时要用<b>同一个</b>函数算出方案卡 id，
     * 否则回放里会多出一张挂不上父的方案卡。
     *
     * @param depth     嵌套层数
     * @param parentKey 当前层方案路由键；根层为空
     * @param leafKey   本子路由键（没有 route_key 时用 Agent 主键）
     * @return 同一轮内唯一的参与者 id
     */
    public static String participantIdOf(int depth, String parentKey, String leafKey) {
        int safeDepth = Math.max(0, depth);
        String parent = parentKey == null || parentKey.isBlank() ? "root" : parentKey.trim();
        String leaf = leafKey == null || leafKey.isBlank() ? "unknown" : leafKey.trim();
        return "p-" + safeDepth + "-" + parent + "-" + leaf;
    }

    /**
     * 没有 route_key 时的叶子键：Agent 主键优先，保证直播与回放算出同一个 id。
     *
     * @param hit 命中的候选
     * @return 非空叶子键
     */
    private static String commonIdOf(Candidate hit) {
        Long agentId = hit.agent() == null ? null : hit.agent().getId();
        return agentId == null ? "unknown" : String.valueOf(agentId);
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
