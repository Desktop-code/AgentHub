package com.agenthub.runtime.application.router;

import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.agent.domain.model.AgentRunMode;
import com.agenthub.agent.domain.model.AgentRuntimeConfig;
import com.agenthub.obs.domain.ObsTraceScope;
import com.agenthub.runtime.domain.model.AgentChoice;
import com.agenthub.runtime.domain.model.ChoiceCapture;
import com.agenthub.runtime.domain.model.GateResultCapture;
import com.agenthub.runtime.domain.model.MaGateResult;
import com.agenthub.runtime.domain.model.MemberConclusion;
import com.agenthub.runtime.domain.model.MemberConclusionCapture;
import com.agenthub.runtime.domain.model.MaMainNote;
import com.agenthub.runtime.domain.model.MaMainVerdict;
import com.agenthub.runtime.domain.model.MaPauseMember;
import com.agenthub.runtime.domain.model.MaPlanMember;
import com.agenthub.runtime.domain.model.MaRunSpec;
import com.agenthub.runtime.domain.service.CauseDigest;
import com.agenthub.runtime.domain.service.ChoiceCaptureHolder;
import com.agenthub.runtime.domain.service.FixedSequenceContext;
import com.agenthub.runtime.domain.service.GateResultCaptureHolder;
import com.agenthub.runtime.domain.service.GateVerdictText;
import com.agenthub.runtime.domain.service.MemberConclusionCaptureHolder;
import com.agenthub.runtime.domain.service.limit.LimitHitReasons;
import com.agenthub.runtime.domain.service.SoleChainHolder;
import com.agenthub.runtime.domain.service.TrialFailure;
import com.agenthub.runtime.domain.service.TrialProgress;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.agenthub.runtime.infra.agentscope.ReActTrialExecutor;

/**
 * 固定串行链：队列、闸门回修回放、主纠错交回与续跑重建。所属域：runtime 的 application。
 *
 * <p>{@link SequenceStep} 与 {@link SequenceKind} 是同包类型，停等快照和计划调度只引用类型。
 * 循环顺序保持：中断、墙钟、本步路由、子执行、停等快照、前置摘要、日记、回修或主纠错入队。
 * 公开 {@code runFixedSequence} 仍由 {@link ChildRunner} 转发。
 */
final class ChildSequenceRunner {

    private static final Logger log = LoggerFactory.getLogger(ChildSequenceRunner.class);

    /** 子执行；与门面共用同一份 */
    private final ChildExecutor executor;

    /** 主及时纠错复用方案模型；与门面同一份 */
    private final ReActTrialExecutor react;

    /** 方案模型解析；可空 */
    private final AnswerAggregator answers;

    /**
     * @param executor 子执行
     * @param react    单轮模型调用
     * @param answers  方案模型解析；可空
     */
    ChildSequenceRunner(ChildExecutor executor, ReActTrialExecutor react, AnswerAggregator answers) {
        this.executor = executor;
        this.react = react;
        this.answers = answers;
    }

    /**
     * @param intent 成员意图
     * @return 普通步（用于前置摘要与计划步骤收口）
     */
    static SequenceStep normalSequenceStep(RoutedIntent intent) {
        return new SequenceStep(intent, RoutedIntent.intentKey(intent), SequenceKind.NORMAL, "", "", List.of(), "", false);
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
        return runFixedSequence(parent, modelUser, userText, userId, sessionId, deadlineNanos, progress,
                trace, childParent, intents, runtime, pauseScope, seedPrior, firstModelTextOverride, leafChoice,
                gatePolicy, spec, stepSources, resumePassFirst, false);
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
        return runFixedSequenceInternal(parent, modelUser, userText, userId, sessionId, deadlineNanos, progress,
                trace, childParent, intents, runtime, pauseScope, seedPrior, firstModelTextOverride, leafChoice,
                gatePolicy, spec, stepSources, resumePassFirst, null, false, null, null, null,
                roundDeliveryInput);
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
    List<ChildOutcome> runFixedSequenceInternal(AgentDef parent, String modelUser, String userText,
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
                                                        Set<String> reworkBusyKeys, boolean roundDeliveryInput) {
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
                        handoffMulti, firstModelTextOverride, index, roundDeliveryInput);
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
                    outcome = executor.runOneChild(parent, intent, modelUser, userText, userId, sessionId, deadlineNanos,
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
                                ChildExecutor.rootId(parent), step.stepKey());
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
                                ChildExecutor.rootId(parent), step.stepKey(), ex.getClass().getSimpleName(),
                                CauseDigest.of(ex));
                        throw ex;
                    }
                    // 其余执行失败保留「失败继续」：压成占位段，后续步仍能看到「该步未完成」而不是整条序列中断
                    log.warn("固定串行第 {} 步失败 agentId={} type={} cause={}", index + 1,
                            ChildExecutor.rootId(parent), ex.getClass().getSimpleName(), CauseDigest.of(ex));
                    outcome = ChildOutcome.failed(intent, TrialFailure.userText(ex, "子 Agent 执行失败"))
                            .withParticipant(NestedAttribution.viewOf(intent));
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
                boolean pausedAtMember = pauseScope != null && leafChoice && ChildExecutor.capturedChoice() != null;
                if (gateResult != null && gateResult.displayLine().length() > 0 && outcome.turn() != null) {
                    // 这次的展示句写在这次的终稿上。询问同时发生时也要留下，不能等停等把结论丢掉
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
                                ? ChildOutcome.assistantOf(outcome) : String.join("；", gateResult.unmet());
                        List<SequenceStep> remainingSteps = index + 1 < queue.size()
                                ? new ArrayList<>(queue.subList(index + 1, queue.size())) : List.of();
                        MaPauseSignal concluded = ChildPauseSnapshots.buildPlanPauseSnapshot(pauseScope, roundPlan, gatePolicy,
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
                            AgentChoice asked = ChildExecutor.capturedChoice();
                            gateChoice = asked != null && asked.usable()
                                    ? asked : GateReworkPolicy.missingChoice(missingRetries);
                        }
                        ChildPauseSnapshots.publishChoice(gateChoice, progress);
                        pausedAtMember = pauseScope != null && leafChoice && ChildExecutor.capturedChoice() != null;
                        /*
                         * 回修轮次到顶才算「缺人且走不下去」：缺结构化结论 / 需用户确认 /
                         * 缺未满足条件都可以靠补一句结论继续，不触发动态加人。
                         */
                        if (MaDynamicAddTexts.TRIGGER_GATE_EXHAUSTED_NOTE.equals(gateDecision.note())) {
                            dynamicAddTrigger = MaDynamicAddTexts.TRIGGER_GATE_EXHAUSTED;
                            // 原因只带检查列出的未满足条件：补人提示词要的是缺口，不是整篇检查正文
                            dynamicAddReason = gateResult == null || gateResult.unmet().isEmpty()
                                    ? ChildOutcome.assistantOf(outcome) : String.join("；", gateResult.unmet());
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
                        ChildPauseSnapshots.publishChoice(MemberConclusionTexts.missingChoice(RoutedIntent.labelOf(intent), missingRetries), progress);
                        pausedAtMember = pauseScope != null && leafChoice && ChildExecutor.capturedChoice() != null;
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
                        ? RoutedIntent.labelOf(queue.get(index + 1).intent())
                        : (handoffNextLabel == null ? "" : handoffNextLabel.trim());
                if (correction != null && !gateStep && !pausedAtMember
                        && (step.kind() == SequenceKind.NORMAL || step.kind() == SequenceKind.MAIN_FIX)
                        && !SchemePlanRoster.isAskOnly(intent.candidate())
                        && !handoffLabel.isBlank()
                        && outcome.turn() != null && !outcome.skipped()) {
                    // 同一成员已交回次数：与闸门回修分开计，到顶就不再自动打回
                    int mains = roundPlan.mainCorrectionCount(step.stepKey());
                    MaMainVerdict verdict = correction.judge(RoutedIntent.questionOf(intent, userText), RoutedIntent.labelOf(intent),
                            ChildOutcome.assistantOf(outcome));
                    // 每条交接一个稳定 id：直播与回放同形，前一条的思考不会串到后一条
                    String mainId = NestedAttribution.participantIdOf(MaNestedContext.depth(), MaNestedContext.parentKey(), "main")
                            + "-" + step.stepKey() + "-" + (mains + 1);
                    if (verdict.needUser()) {
                        // 偏离大到可能是任务被理解错：不擅自打回、不换人，先问用户
                        AgentChoice ask = MaMainCorrectionTexts.misunderstoodChoice(RoutedIntent.labelOf(intent),
                                verdict.reason());
                        pauseAtMainChoice(ask, pauseScope, leafChoice, progress);
                        pausedAtMember = true;
                    } else if (verdict.deviated() && mains >= MaMainCorrection.MASTER_CORRECTION_CAP
                            && !(step.resumePassOnce() && step.kind() == SequenceKind.NORMAL)) {
                        /*
                         * 连续交回到顶仍严重偏离：停下来问用户，不换人、不无限循环。
                         * 例外只有一种：用户已经明确答复后、由续跑入口打上 resumePassOnce 的那一步普通步，
                         * 让这位成员先按用户的话再交一次；之后补偏离仍到顶就照常停问。
                         * 禁止用 index==0 推断——新计划第一位到顶必须停问，中间位置续跑也不能漏放。
                         */
                        AgentChoice ask = MaMainCorrectionTexts.exhaustedChoice(RoutedIntent.labelOf(intent), mains,
                                verdict.reason());
                        pauseAtMainChoice(ask, pauseScope, leafChoice, progress);
                        pausedAtMember = true;
                        dynamicAddTrigger = MaDynamicAddTexts.TRIGGER_MAIN_EXHAUSTED;
                        dynamicAddReason = verdict.reason();
                    } else if (verdict.deviated()) {
                        mainReason = verdict.reason();
                        mainNote = new MaMainNote(mainId, schemeName,
                                mains == 0 ? MaMainCorrectionTexts.deviationLine(RoutedIntent.labelOf(intent))
                                        : MaMainCorrectionTexts.deviationAgainLine(RoutedIntent.labelOf(intent)),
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
                        MaMainCorrection.emitMainNote(progress, mainNote);
                    }
                }
                if (planBound && !pausedAtMember && !step.stepKey().isEmpty()) {
                    roundPlan.afterStepAt(step.stepKey(), outcome);
                }
                if (pausedAtMember) {
                    MaPauseSignal signal;
                    if (planBound) {
                        // 剩余队列按 SequenceStep 原样进快照，续跑才能重建补课 / 复检 / 主纠错
                        List<SequenceStep> remainingSteps = index + 1 < queue.size()
                                ? new ArrayList<>(queue.subList(index + 1, queue.size()))
                                : List.of();
                        signal = ChildPauseSnapshots.buildPlanPauseSnapshot(pauseScope, roundPlan, gatePolicy,
                                pauseRoster != null ? pauseRoster : intents, step,
                                remainingSteps, outcome, ChildExecutor.capturedChoice(), outcomes, sessionId, null,
                                dynamicAddTrigger, dynamicAddReason);
                    } else {
                        signal = ChildPauseSnapshots.buildPauseSnapshot(pauseScope, intentsOf(queue), index, outcomes,
                                ChildExecutor.capturedChoice(), sessionId);
                    }
                    // 询问和结构化结论同时存在：结论留在这次的成员上，答完交付方式后才能交回或继续检查
                    stampRecordedGate(signal, gateStep, gateResult);
                    throw signal;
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
                    RoutedIntent fixVisit = RoutedIntent.withRouteLine(intent,
                            MaMainCorrectionTexts.deviationLine(RoutedIntent.labelOf(intent)));
                    queue.add(index + 1, new SequenceStep(fixVisit, step.stepKey(), SequenceKind.MAIN_FIX,
                            "", step.stepKey(), mainReason == null ? List.of() : List.of(mainReason),
                            ChildOutcome.assistantOf(outcome), false));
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
                            ChildOutcome.latestOutcome(outcomes, ticket.reworkToKey()), outcome, deliverer, gate,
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
        RoutedIntent deliverVisit = RoutedIntent.withRouteLine(deliverer, GateReworkTexts.reworkLine(RoutedIntent.labelOf(deliverer)));
        RoutedIntent recheckVisit = RoutedIntent.withRouteLine(gate, GateReworkTexts.recheckLine(RoutedIntent.labelOf(gate)));
        List<MaPlanMember> order = PlanReworkReplay.order(roundPlan.plan().members(), ticket.reworkToKey(),
                ticket.gateKey(), busyKeys);
        List<SequenceStep> steps = new ArrayList<>(Math.max(2, order.size()));
        for (MaPlanMember member : order) {
            if (member.key().equals(ticket.reworkToKey())) {
                // previousGateText 存交付者上一版正文：续跑时靠它只补缺口
                steps.add(new SequenceStep(deliverVisit, ticket.reworkToKey(), SequenceKind.REWORK,
                        ticket.gateKey(), ticket.reworkToKey(), unmet, ChildOutcome.assistantOf(previousDeliverable), false));
                continue;
            }
            if (member.key().equals(ticket.gateKey())) {
                steps.add(new SequenceStep(recheckVisit, ticket.gateKey(), SequenceKind.RECHECK,
                        ticket.gateKey(), ticket.reworkToKey(), unmet, ChildOutcome.assistantOf(gateOutcome), false));
                continue;
            }
            RoutedIntent intent = ChildPauseSnapshots.planIntentOf(gatePolicy, roster, member.key());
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
                    ticket.reworkToKey(), unmet, ChildOutcome.assistantOf(previousDeliverable), false));
            steps.add(new SequenceStep(recheckVisit, ticket.gateKey(), SequenceKind.RECHECK, ticket.gateKey(),
                    ticket.reworkToKey(), unmet, ChildOutcome.assistantOf(gateOutcome), false));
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
            queue.add(new SequenceStep(intent, RoutedIntent.routeKeyOf(intent), kind, gateKey, delivererKey, unmet,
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
     * 把这一次已经给出的结构化闸门结论记在停等成员上。
     *
     * <p>成员同时询问时，闸门动作先不执行。结论必须留下，用户只选定交付方式后
     * 才能按这份结论交回，而不是把上一步带来的缺口当成这次的不通过。
     * 没有结构化结论时不写，老快照也就不会被回填。
     *
     * @param signal     即将抛出的停等；可空
     * @param gateStep   这一步是不是闸门
     * @param gateResult 这次采到的结论；没有时为空
     */
    private static void stampRecordedGate(MaPauseSignal signal, boolean gateStep, MaGateResult gateResult) {
        if (!gateStep || signal == null || signal.state() == null || gateResult == null || !gateResult.usable()) {
            return;
        }
        MaPauseMember paused = signal.state().getPausedMember();
        if (paused == null) {
            return;
        }
        paused.setRecordedVerdict(gateResult.verdict());
        paused.setRecordedReason(gateResult.reason());
        paused.setRecordedUnmet(new ArrayList<>(gateResult.unmet()));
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
     * @param roundDeliveryInput    true 表示第一位必须用覆盖输入：只选定了交付方式，不能再套问句
     * @return 模型输入；普通单步返回 null（沿用既有父历史解析）
     */
    private static String stepModelTextOf(SequenceStep step, String userText,
                                          List<FixedSequenceContext.PriorStep> prior,
                                          List<ChildOutcome> outcomes, GateReworkPolicy gatePolicy,
                                          boolean multiHandoff, String firstModelTextOverride, int index,
                                          boolean roundDeliveryInput) {
        if (roundDeliveryInput && index == 0 && firstModelTextOverride != null
                && !firstModelTextOverride.isBlank()) {
            // 复检步原本会忽略覆盖、改走问句拼接。只选定交付方式时必须用已有交付，避免再问一遍
            return firstModelTextOverride;
        }
        if (step.kind() == SequenceKind.REWORK) {
            ChildOutcome before = ChildOutcome.latestOutcome(outcomes, step.stepKey());
            RoutedIntent gate = gatePolicy == null ? null : gatePolicy.intentOf(step.gateKey());
            // 续跑时本轮 outcomes 还没有上一版：回退快照里的 previousGateText，避免整份重写
            String previous = ChildOutcome.assistantOf(before);
            if (previous.isBlank()) {
                previous = step.previousGateText();
            }
            return GateReworkTexts.reworkInput(RoutedIntent.questionOf(step.intent(), userText), previous,
                    RoutedIntent.labelOf(gate), step.unmet(), ChildOutcome.artifactsOf(before));
        }
        if (step.kind() == SequenceKind.MAIN_FIX) {
            // 主纠错补偏离：只给任务、上一版交卷与主指出的偏离点，要求保留对的部分、不整份重写
            ChildOutcome before = ChildOutcome.latestOutcome(outcomes, step.stepKey());
            String previous = ChildOutcome.assistantOf(before);
            if (previous.isBlank()) {
                previous = step.previousGateText();
            }
            return MaMainCorrectionTexts.fixInput(RoutedIntent.questionOf(step.intent(), userText), previous,
                    step.unmet());
        }
        if (step.kind() == SequenceKind.RECHECK) {
            ChildOutcome deliverable = ChildOutcome.latestOutcome(outcomes, step.delivererKey());
            RoutedIntent deliverer = gatePolicy == null ? null : gatePolicy.intentOf(step.delivererKey());
            String patched = ChildOutcome.assistantOf(deliverable);
            // 复检若紧挨着补课停等后续跑，交付者产出可能还在快照 remaining 之外；无产出时仍带上一轮检查正文与 unmet
            return GateReworkTexts.recheckInput(RoutedIntent.questionOf(step.intent(), userText), step.previousGateText(),
                    step.unmet(), patched, RoutedIntent.labelOf(deliverer), ChildOutcome.artifactsOf(deliverable));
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
            return FixedSequenceContext.render(RoutedIntent.questionOf(step.intent(), userText), prior);
        }
        return null;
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
        ChildPauseSnapshots.publishChoice(choice, progress);
        if (scope == null || !leafChoice || ChildExecutor.capturedChoice() == null) {
            throw new TrialFailure("主及时纠错需要用户确认，但当前运行不允许停等");
        }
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
    static void updatePrior(List<FixedSequenceContext.PriorStep> prior, Map<String, Integer> indexByKey,
                                    SequenceStep step, ChildOutcome outcome, boolean managed) {
        FixedSequenceContext.PriorStep entry = new FixedSequenceContext.PriorStep(
                RoutedIntent.labelOf(step.intent()), ChildOutcome.assistantOf(outcome), outcome == null || outcome.turn() == null,
                ChildOutcome.artifactsOf(outcome));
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
     * 清掉上一轮残留的选项：补课 / 复检开始前必须清，否则会把旧选项误判成本轮发问。
     */
    private static void clearCapturedChoice() {
        ChoiceCapture capture = ChoiceCaptureHolder.current();
        if (capture != null) {
            capture.clear();
        }
    }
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
record SequenceStep(RoutedIntent intent, String stepKey, SequenceKind kind,
                            String gateKey, String delivererKey, List<String> unmet,
                            String previousGateText, boolean resumePassOnce) {

    SequenceStep {
        unmet = unmet == null ? List.of() : List.copyOf(unmet);
        previousGateText = previousGateText == null ? "" : previousGateText;
    }

    /**
     * @return true 表示这一步来自闸门回修或主纠错（补课 / 复检 / 主偏离）
     */
    boolean isRework() {
        return kind != SequenceKind.NORMAL;
    }
}
/** 串行队列步骤类型。 */
enum SequenceKind {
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

