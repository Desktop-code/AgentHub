package com.agenthub.runtime.application.router;

import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.agent.domain.model.AgentRuntimeConfig;
import com.agenthub.obs.domain.ObsTraceHolder;
import com.agenthub.obs.domain.ObsTraceScope;
import com.agenthub.runtime.application.RouterTrialExecutor.RouteSegment;
import com.agenthub.runtime.application.RouterTrialExecutor.RoutedTurn;
import com.agenthub.runtime.application.RouterTrialExecutor;
import com.agenthub.runtime.domain.model.AgentChoice;
import com.agenthub.runtime.domain.model.EffectiveLimits;
import com.agenthub.runtime.domain.model.MaDynamicAddPending;
import com.agenthub.runtime.domain.model.MaMainNote;
import com.agenthub.runtime.domain.model.MaPauseMember;
import com.agenthub.runtime.domain.model.MaPauseSnapshot;
import com.agenthub.runtime.domain.model.MaPlanGate;
import com.agenthub.runtime.domain.model.MaPlanMember;
import com.agenthub.runtime.domain.model.MaRunSpec;
import com.agenthub.runtime.domain.model.TrialTurn;
import com.agenthub.runtime.domain.service.CauseDigest;
import com.agenthub.runtime.domain.service.modelreply.RouteDecisionParser;
import com.agenthub.runtime.domain.service.SoleChainHolder;
import com.agenthub.runtime.domain.service.TrialFailure;
import com.agenthub.runtime.domain.service.TrialProgress;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * 路由后串行拓扑（{@code ROUTER_THEN_SEQUENCE}）。所属域：runtime。
 *
 * <p>从 {@code RouterTrialExecutor.executeRouterThenSequence} 搬出：判路由调用、执行顺序排序、
 * 串行上限截断与跳过、串行执行、停等边界、ROUTE 收尾与汇总结论全部收在本类。
 * 执行器只保留 {@code executeTemplates} 的早分支分派，早分支顺序不变。
 *
 * <p>与判路由并行路径<b>共用同一份 JUDGE 契约</b>（同一份提示词与解析器），差别只在扇出方式：
 * 命中结果按候选的<b>执行顺序</b>串行接力；判定数组只决定选中了谁。
 * 判路由家族（{@code chooseOrdered} / 提示词装配 / 兜底规则）在 {@link RouterJudge}，本类只通过
 * {@link OrderedChooser} 回调调用，因此严格版「判路由失败即整次失败、不拿第一条候选顶上」的语义
 * 不会因为搬家而退化成并行模板那种兜底顺序。
 *
 * <p>关键纪律（逐字保持不变）：
 * <ul>
 *   <li>判路由不可省：父模型缺失 / 调用失败 / 无有效 route_key 一律整次 FAIL；</li>
 *   <li>后一步输入＝本步子问 + 前置终答摘要（{@code PRIOR_SUMMARY_ONLY} 为默认），
 *       摘要硬顶复用 {@link com.agenthub.runtime.domain.service.FixedSequenceContext}；</li>
 *   <li>子步跑在 {@link ChildRunner#runFixedSequence} 上，因此「部分失败继续」与 P&E 单槽冒泡自动继承；</li>
 *   <li>选中人数超过 {@code maxRouteChildren} 时只跑执行顺序前 N，其余标 SKIPPED_QUOTA；</li>
 *   <li>未开本轮计划时，汇总仍复用 CONCAT / SUMMARIZE（{@link AnswerAggregator#finishAnswer}）；
 *       打开本轮计划后，成功收口改由 {@link RoundPlanClosing} 平台组装，不再调终答模型。</li>
 * </ul>
 *
 * <p>obs：ROUTE 名为 {@code router-then-sequence}，attrs 写模板 / 汇总 / 上下文三项，
 * <b>不写</b> {@code ma.skip_judge}——本模板确实调用了判路由 LLM。
 *
 * <p>明确不搬：
 * <ul>
 *   <li>子正文出口 {@code childBodyOutlet}：直播契约，仍由执行器持有，这里按注入的单参数版本使用；</li>
 *   <li>停等边界判定 {@code pauseScopeAllowed}：选项开关 / 嵌套深度 / 单链标记的既有口径，仍由执行器判定；</li>
 *   <li>根 id / 根名解析：沿用执行器，作为一次执行的现场传入，避免两处各算一份；</li>
 *   <li>{@link RoutedTurn} / {@link RouteSegment}：本刀按约定不搬 DTO。</li>
 * </ul>
 */
public final class RouterThenSequenceTopology {

    private static final Logger log = LoggerFactory.getLogger(RouterThenSequenceTopology.class);

    /** 候选装载：旧路由行 / 方案候选表的过滤与去重口径都在这里 */
    private final RouterCandidateLoader candidateLoader;
    /** 子 Agent 串行推进（复用固定串行的前置摘要与停等冒泡） */
    private final ChildRunner children;
    /** 终答汇总（CONCAT / SUMMARIZE / VOTE） */
    private final AnswerAggregator answers;
    /** 分段 / 说明 / 跳过 / blocked / 汇总的组装口径 */
    private final RouterOutcomeAssembler assembler;
    /** 子正文出口：执行器把 {@code childBodyOutlet(progress, true)} 包成单参数传进来（直播契约不搬） */
    private final Function<TrialProgress, TrialProgress> liveOutlet;
    /** 本轮是否允许串行成员中途停等；口径仍由执行器判定 */
    private final BooleanSupplier pauseAllowed;
    /** 严格版判路由：判路由家族仍留在执行器，这里只按接口调用 */
    private final OrderedChooser chooser;
    /** 方案主本轮计划生成；未装配 / 非计划层为空，走旧判路由 + 代码组名单兜底（非计划层） */
    private final SchemePlanCoordinator schemePlanCoordinator;
    /** 动态加人：落定点让方案主重新给出执行计划；未装配方案主规划器时为空 */
    private final MaDynamicAdd dynamicAdd;

    /**
     * 严格版判路由回调：把 {@link RouterJudge#chooseOrdered} 接到拓扑里，签名与拆前逐字一致。
     *
     * <p>实现方=RouterJudge；调用方=本拓扑。本类不做任何兜底或重判：实现方返回什么顺序、
     * 抛什么失败（含墙钟超时），这里原样接受并上抛。
     */
    @FunctionalInterface
    public interface OrderedChooser {

        /**
         * 判一次路由，返回「选中谁」的意图列表（顺序由实现方决定，本类随后按执行顺序重排）。
         *
         * @param parent        编排根；旧 Agent 试跑为 ROUTER，方案运行可为 null
         * @param spec          方案执行来源；可空
         * @param parentLimits  父墙钟与轮次上限（判路由模型的实际超时由实现方再收窄）
         * @param runtime       已解析的运行配置（多意图开关 / 上限 / 判定模型从这里读）
         * @param userText      用户原问全文
         * @param candidates    本轮可用候选（已过滤门闩）
         * @param userId        平台用户
         * @param sessionId     当前会话
         * @param deadlineNanos 父墙钟截止（{@link System#nanoTime()} 口径）
         * @param progress      可空思考出口
         * @return 命中的意图；非空
         * @throws TrialFailure 判路由不可用或墙钟超时（本模板不做兜底，原样整次失败）
         */
        List<RoutedIntent> chooseOrdered(AgentDef parent, MaRunSpec spec, EffectiveLimits parentLimits,
                                         AgentRuntimeConfig runtime, String userText,
                                         List<Candidate> candidates, long userId, long sessionId,
                                         long deadlineNanos, TrialProgress progress);
    }

    /**
     * @param candidateLoader 候选装载
     * @param children        子执行（串行推进）
     * @param answers         终答汇总
     * @param assembler       结果组装
     * @param liveOutlet      子正文直播出口（单参数包装）
     * @param pauseAllowed    是否允许串行停等
     * @param chooser         严格版判路由回调（实现方为执行器）
     */
    public RouterThenSequenceTopology(RouterCandidateLoader candidateLoader, ChildRunner children,
                                      AnswerAggregator answers, RouterOutcomeAssembler assembler,
                                      Function<TrialProgress, TrialProgress> liveOutlet,
                                      BooleanSupplier pauseAllowed, OrderedChooser chooser) {
        this(candidateLoader, children, answers, assembler, liveOutlet, pauseAllowed, chooser, null);
    }

    /**
     * @param candidateLoader       候选装载
     * @param children              子执行（串行推进 / 计划图）
     * @param answers               终答汇总
     * @param assembler             结果组装
     * @param liveOutlet            子正文直播出口（单参数包装）
     * @param pauseAllowed          是否允许串行停等
     * @param chooser               严格版判路由回调（实现方为执行器）
     * @param schemePlanCoordinator 方案主本轮计划生成；非计划层可为空
     */
    public RouterThenSequenceTopology(RouterCandidateLoader candidateLoader, ChildRunner children,
                                      AnswerAggregator answers, RouterOutcomeAssembler assembler,
                                      Function<TrialProgress, TrialProgress> liveOutlet,
                                      BooleanSupplier pauseAllowed, OrderedChooser chooser,
                                      SchemePlanCoordinator schemePlanCoordinator) {
        this.candidateLoader = candidateLoader;
        this.children = children;
        this.answers = answers;
        this.assembler = assembler;
        this.liveOutlet = liveOutlet;
        this.pauseAllowed = pauseAllowed;
        this.chooser = chooser;
        this.schemePlanCoordinator = schemePlanCoordinator;
        // 补人复用方案主规划的同一份模型出口 / 提示装配 / 校验 / Skill；没有规划器就没有补人
        this.dynamicAdd = schemePlanCoordinator == null ? null : schemePlanCoordinator.dynamicAddAdvisor(answers);
    }

    /**
     * 执行路由后串行一轮：判路由 → 按执行顺序串行 → 终答或本轮计划平台收口。
     *
     * @param parent       已启用的 ROUTER
     * @param spec         方案执行来源；可空
     * @param userText     用户原问全文（判路由输入，也是各步摘要区的整体目标）
     * @param modelUser    已拼好记忆/近轮的用户侧文本（单步可继承父历史时使用）
     * @param progress     可空；子正文按身份增量出字
     * @param runtime      已解析的运行配置（模板、上下文策略、汇总、上限从这里读）
     * @param parentLimits 父墙钟与轮次上限
     * @param rootId       编排根主键（旧 Agent 有，方案为 null）
     * @param rootName     编排根展示名（方案名 / 旧 Agent 名），停等快照要用
     * @return 各步分段 + 汇总后的终答
     * @throws TrialFailure 零可用候选 / 判路由失败 / 全部子未完成 / 撞父墙钟
     * @throws MaPauseSignal 串行成员中途向用户提问（原样上抛，不压成失败）
     */
    public RoutedTurn execute(AgentDef parent, MaRunSpec spec, String userText, String modelUser, long userId,
                              long sessionId, TrialProgress progress, AgentRuntimeConfig runtime,
                              EffectiveLimits parentLimits, Long rootId, String rootName) {
        long deadlineNanos = System.nanoTime() + Math.max(parentLimits.timeoutMs(), 1000L) * 1_000_000L;
        ObsTraceScope trace = ObsTraceHolder.current();
        RouteSpan route = RouteSpan.open(trace, "router-then-sequence", rootId);
            // 本轮计划：入口以外的业务方案一律生成；智能网关 / 入口 / 嵌套过深不生成
        SchemeRoundPlanTracker roundPlan = null;
        try {
            RouterClock.assertBefore(deadlineNanos);
            Candidates loaded = candidateLoader.load(rootId, runtime, spec);
            List<Candidate> candidates = loaded.usable();
            // M4：本模板先判路由再串行，判路由本身没有「降级兜底」，零可用候选必须整次 FAIL
            if (candidates.isEmpty()) {
                throw new TrialFailure(loaded.blocked().isEmpty()
                        ? "路由后串行没有可用的子 Agent：请至少启用 1 个获允许的子 Agent"
                        : "路由后串行没有可用的子 Agent：" + loaded.blocked().size()
                                + " 位专家未获本编排允许（" + RouterTexts.blockedReasons(loaded.blocked())
                                + "），请检查编排策略与对应 Agent 配置");
            }
            int cap = runtime.maxRouteChildrenOrDefault();
            /*
             * 本轮计划层：入口以外的业务方案，且位于可直接停等的层级。
             * 不再走「判路由命中 → 代码按候选顺序组名单」，而是让方案主一次产出
             * 结构化计划（成员、依赖；并行或串行看 dependsOn）；判路由调用直接跳过。
             */
            boolean planLayer = planAllowedAtDepth(spec, runtime, MaNestedContext.depth(),
                    SoleChainHolder.allows(), MaRoundPlanScope.current() != null);
            List<RoutedIntent> judged = List.of();
            List<RoutedIntent> routed;
            List<RoutedIntent> intents;
            List<MaPlanMember> plannedMembers = List.of();
            List<MaPlanGate> plannedGates = List.of();
            if (planLayer) {
                if (schemePlanCoordinator == null) {
                    throw new TrialFailure("本轮计划已打开，但方案主规划器未装配，无法生成本轮计划");
                }
                Long modelId = answers.resolveRouterModel(parent, spec).orElse(null);
                /*
                 * 规划也是一次独立模型调用：思考先经 progress 直播到方案块，
                 * 同时抄一份到本轮 TurnNotes，成功 / 停等时由既有 REASONING 落库口径带上，
                 * 刷新后方案块的「查看思考过程」不会丢。
                 */
                TurnNotes planNotes = TurnNotes.current();
                TrialProgress planProgress = progress == null || planNotes == null
                        ? progress : new ReasoningMemo(progress, planNotes.judgeReasoning);
                SchemePlanCoordinator.PlanOutcome planned = schemePlanCoordinator.plan(parent, spec, runtime,
                        userText, modelUser, candidates, userId, sessionId, parentLimits, modelId, planProgress, cap);
                plannedMembers = planned.members();
                plannedGates = gatesOfPlan(planned.gateTargets(), plannedMembers);
                intents = intentsOfPlan(plannedMembers, candidates, userText);
                routed = intents;
            } else {
                // 1) JUDGE：严格版判路由，失败即 FAIL，绝不拿第一条候选顶上。
                // 模型只决定选谁；真正的接力顺序用候选上的执行顺序，不用判定数组的先后
                judged = new ArrayList<>(chooser.chooseOrdered(parent, spec, parentLimits, runtime,
                        userText, candidates, userId, sessionId, deadlineNanos, progress));
                judged.sort(Comparator
                        .comparingInt((RoutedIntent item) -> {
                            Integer order = item.candidate().route().getSortOrder();
                            return order == null ? Integer.MAX_VALUE : order;
                        })
                        .thenComparing(item -> item.candidate().route().getRouteKey(),
                                Comparator.nullsLast(String::compareTo)));
                // 2) 上限：串行不扇出，超出配置上限的按执行顺序截断并标「已跳过」
                List<RoutedIntent> picked = judged.size() > cap
                        ? new ArrayList<>(judged.subList(0, cap))
                        : judged;
                routed = picked;
                List<RoutedIntent> withLines = new ArrayList<>(picked.size());
                for (int i = 0; i < picked.size(); i++) {
                    RoutedIntent base = picked.get(i);
                    // 标题在派发前定稿：串行时时间线顺序＝执行顺序（按本轮计划最终人数重新编号）
                    withLines.add(new RoutedIntent(base.candidate(), base.subQuery(), base.reason(),
                            RouterTexts.serialRouteLine("路由后串行 ", base.candidate(), i + 1, picked.size()),
                            base.continuesPrevious()));
                }
                intents = withLines;
            }
            // 超出上限的判路由命中：只记说明与停等快照，不改变本轮计划的执行顺序
            List<RoutedIntent> skipped = new ArrayList<>();
            if (!planLayer) {
                for (int i = cap; i < judged.size(); i++) {
                    RoutedIntent leftover = judged.get(i);
                    skipped.add(new RoutedIntent(leftover.candidate(), leftover.subQuery(), "超出串行上限",
                            "已跳过「" + RouterTexts.childLabel(leftover.candidate().agent()) + "」：超出串行上限 "
                                    + cap, leftover.continuesPrevious()));
                }
            }
            /*
             * 业务方案本轮计划：方案主计划校验通过后立刻生成并推第一版计划卡，随后按这份计划派工。
             * 成员直接取计划里的候选（route_key 锁定），执行器不再重新排人。
             */
            roundPlan = roundPlanTracker(spec, runtime, intents, plannedMembers, plannedGates, progress);
            if (roundPlan != null) {
                roundPlan.start();
                MaRoundPlanScope.bind(roundPlan);
            }
            if (progress != null) {
                progress.route(sequencePlanLine(intents.size(), routed.size(), skipped.size(), cap,
                        runtime.priorSummaryOn(), roundPlan != null && roundPlan.plan().dependencyDispatch()));
            }
            // 决策块只写「判定出几个意图、分给谁」的人话；机器可读 JSON 仍进 ROUTE span attrs
            // 用判路由的原始命中（本轮计划只进计划与派工，不冒充模型点了计划里的人）
            String decisionJson = RouteDecisionParser.toDecisionJson(routed.stream()
                    .map(item -> new RouteDecisionParser.Item(
                            item.candidate().route().getRouteKey() == null ? ""
                                    : item.candidate().route().getRouteKey(),
                            item.subQuery()))
                    .toList());
            if (progress != null && intents.size() >= 2) {
                progress.route(RouterTexts.decisionLine(intents));
            }
            // 3) 串行 FANOUT：复用固定串行实现，前置摘要 / 部分失败继续 / P&E 冒泡一并继承
            // 多子 / VOTE 同样按身份增量出字：投票结论只在收尾追加，不压住各路作答
            TrialProgress childProgress = liveOutlet.apply(progress);
            /*
             * 串行方案允许成员中途询问：条件与固定串行同一口径——
             * 工作台开启选项、读到真实方案，且这条链每一层都只派了一位。
             * 不满足时传 null，仍走「整轮末尾才出选项」的旧路径。
             */
            boolean serialLeafChoice = spec != null && pauseAllowed.getAsBoolean();
            TurnNotes pauseNotes = TurnNotes.current();
            MaPauseScope pauseScope = serialLeafChoice
                    ? MaPauseScope.root(spec.maId(), rootName, runtime.maTemplateOrDefault(),
                    MaNestedContext.depth(), MaNestedContext.parentKey(),
                    userText, modelUser, skipped.stream().map(ChildRunner::pauseMemberOfSkipped).toList(),
                    pauseNotes == null ? null : pauseNotes.gateway,
                    pauseNotes == null ? null : pauseNotes.judgeReasoning.toString(),
                    decisionJson,
                    roundPlan == null ? null : roundPlan.planId(),
                    roundPlan == null ? 1 : roundPlan.version())
                    : null;
            GateReworkPolicy gatePolicy = roundPlan == null ? null
                    : (planLayer ? GateReworkPolicy.ofLocked(plannedGates, intents)
                    : GateReworkPolicy.of(intents));
            /*
             * 执行本轮计划。动态加人只在这一层接：停等信号带「缺人走不下去」的触发标记、
             * 且开跑时开关打开时，才在落定点出补人确认卡；确认卡本身就是一次停等，
             * 名单与版本要等用户点「补上并继续」后的续跑才改，这里不会直接补人。
             */
            List<ChildOutcome> outcomes;
            try {
                outcomes = planLayer && !plannedMembers.isEmpty()
                        ? children.runPlanSteps(parent, modelUser, userText, userId, sessionId, deadlineNanos,
                        childProgress, trace, ChildRunner.childAgentParent(trace, route.id()), intents,
                        plannedMembers, runtime, pauseScope, serialLeafChoice, gatePolicy, spec, null)
                        : children.runFixedSequence(parent, modelUser, userText, userId, sessionId,
                        deadlineNanos, childProgress, trace, ChildRunner.childAgentParent(trace, route.id()),
                        intents, runtime, pauseScope, List.of(), null, serialLeafChoice, gatePolicy, spec);
            } catch (MaPauseSignal pause) {
                // 触发成立时这里不再返回：提议 + 这一版名单 + 确认卡已经推出去，控制流按停等上抛
                attemptDynamicAdd(pause, roundPlan, planLayer, candidates, cap, spec, runtime, parent,
                        intents, plannedMembers, userText, modelUser, userId, sessionId, deadlineNanos,
                        progress, pauseScope);
                /*
                 * 到顶卡用过后仍不通过，且没有可补的人：不再把旧选择卡挂回去，
                 * 直接按当前结论结束本轮。补人开关关闭 / 没有已启用交付候选都会走到这里。
                 */
                if (pause.state() != null && pause.state().isGateCapConsumed()) {
                    throw new TrialFailure(pause.state().getGateConclusion() == null
                            ? "检查到顶后仍不通过" : pause.state().getGateConclusion());
                }
                throw pause;
            }
            // 计划收口：任一成员无结论记 FAILED，全部完成记 DONE；不把失败成员伪装成通过
            if (roundPlan != null) {
                roundPlan.finish(outcomes);
            }
            // 所有执行步都没产出正文：整次 FAIL，不拿占位段假装成功
            if (!outcomes.isEmpty() && outcomes.stream().allMatch(outcome -> outcome.turn() == null)) {
                throw new TrialFailure("路由后串行全部子 Agent 均未完成，请检查子 Agent 配置或稍后重试");
            }
            List<ChildOutcome> all = new ArrayList<>(outcomes);
            assembler.appendSkippedOutcomes(skipped, "串行上限", cap, all);
            closeRoute(route, runtime, spec, all, decisionJson);
            List<String> notices = new ArrayList<>();
            List<RouteSegment> segments = new ArrayList<>();
            assembler.collect(all, notices, segments);
            /*
             * 未获允许的子不参与判路由，但必须在时间线留「已跳过」：
             * 只写 routeLine + notice，不塞进 all，避免改变终答口径。
             */
            assembler.appendBlocked(loaded.blocked(), userText, notices, segments);
            /*
             * 4) 收口：没开本轮计划时仍走 CONCAT / SUMMARIZE / VOTE。
             * 开了本轮计划则不再调终答模型，成功时由平台汇总出一张收口；失败也不再补旧终答。
             */
            AggregateOutcome aggregate = finishSerial(roundPlan, rootName, intents, outcomes, all, parent, spec,
                    parentLimits, runtime, userText, userId, sessionId, deadlineNanos, progress, trace, route.id());
            assembler.applyAggregate(segments, notices, aggregate);
            TrialTurn turn = aggregate.turn();
            List<String> lines = segments.stream().map(RouteSegment::routeLine).toList();
            return new RoutedTurn(String.join("；", lines), null, segments, notices, turn, null);
        } catch (MaPauseSignal pause) {
            // 停等不是失败：计划保持 EXECUTING，光标停在等待成员，下一句回复后续跑
            if (roundPlan != null) {
                roundPlan.pause();
            }
            route.ok("方案停等", null, null, "子专家等待用户回复", Map.of());
            throw pause;
        } catch (RuntimeException ex) {
            /*
             * 整轮失败：先收计划终态，再按原口径上抛；不留下永远执行中的计划卡。
             * 用户中断单独收成「已结束」，不能刷成失败，也不能让计划卡继续显示执行中。
             */
            if (roundPlan != null) {
                if (TrialFailure.isCancelled(ex)) {
                    roundPlan.cancel();
                } else {
                    roundPlan.fail(ex);
                }
            }
            log.warn("路由后串行执行失败 parentId={} type={} cause={}",
                    rootId, ex.getClass().getSimpleName(), CauseDigest.of(ex));
            route.error("路由后串行失败", ex);
            throw ex;
        } finally {
            MaRoundPlanScope.clear();
            RouteSpan.unbind(trace);
        }
    }

    /**
     * 入口以外的业务方案是否由方案主排人。
     *
     * <p>不看库里的协作模式，也不看「生成本轮计划」开关：旧的意图路由分发、以及开关关着的方案，
     * 开跑同样生成计划。入口模板和平台默认接待仍只做识别与分发。旧 Agent 试跑（没有方案来源）不在此列。
     *
     * @param spec 方案执行来源；可空
     * @return true 表示这一层应走方案主计划
     */
    public static boolean businessSchemePlans(MaRunSpec spec) {
        return spec != null
                && !spec.receptionDefault()
                && !AgentRuntimeConfig.isEntryRouterTemplate(spec.template());
    }

    /**
     * 是否在这一层生成本轮计划：入口以外的业务方案一律生成，且位于「可以直接停等」的层级。
     *
     * <p>为什么允许 depth=1：主页对话挂的是入口方案（智能网关），真正执行业务方案的是
     * 嵌套一层的方案拓扑。若这里只认根层，主页永远没有计划卡，停等却已在 depth=1 开启，
     * 就会出现「能停住、没计划、回复后重新选人」的错位。
     *
     * <p>depth=1 还必须同时满足：
     * <ul>
     *   <li>外层这条链只派了它一位（{@link SoleChainHolder}），否则停等快照无法覆盖兄弟分支；</li>
     *   <li>外层还没有绑定计划（{@link MaRoundPlanScope#current()} 为空），避免把外层业务方案的
     *       计划覆盖掉——两层业务方案嵌套不在本刀范围。</li>
     * </ul>
     * 智能网关 / 入口模板本身永不生成计划：入口只做识别与分发。
     * 并行还是串行不在方案上另选，由方案主写进本轮计划的依赖。
     *
     * @param spec          方案执行来源；旧 Agent 试跑为空
     * @param runtime       已归一化配置；入口以外不再用它决定是否生成计划
     * @param depth         当前嵌套层级
     * @param soleChain     外层是否只派了这一条链
     * @param planBound     当前线程是否已绑定外层计划
     * @return true 表示这一层应生成计划
     */
    static boolean planAllowedAtDepth(MaRunSpec spec, AgentRuntimeConfig runtime, int depth,
                                      boolean soleChain, boolean planBound) {
        if (!businessSchemePlans(spec)) {
            return false;
        }
        // runtime 留在签名上，既有调用点不用改形；入口以外是否排人不再读模板或开关
        if (depth == 0) {
            return true;
        }
        // 嵌套只放一层：再深既有兄弟分支丢失风险，也不在本刀验收范围
        return depth == 1 && soleChain && !planBound;
    }

    /**
     * 把方案主计划成员还原成可执行意图。
     *
     * @param members    计划成员（数组顺序只是名单排列，执行顺序看 dependsOn）
     * @param candidates 本轮候选
     * @param userText   用户原文（task 为空时的兜底子问）
     * @return 与 members 同序的意图
     * @throws TrialFailure 计划成员找不到候选（校验后不应发生）
     */
    private static List<RoutedIntent> intentsOfPlan(List<MaPlanMember> members, List<Candidate> candidates,
                                                    String userText) {
        Map<String, Candidate> byKey = new LinkedHashMap<>();
        for (Candidate candidate : candidates) {
            String key = candidate.route() == null ? null : candidate.route().getRouteKey();
            if (key != null && !key.isBlank()) {
                byKey.putIfAbsent(key.trim().toLowerCase(java.util.Locale.ROOT), candidate);
            }
        }
        List<RoutedIntent> intents = new ArrayList<>(members.size());
        for (int i = 0; i < members.size(); i++) {
            MaPlanMember member = members.get(i);
            Candidate candidate = byKey.get(member.key().toLowerCase(java.util.Locale.ROOT));
            if (candidate == null) {
                throw new TrialFailure("本轮计划成员「" + member.key() + "」已不在启用候选内，无法派工");
            }
            String task = member.task().isBlank() ? userText : member.task();
            intents.add(new RoutedIntent(candidate, task, "方案主本轮计划",
                    RouterTexts.serialRouteLine("本轮计划 ", candidate, i + 1, members.size())));
        }
        return intents;
    }

    /**
     * 由平台校验后的交回目标生成闸门声明。
     *
     * @param targets 闸门 key → 交付者 key
     * @param members 计划成员
     * @return 闸门声明；没有闸门时为空
     */
    private static List<MaPlanGate> gatesOfPlan(Map<String, String> targets, List<MaPlanMember> members) {
        if (targets == null || targets.isEmpty()) {
            return List.of();
        }
        List<MaPlanGate> gates = new ArrayList<>(targets.size());
        for (Map.Entry<String, String> entry : targets.entrySet()) {
            if (entry.getKey() == null || entry.getKey().isBlank()
                    || entry.getValue() == null || entry.getValue().isBlank()) {
                continue;
            }
            gates.add(new MaPlanGate(entry.getKey().trim(), entry.getValue().trim(),
                    SchemePlanRoster.DEFAULT_GATE_REWORK_ROUNDS, MaPlanGate.ON_EXHAUST_STOP));
        }
        return List.copyOf(gates);
    }

    private static SchemeRoundPlanTracker roundPlanTracker(MaRunSpec spec, AgentRuntimeConfig runtime,
                                                           List<RoutedIntent> intents,
                                                           List<MaPlanMember> plannedMembers,
                                                           List<MaPlanGate> plannedGates,
                                                           TrialProgress progress) {
        int depth = MaNestedContext.depth();
        if (!planAllowedAtDepth(spec, runtime, depth, SoleChainHolder.allows(),
                MaRoundPlanScope.current() != null)) {
            return null;
        }
        // 方案主已产出合法计划：直接锁定这份成员 / 依赖 / 闸门，不再从 intents 反推
        SchemeRoundPlanTracker tracker = plannedMembers != null && !plannedMembers.isEmpty()
                ? SchemeRoundPlanTracker.startPlanned(spec.maId(), depth, MaNestedContext.parentKey(),
                MaRoundPlanTurn.current(), plannedMembers, plannedGates, progress)
                : SchemeRoundPlanTracker.start(spec.maId(), depth, MaNestedContext.parentKey(),
                MaRoundPlanTurn.current(), intents, SchemePlanRoster.gatesOf(intents), progress);
        // 主及时纠错 / 动态加人都在本轮计划生成时锁定：运行中途改方案配置不影响这一轮
        return tracker == null ? null : tracker.mainCorrection(runtime.maTimelyCorrectionOn())
                .dynamicAdd(runtime.maDynamicAddOn());
    }

    /**
     * 落定点尝试动态加人：成立时只出「提议 + 这一版名单 + 确认卡」并停等。
     *
     * <p>只在本轮计划层、开跑时开关打开、且停等带「缺人走不下去」触发标记时进入。
     * 补人通过平台校验后**不改名单**：先撤回刚推出去的到顶卡，署一句方案主提议、
     * 显示这一版准备采用的名单，再挂确认卡真正停等。名单 / 版本 / 顶部计划条都要等用户确认。
     *
     * <p>任何一步不满足（包括补不出合法提议）都直接返回，调用方把原停等信号原样上抛，
     * 行为与开关关闭时一致；成立时不返回，控制流已经按停等上抛。
     *
     * @param pause      停等信号
     * @param roundPlan  本轮计划跟踪器；可空
     * @param planLayer  本轮是否处在计划层
     * @param candidates 本轮已启用候选
     * @param cap        平台人数上限
     * @param spec       方案执行来源
     * @param runtime    本轮运行配置
     * @param parent     编排根
     * @param intents    当前名单执行意图
     * @param members    当前计划成员
     * @param userText   本轮用户原文
     * @param modelUser  已注入记忆 / 近轮的上下文
     * @param userId     平台用户
     * @param sessionId  会话主键
     * @param deadlineNanos 父墙钟截止
     * @param progress   直播出口；可空
     * @param pauseScope 当前停等边界；可空
     * @throws MaPauseSignal 提议成立时：确认卡就是一次真的平台停等
     */
    private void attemptDynamicAdd(MaPauseSignal pause, SchemeRoundPlanTracker roundPlan,
                                   boolean planLayer, List<Candidate> candidates, int cap,
                                   MaRunSpec spec, AgentRuntimeConfig runtime, AgentDef parent,
                                   List<RoutedIntent> intents, List<MaPlanMember> members,
                                   String userText, String modelUser, long userId, long sessionId,
                                   long deadlineNanos, TrialProgress progress,
                                   MaPauseScope pauseScope) {
        if (dynamicAdd == null || !planLayer || roundPlan == null || !roundPlan.maDynamicAddOn()) {
            return;
        }
        MaPauseSnapshot snapshot = pause == null ? null : pause.state();
        if (snapshot == null || members.isEmpty()) {
            return;
        }
        // 平台只校验 / 不改名单：补不出合法结果就直接返回，由调用方按现网停等路径收口
        Optional<MaDynamicAdd.Revision> revision = dynamicAdd.attempt(snapshot, roundPlan, spec, runtime, parent,
                candidates, intents, userText, modelUser, userId, sessionId, deadlineNanos, progress, cap);
        if (revision.isEmpty()) {
            return;
        }
        MaDynamicAdd.Revision rev = revision.get();
        String trigger = snapshot.getMaDynamicAddTrigger() == null
                ? "" : snapshot.getMaDynamicAddTrigger().trim();
        /*
         * 方案主给出的只是「提议」，不是已生效的名单：
         * 这里只出「准备补谁 + 这一版名单」并挂确认卡真正停等，名单 / 版本 / 顶部计划条都不动。
         * 确认后的落地在续跑入口（{@link #applyConfirmedAdd}），首跑与续跑两条链都先问再补。
         */
        proposeAndPause(progress, roundPlan, snapshot, rev, trigger, pauseScope);
    }

    /**
     * 把一次补人提议推给直播并真正停等：提议短句 + 这一版名单 + 确认卡。
     *
     * <p>确认前纪律（硬性）：不 revise 计划、不升版本、不把新人写进计划、不派新人上场；
     * 顶部计划条仍是第一轮定好的那一版。到顶卡先撤回——本次停等不是到顶询问，而是「要不要补人」。
     *
     * <p>停等快照复用本次到顶停等的全部坐标（done / remaining / 闸门计数 / 计划版本），
     * 只把 choice 换成确认卡、把提议挂进 {@code maDynamicAddPending}：续跑时两者一起读，
     * 刷新与回放停在同一位置，用户的选择回执也照原有 CHOICE 事件口径落库。
     *
     * @param progress   直播出口；可空
     * @param roundPlan  本轮计划跟踪器
     * @param snapshot   本次到顶停等的快照（原地改写后上抛）
     * @param rev        方案主提议（整份新版本成员 + 追加键）
     * @param trigger    触发类型
     * @param pauseScope 停等边界；用于方案主署名
     * @throws MaPauseSignal 一定抛出：确认卡就是一次真的平台停等
     */
    private void proposeAndPause(TrialProgress progress, SchemeRoundPlanTracker roundPlan,
                                 MaPauseSnapshot snapshot, MaDynamicAdd.Revision rev, String trigger,
                                 MaPauseScope pauseScope) {
        // 到顶卡只为停等推过一次，本次停等换成确认卡：先撤回，避免直播里留一张点不动的旧卡
        if (progress != null) {
            progress.choiceRetract();
        }
        List<String> addedTitles = rev.addedTitles();
        int nextVersion = Math.max(2, roundPlan.version() + 1);
        String schemeName = pauseScope == null || pauseScope.schemeName() == null ? "" : pauseScope.schemeName();
        /*
         * 方案主提议短句 + 这一版完整名单：只写「准备补上」与「确认后升到第几版」，
         * 不写成已经补上、已经升版。名单随短句一起出来，加人环节才看得出这一版是谁。
         */
        /*
         * 规划条先原位更新：第一轮规划条保持开跑那一版，重排后的顺序只在它下面
         * 另起一小行。这一帧只带展示路线，不改名单、不升版本、不动任何已走步骤的状态。
         */
        roundPlan.showReplannedRoute(rev.replannedRoute(), rev.addedKeys());
        String text = MaDynamicAddTexts.proposalText(rev.noteLine(), rev.members(), rev.replannedRoute(),
                rev.addedKeys(), doneKeysOf(snapshot, trigger), nextVersion);
        AgentChoice confirm = MaDynamicAddTexts.confirmChoice(addedTitles);
        // 原到顶询问随提议一起挂起：用户选「不补」时原样交回，不偷偷补人、也不改写成补人卡
        AgentChoice origin = snapshot.getChoice();
        snapshot.setChoice(confirm);
        snapshot.setMaDynamicAddPending(new MaDynamicAddPending(trigger, nextVersion, rev.members(),
                rev.gates(), rev.addedKeys(), rev.replannedRoute(), origin));
        /*
         * 短句与确认卡同一个身份单元写出：卡问的是「要不要补这位」，它不占成员访次，
         * 只能落在这条短句下面。分两次发时，短句后面的选项帧会被外层参与者包装器改挂回方案，
         * 投影认不出这条短句就把卡丢掉——直播没有、刷新却有。这里让它们一起出站，
         * 直播位置与落库顺序（短句 → 名单 → 卡）一致。
         */
        ChildRunner.emitMainNote(progress, new MaMainNote(roundPlan.planId() + "-add-propose-" + nextVersion,
                schemeName, text, rev.reasoning()), confirm.awaiting());
        log.info("方案动态加人待确认 planId={} version={} added={} trigger={}",
                roundPlan.planId(), nextVersion, rev.addedKeys(), trigger);
        throw new MaPauseSignal(snapshot);
    }

    /**
     * 用户在确认卡上点了「补上并继续」：把挂起的提议落到本轮计划上。
     *
     * <p>这是**唯一**改名单的地方：同一 planId 版本 +1，成员换成模型给出的整份新计划，
     * 闸门触发时顺带给这一处闸门一轮新的复检预算（否则补完第一次复检就又是到顶）。
     * 顶部第一轮规划条仍按开跑成员画，补上的人由 addedKeys 挡在外面。
     *
     * <p>只做「计划侧」：续跑队列按新计划顺序跳过已交卷成员，由调用方派工。
     * 本方法不派工、不跑模型、不写成员卡。
     *
     * @param state     本次续跑读出的等待快照（含挂起提议）
     * @param roundPlan 本轮计划跟踪器
     * @param candidates 当前已启用候选（追加成员必须仍在这里）
     * @param userText  本轮用户原文（追加成员没有子任务时兜底）
     * @return 已落地的追加信息；没有挂起提议时为空
     * @throws TrialFailure 提议在但追加成员已停用 / 被移出方案，无法落地
     */
    public Optional<ConfirmedAdd> applyConfirmedAdd(MaPauseSnapshot state, SchemeRoundPlanTracker roundPlan,
                                                    List<Candidate> candidates, String userText) {
        if (state == null || roundPlan == null) {
            return Optional.empty();
        }
        MaDynamicAddPending pending = state.getMaDynamicAddPending();
        if (pending == null || !pending.usable()) {
            return Optional.empty();
        }
        List<RoutedIntent> addedIntents = new ArrayList<>(pending.addedKeys().size());
        for (String key : pending.addedKeys()) {
            Candidate candidate = candidateOf(candidates, key);
            if (candidate == null) {
                // 确认了却补不进人：明确失败，不能静默按原名单续跑把这次确认吞掉
                throw new TrialFailure("补人已确认，但新增成员「" + pending.titleOf(key)
                        + "」已停用或被移出方案，无法继续这条运行");
            }
            String task = pending.taskOf(key);
            addedIntents.add(new RoutedIntent(candidate, task.isBlank() ? userText : task,
                    "方案主动态补人", RouterTexts.serialRouteLine("动态补人 ", candidate,
                    roundPlan.plan().size() + addedIntents.size() + 1,
                    roundPlan.plan().size() + pending.addedKeys().size())));
        }
        // 同一 planId 版本 +1：计划卡原位升版，历史那版不被改写。
        // 展示路线就是模型这次给出的计划；旧等待行没有路线时退回这一版成员顺序。
        List<MaPlanMember> route = pending.replannedRoute().isEmpty()
                ? pending.members() : pending.replannedRoute();
        int version = roundPlan.revise(pending.members(), pending.gates(), route, pending.addedKeys());
        boolean gateTrigger = MaDynamicAddTexts.TRIGGER_GATE_EXHAUSTED.equals(pending.trigger());
        if (gateTrigger) {
            roundPlan.resetRework(state.pausedKey());
        }
        // 提议已落地：清掉挂起项，后续若再停等不会重复应用同一份提议
        state.setMaDynamicAddPending(null);
        log.info("方案动态加人已确认 planId={} version={} added={} trigger={}",
                roundPlan.planId(), version, pending.addedKeys(), pending.trigger());
        return Optional.of(new ConfirmedAdd(addedIntents, pending.addedKeys(), gateTrigger, version));
    }

    /**
     * 补人确认后还要上场的成员。
     *
     * <p>按模型给出的计划顺序走，已经交卷的成员不重跑。排在新人后面、
     * 还没算完成的步骤（例如要再看一遍的检查）会留在队列里。
     *
     * @param plan         模型给出的整份计划
     * @param finishedKeys 已经交卷、本轮不重跑的成员键
     * @return 还要执行的成员，顺序与计划一致
     */
    public static List<MaPlanMember> pendingAfterAdd(List<MaPlanMember> plan,
                                                     java.util.Collection<String> finishedKeys) {
        Set<String> done = new LinkedHashSet<>();
        if (finishedKeys != null) {
            for (String key : finishedKeys) {
                if (key != null && !key.isBlank()) {
                    done.add(key.trim().toLowerCase(java.util.Locale.ROOT));
                }
            }
        }
        List<MaPlanMember> pending = new ArrayList<>();
        for (MaPlanMember member : plan == null ? List.<MaPlanMember>of() : plan) {
            if (member == null || member.key() == null || member.key().isBlank()) {
                continue;
            }
            if (done.contains(member.key().trim().toLowerCase(java.util.Locale.ROOT))) {
                continue;
            }
            pending.add(member);
        }
        return List.copyOf(pending);
    }

    /**
     * 这次回复是不是在动态加人确认卡上点了「补上并继续」。
     *
     * <p>续跑入口用它分流：确认才真正改名单；其它回复（含「不补」与含糊自填）一律按不补处理，
     * 回到原来的到顶路径——确认前不补人是硬边界，宁可多问一次，也不偷偷加人。
     *
     * @param state 等待快照
     * @param reply 用户回复文案
     * @return true 表示可以补人
     */
    public static boolean dynamicAddConfirmed(MaPauseSnapshot state, String reply) {
        if (state == null || state.getMaDynamicAddPending() == null) {
            return false;
        }
        return MaDynamicAddTexts.confirmedAdd(state.getChoice(), reply);
    }

    /**
     * 在不越过停等的前提下找回提议的候选。
     *
     * @param candidates 本轮候选
     * @param key        追加成员路由键
     * @return 候选；不在本轮候选内时为空
     */
    private static Candidate candidateOf(List<Candidate> candidates, String key) {
        if (candidates == null || key == null || key.isBlank()) {
            return null;
        }
        for (Candidate candidate : candidates) {
            String routeKey = candidate == null || candidate.route() == null
                    ? "" : candidate.route().getRouteKey();
            if (routeKey != null && key.trim().equalsIgnoreCase(routeKey.trim())) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * 补人判定用的「已交卷」成员键：快照 done + 主纠错触发时刚被交回的那位。
     *
     * @param pause   停等快照
     * @param trigger 触发类型
     * @return 小写无关的成员键集合
     */
    private static Set<String> doneKeysOf(MaPauseSnapshot pause, String trigger) {
        Set<String> keys = new LinkedHashSet<>();
        for (MaPauseMember member : pause.getDone() == null ? List.<MaPauseMember>of() : pause.getDone()) {
            if (member != null && member.getRouteKey() != null && !member.getRouteKey().isBlank()) {
                keys.add(member.getRouteKey().trim().toLowerCase(java.util.Locale.ROOT));
            }
        }
        if (MaDynamicAddTexts.TRIGGER_MAIN_EXHAUSTED.equals(trigger) && !pause.pausedKey().isEmpty()) {
            keys.add(pause.pausedKey().toLowerCase(java.util.Locale.ROOT));
        }
        return keys;
    }

    /**
     * 一次已确认（已落地）的动态加人。
     *
     * @param addedIntents 本次追加成员的执行意图（顺序与追加键一致）
     * @param addedKeys    本次追加成员路由键
     * @param gateTrigger  true 表示闸门回修到顶触发：新人先交卷、随后复检同一闸门
     * @param version      落地后的计划版本
     */
    public record ConfirmedAdd(List<RoutedIntent> addedIntents, List<String> addedKeys,
                               boolean gateTrigger, int version) {
    }

    /**
     * 停等恢复后的续跑也在落定点出补人确认卡。
     *
     * <p>首跑与续跑必须用同一套判断：开关、候选、硬顶、补人提示词与校验全部复用
     * {@code attemptDynamicAdd}。触发标记只从本次抛出的停等异常里取，不读等待行——
     * 它本来就不落库。补不出来时直接返回，由调用方按现网停等路径收口；
     * 成立时不返回，确认卡已经推出去并按停等上抛。
     *
     * @param pause      本次续跑抛出的停等异常
     * @param roundPlan  续跑恢复的计划跟踪器
     * @param candidates 本轮已启用候选
     * @param spec       方案执行来源
     * @param runtime    本轮运行配置（补人开关也从这里读）
     * @param parent     编排根
     * @param intents    当前续跑队列（与计划顺序一致）
     * @param userText   本轮用户原文
     * @param modelUser  已注入记忆 / 近轮的上下文
     * @param userId     平台用户
     * @param sessionId  会话主键
     * @param deadlineNanos 父墙钟截止
     * @param progress   直播出口；可空
     * @param pauseScope 当前停等边界
     * @throws MaPauseSignal 提议成立时按确认卡停等上抛
     */
    public void attemptDynamicAddOnResume(MaPauseSignal pause, SchemeRoundPlanTracker roundPlan,
                                          List<Candidate> candidates, MaRunSpec spec,
                                          AgentRuntimeConfig runtime, AgentDef parent,
                                          List<RoutedIntent> intents, String userText,
                                          String modelUser, long userId, long sessionId,
                                          long deadlineNanos, TrialProgress progress,
                                          MaPauseScope pauseScope) {
        if (roundPlan == null) {
            return;
        }
        /*
         * 续跑只认本次停等异常带的「到顶」触发：缺结论再补一次、需用户确认、普通询问
         * 都不补人。等待行不落触发标记，不能从库里的等待行倒推。
         */
        String trigger = pause == null || pause.state() == null
                || pause.state().getMaDynamicAddTrigger() == null
                ? "" : pause.state().getMaDynamicAddTrigger().trim();
        if (!MaDynamicAddTexts.TRIGGER_GATE_EXHAUSTED.equals(trigger)
                && !MaDynamicAddTexts.TRIGGER_MAIN_EXHAUSTED.equals(trigger)) {
            return;
        }
        attemptDynamicAdd(pause, roundPlan, true, candidates,
                runtime == null ? 0 : runtime.maxRouteChildrenOrDefault(),
                spec, runtime, parent, intents, roundPlan.plan().members(),
                userText, modelUser, userId, sessionId, deadlineNanos, progress, pauseScope);
    }

    /**
     * 串行结束后的收口。
     *
     * <p>没有本轮计划时原样调用终答汇总。有本轮计划时不再调用它：成功由
     * {@link RoundPlanClosing} 出一张平台汇总，失败 / 取消 / 停等走不到这里或被组装器拒绝。
     * 返回的回合压住助手正文，避免时间线再补一条「方案结论」。
     *
     * @param roundPlan     本轮计划；未开启时为空
     * @param schemeName    方案展示名
     * @param intents       计划名单
     * @param outcomes      实际跑完的回合（不含上限跳过）
     * @param forAnswer     交给旧终答的全量结果（含跳过）
     * @param parent        编排根
     * @param spec          方案来源
     * @param parentLimits  父上限
     * @param runtime       运行配置
     * @param userText      用户原问
     * @param userId        平台用户
     * @param sessionId     会话
     * @param deadlineNanos 父墙钟
     * @param progress      直播出口
     * @param trace         观测范围
     * @param routeSpan     本段 span
     * @return 终答或被压住的空回合
     */
    AggregateOutcome finishSerial(SchemeRoundPlanTracker roundPlan, String schemeName, List<RoutedIntent> intents,
                                  List<ChildOutcome> outcomes, List<ChildOutcome> forAnswer, AgentDef parent,
                                  MaRunSpec spec, EffectiveLimits parentLimits, AgentRuntimeConfig runtime,
                                  String userText, long userId, long sessionId, long deadlineNanos,
                                  TrialProgress progress, ObsTraceScope trace, Long routeSpan) {
        if (roundPlan == null) {
            return answers.finishAnswer(parent, spec, parentLimits, runtime, userText, forAnswer, intents, userId,
                    sessionId, deadlineNanos, progress, trace, routeSpan);
        }
        // 成功与否由组装器看光标和闸门；这里只保证不再调终答模型。
        // 综述开关打开时先不推：等综述返回后再推最终那一张，页面不会先闪平台拼接
        boolean awaitSummary = runtime != null && runtime.maModelSummaryOn();
        RoundPlanClosing.Document closing = RoundPlanClosing.emit(roundPlan, schemeName,
                RoundPlanClosing.fromIntents(intents, outcomes), progress, !awaitSummary);
        appendModelSummary(closing, parent, spec, runtime, userId, sessionId, deadlineNanos, progress);
        TrialTurn quiet = new TrialTurn();
        quiet.setAssistantSuppressed(true);
        quiet.setAssistantText("");
        return new AggregateOutcome(quiet, List.of(), null, -1);
    }

    /**
     * 平台汇总之后补一次模型综述（仅方案开关打开且本轮真的出了收口时）。
     *
     * <p>调用顺序固定：{@link RoundPlanClosing#emit} 先形成平台收口但不推页面，再请求综述。
     * 成功时把综述与这次调用自己的思考挂回同一张 {@code ma-close-} 卡再推出去，
     * 直播第一张收口就是「模型思考 → 综述正文 → 产物」。
     * 模型缺失 / 超时 / 空回复 / 出站异常再把压着的平台拼接推出去，
     * 不改变整轮已成功收口的结论，也不重跑成员或挡产物。
     * 开关关着不会进这里，平台拼接已在 {@code emit} 时推过。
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
    private void appendModelSummary(RoundPlanClosing.Document closing, AgentDef parent, MaRunSpec spec,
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
            // 没挂上综述（失败、空回复、模型不可用，或调用中途抛出）：这时才推平台拼接
            if (!attached) {
                RoundPlanClosing.publishHeld(closing.planId(), progress);
            }
        }
    }

    /**
     * 路由后串行的总控说明：说明「判路由 → 本轮计划 → 串行」、上下文口径与被跳过的原因。
     *
     * @param planned      本轮计划实际执行步数（计划顺序即派工顺序）
     * @param routed       判路由原始命中数（只作参考，不再等于计划步数）
     * @param skipped      超出上限被跳过的步数
     * @param cap          配置的串行上限（复用 maxRouteChildren）
     * @param priorSummary 是否按前置摘要拼后步输入
     * @param dependencyDispatch 是否按 dependsOn 派工（新计划）；旧计划仍按名单顺序串行
     * @return 中文说明
     */
    private static String sequencePlanLine(int planned, int routed, int skipped, int cap,
                                           boolean priorSummary, boolean dependencyDispatch) {
        StringBuilder line = new StringBuilder("路由后串行：本轮计划 ")
                .append(Math.max(1, planned)).append(" 步")
                .append("（判路由命中 ").append(Math.max(0, routed)).append(" 个）")
                .append(dependencyDispatch ? "，按依赖派工（互不依赖的成员同时开跑）" : "，按计划顺序串行执行");
        line.append(priorSummary ? "（后步会看到依赖成员的成文结论）" : "（上下文隔离，后步看不到前置正文）");
        if (skipped > 0) {
            line.append("；另 ").append(skipped).append(" 个超出串行上限 ").append(cap).append(" 已跳过");
        }
        return line.toString();
    }

    /**
     * 关闭路由后串行的根 ROUTE：写实际模板 / 汇总策略 / 上下文策略与失败跳过计数。
     *
     * <p>与固定模板的关键差别：本模板<b>确实调用了</b>判路由 LLM，因此绝不写
     * {@code ma.skip_judge}；泳道据模板码区分「JUDGE 后串行」与「无判路由」。
     *
     * @param route        根 ROUTE
     * @param runtime      运行配置
     * @param spec         方案来源；可空
     * @param outcomes     本轮全部子结果（含跳过占位）
     * @param decisionJson 决策块 JSON
     */
    private void closeRoute(RouteSpan route, AgentRuntimeConfig runtime, MaRunSpec spec,
                            List<ChildOutcome> outcomes, String decisionJson) {
        int ok = 0;
        int fail = 0;
        int skipped = 0;
        for (ChildOutcome outcome : outcomes) {
            if (outcome.skipped()) {
                skipped++;
            } else if (outcome.error() != null) {
                fail++;
            } else {
                ok++;
            }
        }
        StringBuilder brief = new StringBuilder("路由后串行×").append(outcomes.size());
        if (fail > 0) {
            brief.append("（失败 ").append(fail).append("）");
        }
        if (skipped > 0) {
            brief.append("（跳过 ").append(skipped).append("）");
        }
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("ma.template", runtime.maTemplateOrDefault());
        attrs.put("ma.aggregate", runtime.answerModeEnum().name());
        attrs.put("ma.context", runtime.maContextPolicyOrDefault());
        // 绑根没有合成根步骤：方案标识补在这里，按 ma.def_id 检索时不会漏
        attrs.putAll(RouterObs.maAttrs(spec));
        // 共享草稿只写键数 / 冲突次数（有则显示），不写任何 key / value 正文
        attrs.putAll(RouterObs.scratchAttrs());
        route.ok("路由后串行完成 " + ok + " 子", decisionJson, null, brief.toString(), attrs);
    }
}
