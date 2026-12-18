package com.agenthub.runtime.application.router;

import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.agent.domain.model.AgentRuntimeConfig;
import com.agenthub.obs.domain.ObsTraceScope;
import com.agenthub.runtime.application.workspace.WorkspaceActiveRunRegistry;
import com.agenthub.runtime.domain.model.AgentChoice;
import com.agenthub.runtime.domain.model.MaMainNote;
import com.agenthub.runtime.domain.model.MaMainVerdict;
import com.agenthub.runtime.domain.model.MaPlanMember;
import com.agenthub.runtime.domain.model.MaRunSpec;
import com.agenthub.runtime.domain.model.ScratchBoard;
import com.agenthub.runtime.domain.service.CauseDigest;
import com.agenthub.runtime.domain.service.EntryMaterialHolder;
import com.agenthub.runtime.domain.service.FixedSequenceContext;
import com.agenthub.runtime.domain.service.limit.LimitHitReasons;
import com.agenthub.runtime.domain.service.ScratchContext;
import com.agenthub.runtime.domain.service.SoleChainHolder;
import com.agenthub.runtime.domain.service.TrialFailure;
import com.agenthub.runtime.domain.service.TrialProgress;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceScope;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceScopeContext;
import com.agenthub.runtime.infra.agentscope.ReActTrialExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 本轮计划 DAG 派工：普通成员并发、串行屏障、缺结论停等与主纠错停等。
 * 所属域：runtime 的 application。
 *
 * <p>屏障留在调用线程同步执行，不提交到线程池。收口异常顺序保持
 * {@link PlanMemberPause}、停等信号、超时或取消、普通失败。
 * 公开 {@code runPlanSteps} 仍由 {@link ChildRunner} 转发。
 */
final class ChildPlanScheduler {

    private static final Logger log = LoggerFactory.getLogger(ChildPlanScheduler.class);

    /** 根层计划派工池；与并行扇出共用注入的同一份 */
    private final ThreadPoolTaskExecutor routerTaskExecutor;

    /** 主及时纠错复用方案模型 */
    private final ReActTrialExecutor react;

    /** 方案模型解析；可空 */
    private final AnswerAggregator answers;

    /** 子执行 */
    private final ChildExecutor executor;

    /** 串行屏障复用的队列执行 */
    private final ChildSequenceRunner sequence;

    /** 计划成员线路播种 */
    private final ChildParallelRunner parallel;

    /**
     * @param routerTaskExecutor 根层派工池
     * @param react              单轮模型调用
     * @param answers            方案模型解析；可空
     * @param executor           子执行
     * @param sequence           串行队列
     * @param parallel           线路播种
     */
    ChildPlanScheduler(ThreadPoolTaskExecutor routerTaskExecutor, ReActTrialExecutor react,
                       AnswerAggregator answers, ChildExecutor executor, ChildSequenceRunner sequence,
                       ChildParallelRunner parallel) {
        this.routerTaskExecutor = routerTaskExecutor;
        this.react = react;
        this.answers = answers;
        this.executor = executor;
        this.sequence = sequence;
        this.parallel = parallel;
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
                String key = RoutedIntent.intentKey(intent);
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
                member -> RoutedIntent.scratchOwner(intentByKey.get(member.key())));
        Map<String, WorkspaceScope> laneScopes = new LinkedHashMap<>();
        for (MaPlanMember member : members) {
            PlanLaneAssignment.Lane lane = planLanes.get(member.key());
            laneScopes.put(member.key(), lane == null || !lane.isolated() ? null
                    : ChildParallelRunner.laneScope(lane.index(), lane.memberKey()));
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
                ChildOutcome seeded = ChildOutcome.latestOutcome(all, member.key());
                RoutedIntent seededIntent = intentByKey.get(member.key());
                if (seeded != null && seededIntent != null) {
                    ChildSequenceRunner.updatePrior(prior, priorIndex, ChildSequenceRunner.normalSequenceStep(seededIntent), seeded,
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
                ? Executors.newFixedThreadPool(Math.min(Math.max(1, members.size()), ChildParallelRunner.INLINE_PARALLELISM),
                ChildParallelRunner.inlineWorkerFactory())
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
                            parallel.seedPlanMemberLane(barrierScope, barrier, barrierIntent, userText,
                                    material, laneScopes);
                        }
                        Supplier<List<ChildOutcome>> runBarrier = () -> sequence.runFixedSequenceInternal(
                                parent, modelUser, userText, userId,
                                sessionId, deadlineNanos, progress, trace, childParent,
                                List.of(barrierIntent), runtime, pauseScope, new ArrayList<>(prior), null,
                                leafChoice, gatePolicy, spec, null, false, List.copyOf(all), true, intents,
                                nextPlanMemberLabel(members, barrier.key()), barrierBusyKeys(inFlight, missing),
                                false);
                        finishedOutcomes = barrierScope == null
                                ? runBarrier.get()
                                : WorkspaceScopeContext.call(barrierScope, runBarrier);
                    } catch (MaPauseSignal pause) {
                        // 停等不是失败：原样交给入口，续跑仍在同一 planId 上按依赖继续
                        throw pause;
                    } catch (RuntimeException cause) {
                        // 与串行核心同口径：先记失败步骤，再上抛时限 / 取消 / 非时限异常
                        SchemeRoundPlanTracker.failPlanAt(barrierIntent, cause);
                        throw cause;
                    } finally {
                        inFlight.remove(barrier.key());
                    }
                    // 闸门可能因打回产出多段结果（原交付 + 复核）；按原顺序并入统一结果集
                    all.addAll(finishedOutcomes);
                    for (ChildOutcome outcome : finishedOutcomes) {
                        RoutedIntent stepIntent = intentOfOutcome(outcome, intentByKey);
                        if (stepIntent != null) {
                            ChildSequenceRunner.updatePrior(prior, priorIndex, ChildSequenceRunner.normalSequenceStep(stepIntent), outcome,
                                    gatePolicy != null);
                            /*
                             * 闸门回修按当前计划顺序回放，会把计划里排在交付者与闸门之间的成员一起带上，
                             * 其中可能包括这一轮更早已上场、已经记成完成的成员；他们在这里又跑过一次，
                             * 必须保持完成状态（重复加入无副作用），否则下一轮就绪集合会把同一位再派一次。
                             */
                            String stepKey = RoutedIntent.intentKey(stepIntent);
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
                        SchemeRoundPlanTracker.failPlanAt(work.intent(), cause);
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
                            .withParticipant(NestedAttribution.viewOf(work.intent())));
                }
                ChildOutcome outcome = finishedOutcomes.isEmpty() ? null : finishedOutcomes.get(0);
                if (outcome == null) {
                    outcome = ChildOutcome.failed(work.intent(), "子 Agent 执行失败")
                            .withParticipant(NestedAttribution.viewOf(work.intent()));
                    finishedOutcomes = List.of(outcome);
                }
                /*
                 * 同一位成员可能因主纠错交回产生多个访次：全部按发生顺序入账，
                 * 前置摘要 / 计划 STEP / 落库都取最后一个访次，缺结论也只认最后这一版。
                 */
                ChildOutcome lastVisit = finishedOutcomes.get(finishedOutcomes.size() - 1);
                // 缺结论先攒着，等同批其它成员收口后再停等，避免把已完成成员重置
                if (lastVisit.turn() != null && !lastVisit.skipped() && ChildOutcome.isBlankMemberConclusion(lastVisit)) {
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
                    ChildSequenceRunner.updatePrior(prior, priorIndex, ChildSequenceRunner.normalSequenceStep(work.intent()), visit,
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
            parallel.seedPlanMemberLane(laneScope, member, intent, userText, material, laneScopes);
        }
        Future<List<ChildOutcome>> future = completions.submit(() ->
                MaNestedContext.callAt(nestedDepth, nestedParentKey, () ->
                        WorkspaceScopeContext.call(laneScope, () ->
                                ScratchContext.callAs(scratch, RoutedIntent.scratchOwner(intent), () ->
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
     * 偏离 → 交回这位（最多 {@link MaMainCorrection#MASTER_CORRECTION_CAP} 次）后再判；到顶 / 理解有误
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
        ChildOutcome outcome = executor.runOneChildCaptured(parent, intent, modelUser, userText, userId, sessionId,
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
        while (outcome.turn() != null && !outcome.skipped() && !ChildOutcome.isBlankMemberConclusion(outcome)) {
            // 用户已点停止：不再判、不再交回，交给上层统一按取消收口
            if (Thread.currentThread().isInterrupted()) {
                Thread.interrupted();
                throw new TrialFailure("已中断", LimitHitReasons.CANCELLED);
            }
            int mains = roundPlan.mainCorrectionCount(member.key());
            MaMainVerdict verdict = correction.judge(RoutedIntent.questionOf(intent, userText), RoutedIntent.labelOf(intent),
                    ChildOutcome.assistantOf(outcome));
            // 每条交接一个稳定 id：直播与回放同形，前一条的思考不会串到后一条
            String mainId = NestedAttribution.participantIdOf(MaNestedContext.depth(), MaNestedContext.parentKey(), "main")
                    + "-" + member.key() + "-" + (mains + 1);
            if (verdict.needUser()) {
                // 偏离大到可能是任务理解错：不擅自打回、不换人，按计划坐标停等问用户
                throw new PlanMemberPause(MaMainCorrectionTexts.misunderstoodChoice(RoutedIntent.labelOf(intent),
                        verdict.reason()), intent, outcome, visits, "", verdict.reason());
            }
            if (verdict.deviated() && mains >= MaMainCorrection.MASTER_CORRECTION_CAP) {
                // 连续交回到顶仍严重偏离：停下来问用户；不复用闸门计数，也不无限循环
                throw new PlanMemberPause(MaMainCorrectionTexts.exhaustedChoice(RoutedIntent.labelOf(intent), mains,
                        verdict.reason()), intent, outcome, visits,
                        MaDynamicAddTexts.TRIGGER_MAIN_EXHAUSTED, verdict.reason());
            }
            if (!verdict.deviated()) {
                // 没有严重偏离：只署短交接把下一位带上场，思考挂在这条短句下面
                MaMainNote note = new MaMainNote(mainId, schemeName,
                        MaMainCorrectionTexts.alignedLine(nextLabel), verdict.thinking());
                outcome = outcome.withMainNote(note);
                visits.set(visits.size() - 1, outcome);
                MaMainCorrection.emitMainNote(progress, note);
                return visits;
            }
            /*
             * 严重偏离：先把「存在严重偏离，交回 X」+ 判定思考挂在刚交卷的这一版下面，
             * 再让同一位成员只补偏离。交回次数照旧记在计划跟踪器上，到顶停问。
             */
            MaMainNote note = new MaMainNote(mainId, schemeName,
                    mains == 0 ? MaMainCorrectionTexts.deviationLine(RoutedIntent.labelOf(intent))
                            : MaMainCorrectionTexts.deviationAgainLine(RoutedIntent.labelOf(intent)),
                    verdict.thinking(), verdict.reason());
            outcome = outcome.withMainNote(note);
            visits.set(visits.size() - 1, outcome);
            MaMainCorrection.emitMainNote(progress, note);
            if (roundPlan.beginMainCorrection(member.key()) == null) {
                throw new TrialFailure("主及时纠错要交回成员，但计划里找不到该成员");
            }
            String fixText = MaMainCorrectionTexts.fixInput(RoutedIntent.questionOf(intent, userText), ChildOutcome.assistantOf(outcome),
                    verdict.reason() == null ? List.of() : List.of(verdict.reason()));
            RoutedIntent fixIntent = RoutedIntent.withRouteLine(intent, MaMainCorrectionTexts.deviationLine(RoutedIntent.labelOf(intent)));
            // 同一 planId 原位再上场：另起一张卡，短句与思考才不会挂到上一版正文后面
            roundPlan.beginStepAt(member.key());
            outcome = executor.runOneChildCaptured(parent, fixIntent, modelUser, userText, userId, sessionId, deadlineNanos,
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
                remaining.add(ChildSequenceRunner.normalSequenceStep(next));
            }
        }
        return ChildPauseSnapshots.buildPlanPauseSnapshot(pauseScope, roundPlan, gatePolicy, roster,
                ChildSequenceRunner.normalSequenceStep(pause.intent), remaining, pause.outcome, pause.choice, all, sessionId,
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
        return deps.isEmpty() ? null : FixedSequenceContext.render(RoutedIntent.questionOf(intent, userText), deps);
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
        AgentChoice choice = MemberConclusionTexts.missingChoice(RoutedIntent.labelOf(intent),
                roundPlan.missingVerdictCount(paused.key()));
        ChildPauseSnapshots.publishChoice(choice, progress);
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
                remaining.add(ChildSequenceRunner.normalSequenceStep(next));
            }
        }
        return ChildPauseSnapshots.buildPlanPauseSnapshot(pauseScope, roundPlan, gatePolicy, roster,
                ChildSequenceRunner.normalSequenceStep(intent), remaining, missing.get(paused.key()), choice, all,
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
}
