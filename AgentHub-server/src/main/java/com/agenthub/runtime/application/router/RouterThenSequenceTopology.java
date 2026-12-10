package com.agenthub.runtime.application.router;

import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.agent.domain.model.AgentRuntimeConfig;
import com.agenthub.obs.domain.ObsTraceHolder;
import com.agenthub.obs.domain.ObsTraceScope;
import com.agenthub.runtime.application.RouterTrialExecutor.RouteSegment;
import com.agenthub.runtime.application.RouterTrialExecutor.RoutedTurn;
import com.agenthub.runtime.domain.model.EffectiveLimits;
import com.agenthub.runtime.domain.model.MaPlanGate;
import com.agenthub.runtime.domain.model.MaPlanMember;
import com.agenthub.runtime.domain.model.MaRunSpec;
import com.agenthub.runtime.domain.model.TrialTurn;
import com.agenthub.runtime.domain.service.CauseDigest;
import com.agenthub.runtime.domain.service.RouteDecisionParser;
import com.agenthub.runtime.domain.service.SoleChainHolder;
import com.agenthub.runtime.domain.service.TrialFailure;
import com.agenthub.runtime.domain.service.TrialProgress;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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
        // 本轮计划只在业务方案打开；智能网关 / 旧方案 / 嵌套层保持现网行为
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
             * 本轮计划层：业务方案 + 路由后串行 + 方案开关打开，且位于可直接停等的层级。
             * 打开后不再走「判路由命中 → 代码按候选顺序组名单」，而是让方案主一次产出
             * 结构化计划（成员、顺序、依赖）；判路由调用直接跳过，避免两套排人逻辑打架。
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
                            RouterTexts.serialRouteLine("路由后串行 ", base.candidate(), i + 1, picked.size())));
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
                                    + cap));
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
            List<ChildOutcome> outcomes = planLayer && !plannedMembers.isEmpty()
                    ? children.runPlanSteps(parent, modelUser, userText, userId, sessionId, deadlineNanos,
                    childProgress, trace, ChildRunner.childAgentParent(trace, route.id()), intents,
                    plannedMembers, runtime, pauseScope, serialLeafChoice, gatePolicy, spec)
                    : children.runFixedSequence(parent, modelUser, userText, userId, sessionId,
                    deadlineNanos, childProgress, trace, ChildRunner.childAgentParent(trace, route.id()), intents,
                    runtime, pauseScope, List.of(), null, serialLeafChoice, gatePolicy, spec);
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
     * 是否在这一层生成本轮计划：业务方案 + 路由后串行 + 方案开关打开，
     * 且位于「可以直接停等」的层级。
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
     *
     * @param spec          方案执行来源；旧 Agent 试跑为空
     * @param runtime       已归一化配置
     * @param depth         当前嵌套层级
     * @param soleChain     外层是否只派了这一条链
     * @param planBound     当前线程是否已绑定外层计划
     * @return true 表示这一层应生成计划
     */
    static boolean planAllowedAtDepth(MaRunSpec spec, AgentRuntimeConfig runtime, int depth,
                                      boolean soleChain, boolean planBound) {
        if (spec == null || spec.receptionDefault()
                || AgentRuntimeConfig.isEntryRouterTemplate(spec.template())
                || !AgentRuntimeConfig.TEMPLATE_ROUTER_THEN_SEQUENCE.equals(spec.template())
                || !runtime.isRouterThenSequence() || !runtime.maRoundPlanOn()) {
            return false;
        }
        // 方案自带配置是「执行时覆盖 config」的权威口径：两处任一说关闭都不生成，
        // 避免上游传入的 runtime 与方案实际模板 / 开关不一致时凭空多出计划卡
        AgentRuntimeConfig specRuntime = spec.runtime();
        if (specRuntime != null && (!specRuntime.isRouterThenSequence() || !specRuntime.maRoundPlanOn())) {
            return false;
        }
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
        // 主及时纠错在本轮计划生成时锁定：运行中途改方案配置不影响这一轮
        return tracker == null ? null : tracker.mainCorrection(runtime.maTimelyCorrectionOn());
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
        // 成功与否由组装器看光标和闸门；这里只保证不再调终答模型
        RoundPlanClosing.Document closing = RoundPlanClosing.emit(roundPlan, schemeName,
                RoundPlanClosing.fromIntents(intents, outcomes), progress);
        appendModelSummary(closing, parent, spec, runtime, userId, sessionId, deadlineNanos, progress);
        TrialTurn quiet = new TrialTurn();
        quiet.setAssistantSuppressed(true);
        quiet.setAssistantText("");
        return new AggregateOutcome(quiet, List.of(), null, -1);
    }

    /**
     * 平台汇总之后补一次模型综述（仅方案开关打开且本轮真的出了收口时）。
     *
     * <p>调用顺序固定：{@link RoundPlanClosing#emit} 先形成平台收口，成功后再请求综述；
     * 综述与这次调用自己的思考一起挂回同一张 {@code ma-close-} 卡，不另起成员卡。
     * 成功时卡片顺序为「模型思考 → 综述正文 → 产物」，不再渲染平台拼接；
     * 模型缺失 / 超时 / 空回复一律降级为平台拼接，不改变整轮已成功收口的结论，
     * 也不重跑成员或挡产物。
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
        Optional<AnswerAggregator.RoundSummary> summary =
                answers.summarizeRoundClosing(parent, spec, closing.bodyJson(), userId, sessionId, deadlineNanos);
        summary.ifPresent(result -> RoundPlanClosing.attachModelSummary(
                closing.planId(), result.text(), result.thinking(), progress));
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
