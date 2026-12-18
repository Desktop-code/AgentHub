package com.agenthub.runtime.application.router;

import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.obs.domain.ObsTraceScope;
import com.agenthub.runtime.application.workspace.WorkspaceActiveRunRegistry;
import com.agenthub.runtime.application.workspace.WorkspaceSeedService;
import com.agenthub.runtime.domain.model.MaPlanMember;
import com.agenthub.runtime.domain.model.ScratchBoard;
import com.agenthub.runtime.domain.service.CauseDigest;
import com.agenthub.runtime.domain.service.EntryMaterialHolder;
import com.agenthub.runtime.domain.service.limit.LimitHitReasons;
import com.agenthub.runtime.domain.service.ScratchContext;
import com.agenthub.runtime.domain.service.SoleChainHolder;
import com.agenthub.runtime.domain.service.TrialFailure;
import com.agenthub.runtime.domain.service.TrialProgress;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceScope;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceScopeContext;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 子任务并行扇出、嵌套内联与线路播种。所属域：runtime 的 application。
 *
 * <p>根层并行用注入的 {@code routerTaskExecutor}；嵌套层用本轮专属小池，退出即关。
 * 线路作用域与播种只留这一份，计划调度复用同一套 {@link #laneScope} 与 {@link #seedPlanMemberLane}。
 * 公开 {@code runChildren} 仍由 {@link ChildRunner} 转发。
 */
final class ChildParallelRunner {

    private static final Logger log = LoggerFactory.getLogger(ChildParallelRunner.class);

    /**
     * 嵌套方案（目标方案）内并行子执行的最大并发。
     *
     * <p>为什么单独一个常量：这一层不能回到 {@link #routerTaskExecutor}（会与父线程抢池、
     * 形成自等待），但也不能串行（那会把「路由并行」悄悄改成串行）。用本层专属的小池兜住
     * 一层方案的常见子数即可；超出的按 {@code min(子数, 本值)} 分波推进，仍是并发而非串行。
     */
    static final int INLINE_PARALLELISM = 4;

    /** 并行子执行池；容器所有，禁止 shutdown */
    private final ThreadPoolTaskExecutor routerTaskExecutor;

    /** 线路播种；可空，窄测 / 旧装配不播种 */
    private final WorkspaceSeedService workspaceSeed;

    /** 捕获型子执行；与门面共用同一份 */
    private final ChildExecutor executor;

    /**
     * @param routerTaskExecutor 根层并行池
     * @param workspaceSeed      线路播种；可空
     * @param executor           子执行
     */
    ChildParallelRunner(ThreadPoolTaskExecutor routerTaskExecutor, WorkspaceSeedService workspaceSeed,
                        ChildExecutor executor) {
        this.routerTaskExecutor = routerTaskExecutor;
        this.workspaceSeed = workspaceSeed;
        this.executor = executor;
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
                return List.of(executor.runOneChildCaptured(parent, intents.get(0), modelUser, userText, userId, sessionId,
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
                                ScratchContext.callAs(scratch, RoutedIntent.scratchOwner(intent), () ->
                                        EntryMaterialHolder.callAs(material, () ->
                                                executor.runOneChildCaptured(parent, intent, modelUser, userText, userId,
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
                            .withParticipant(NestedAttribution.viewOf(intents.get(i))));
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
                        SchemeRoundPlanTracker.markCompletedPlanSteps(outcomes);
                        SchemeRoundPlanTracker.failPlanAt(intents.get(i), cause);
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
                            .withParticipant(NestedAttribution.viewOf(intents.get(i))));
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
                                ScratchContext.callAs(scratch, RoutedIntent.scratchOwner(intent), () ->
                                        EntryMaterialHolder.callAs(material, () ->
                                                executor.runOneChildCaptured(parent, intent, modelUser, userText, userId,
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
                            .withParticipant(NestedAttribution.viewOf(intents.get(i))));
                } catch (Exception ex) {
                    Throwable cause = ex instanceof ExecutionException && ex.getCause() != null ? ex.getCause() : ex;
                    // 与并行链同口径：时限 / 中断立即停链，不能把被打断成员压成失败段继续下一波
                    if (TrialFailure.isTimeout(cause) || TrialFailure.isCancelled(cause)) {
                        cancelPending(futures);
                        SchemeRoundPlanTracker.markCompletedPlanSteps(outcomes);
                        SchemeRoundPlanTracker.failPlanAt(intents.get(i), cause);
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
                            .withParticipant(NestedAttribution.viewOf(intents.get(i))));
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
                outcomes.add(executor.runOneChildCaptured(parent, intent, modelUser, userText, userId, sessionId,
                        deadlineNanos, progress, trace, childParent, false, isolateChild,
                        Thread.currentThread(), null, null, false, requireConclusion));
            } catch (MaPauseSignal pause) {
                // 停等不是失败：单链停止由入口落等待态，这里不能压成「子 Agent 执行失败」
                throw pause;
            } catch (RuntimeException ex) {
                // 时限 / 中断与并行链同口径：立即停链，不能把被打断成员当成失败段继续
                if (TrialFailure.isTimeout(ex) || TrialFailure.isCancelled(ex)) {
                    SchemeRoundPlanTracker.markCompletedPlanSteps(outcomes);
                    SchemeRoundPlanTracker.failPlanAt(intent, ex);
                    throw ex;
                }
                // 其余单子失败不打断其它子，正文走边界清洗
                log.warn("嵌套编排子执行失败 agentId={} type={} cause={}",
                        ChildExecutor.rootId(parent), ex.getClass().getSimpleName(), CauseDigest.of(ex));
                outcomes.add(ChildOutcome.failed(intent, TrialFailure.userText(ex, "子 Agent 执行失败"))
                        .withParticipant(NestedAttribution.viewOf(intent)));
            }
        }
        return outcomes;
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
    static WorkspaceScope laneScope(int laneIndex, RoutedIntent intent) {
        return laneScope(laneIndex, intent == null ? "" : RoutedIntent.scratchOwner(intent));
    }

    /**
     * 线路作用域重载：线路号与署名由 {@link PlanLaneAssignment} 统一给出，
     * 同一线路上的后续成员拿到的链键与开线成员完全一致，播种基线 / 结算记录不会分裂。
     *
     * @param laneIndex 1..N；≤0 表示不拆线
     * @param memberKey 线路署名（开线成员的草稿归属）
     * @return 线路作用域；无外层作用域或已在线路内时保持当前作用域
     */
    static WorkspaceScope laneScope(int laneIndex, String memberKey) {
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
    void seedPlanMemberLane(WorkspaceScope lane, MaPlanMember member,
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
    static String joinHints(String... parts) {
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
     * 嵌套并行用的线程工厂：守护线程 + 可读线程名。
     *
     * <p>用守护线程：这是本层临时池，停机时不应因某个子还在等模型响应而拖住 JVM 退出；
     * 线程名带 {@code ma-inline-} 前缀，排障时能与 {@code router-task-} 区分开。
     *
     * @return 线程工厂
     */
    static ThreadFactory inlineWorkerFactory() {
        AtomicInteger seq = new AtomicInteger();
        return runnable -> {
            Thread thread = new Thread(runnable, "ma-inline-" + seq.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }
}
