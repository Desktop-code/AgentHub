package com.agenthub.runtime.application;

import com.agenthub.agent.application.ReceptionSchemeResolver;
import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.agent.domain.model.MaDef;
import com.agenthub.agent.domain.repository.AgentDefRepository;
import com.agenthub.common.text.UserFacingText;
import com.agenthub.obs.domain.ObsTraceHolder;
import com.agenthub.obs.domain.ObsTraceScope;
import com.agenthub.runtime.application.router.ChildOutcome;
import com.agenthub.runtime.application.router.ChildRunner;
import com.agenthub.runtime.application.router.GateReworkPolicy;
import com.agenthub.runtime.application.router.MaMainCorrectionTexts;
import com.agenthub.runtime.application.router.MaNestedContext;
import com.agenthub.runtime.application.router.MaPauseSignal;
import com.agenthub.runtime.application.router.MemberConclusionTexts;
import com.agenthub.runtime.application.router.MaRoundOutcomeJournal;
import com.agenthub.runtime.application.router.MaRoundPlanJournal;
import com.agenthub.runtime.application.router.RoundPlanClosing;
import com.agenthub.runtime.application.router.RouteSegment;
import com.agenthub.runtime.application.router.RoutedTurn;
import com.agenthub.runtime.application.router.RouterThenSequenceTopology;
import com.agenthub.runtime.application.router.SchemeRoundPlanTracker;
import com.agenthub.runtime.application.router.MaWaitStopJudge;
import com.agenthub.runtime.application.router.MaWaitStopTexts;
import com.agenthub.runtime.application.workflowaccess.WorkflowReplyResumer;
import com.agenthub.runtime.application.workspace.WorkspaceActiveRunRegistry;
import com.agenthub.runtime.application.workspace.WorkspaceHandoverService;
import com.agenthub.runtime.application.workspace.WorkspaceRunJournal;
import com.agenthub.runtime.domain.model.AgentChoice;
import com.agenthub.runtime.domain.model.EventType;
import com.agenthub.runtime.domain.model.MaDynamicAddPending;
import com.agenthub.runtime.domain.model.MaPauseMember;
import com.agenthub.runtime.domain.model.MaPauseSnapshot;
import com.agenthub.runtime.domain.model.MaPlanCursor;
import com.agenthub.runtime.domain.model.MaPlanJoin;
import com.agenthub.runtime.domain.model.MaRoundPlan;
import com.agenthub.runtime.domain.model.MaRunSpec;
import com.agenthub.runtime.domain.model.PlanState;
import com.agenthub.runtime.domain.model.PlanView;
import com.agenthub.runtime.domain.model.WorkspaceRunKind;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceScope;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceScopeContext;
import com.agenthub.runtime.domain.model.ParticipantView;
import com.agenthub.runtime.domain.model.RunEvent;
import com.agenthub.runtime.domain.model.RunSession;
import com.agenthub.runtime.domain.model.TrialTurn;
import com.agenthub.runtime.domain.repository.MaRunWaitRepository;
import com.agenthub.runtime.domain.repository.RunEventRepository;
import com.agenthub.runtime.domain.service.CauseDigest;
import com.agenthub.runtime.domain.service.ChoiceCaptureHolder;
import com.agenthub.runtime.domain.service.LeafChoiceHolder;
import com.agenthub.runtime.domain.service.MaWaitStopIntent;
import com.agenthub.runtime.domain.service.PlanJson;
import com.agenthub.runtime.domain.service.TrialFailure;
import com.agenthub.runtime.domain.service.TrialProgress;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 方案（MA）串行运行「停在子专家询问处」的落库、续跑与停止接线。所属域：runtime 的 application。
 *
 * <p>与工作流停等的 {@link WorkflowReplyResumer} 同构，但状态不是工作流节点，而是
 * 「一条串行方案跑到哪一位成员、问了什么、剩余谁没跑」。两侧共用同一套时间线投影：
     * 停等时把已完成成员、发问成员与 CHOICE 落成标准事件，续跑时只追加新成员，
     * 不新开运行、不再走智能网关。普通停等答复不落 USER；回执之后补上的内容要落成 USER，
     * 回放才能在第一句回执后面看到这句原话。
 *
 * <p>硬边界：
 * <ul>
 *   <li><b>幂等</b>：续跑前先把等待行收成 DONE，同一句重复投递第二次查不到等待行，
 *       自然回落到普通一轮，不会把回复交给同一位专家两次；</li>
 *   <li><b>不新建运行</b>：先把回复写进发问成员的卡（CHOICE.reply），再由
 *       {@link RouterTrialExecutor#resumeSerial} 从计划下一位继续；旧停等（计划只有 1 步）
 *       仍由发问成员自己接着干；</li>
 *   <li><b>不阻塞主路径</b>：找不到等待行 / 续跑时运行已被收口时返回空，
 *       调用方按现网普通一轮继续；</li>
 *   <li><b>可恢复</b>：等待快照落库（含问句、选项、已完成成员与已写键），
 *       刷新 / 重启后仍能停在同一成员；</li>
 *   <li><b>不打密钥</b>：只处理用户正文与问题选项，日志不带模型 Key。</li>
 * </ul>
 *
 * <p>线程：在请求线程内同步调用（与 {@link WorkflowReplyResumer} 一致），不另起线程池。
 */
@Component
public class MaReplyResumer {

    private static final Logger log = LoggerFactory.getLogger(MaReplyResumer.class);

    /**
     * 平台自建决策选项的 id 清单（停 / 重检 / 再补 / 补人 / 纠错）。
     *
     * <p>只用于「这次选择要不要再做一次内容到达判定」这一处结构分流：
     * 这些选项的语义由平台固定，点中即按原逻辑续跑；模型自己给出的选项才需要判定。
     * 清单只放平台常量，不写成员名、会话号或任何一句具体文案。
     */
    private static final List<String> PLATFORM_DECISION_OPTIONS = List.of(
            GateReworkPolicy.OPTION_HOLD,
            GateReworkPolicy.OPTION_RETRY,
            GateReworkPolicy.OPTION_ADJUST,
            "recheck",
            MemberConclusionTexts.OPTION_REFILL,
            MaMainCorrectionTexts.OPTION_PATCH,
            MaMainCorrectionTexts.OPTION_REDO,
            MaMainCorrectionTexts.OPTION_AGAIN,
            MaMainCorrectionTexts.OPTION_ADJUST);

    private final MaRunWaitRepository waits;
    private final TrialEventWriter writer;
    private final RunEventRepository events;
    private final TrialTimelineWriter timeline;
    private final RouterTrialExecutor router;
    private final MaTrialSpecLoader maSpecs;
    private final AgentDefRepository agents;
    private final ReceptionSchemeResolver reception;
    /** 等待卡规则吃不准时的模型兜底；只在用户自己打字时调用一次。 */
    private final MaWaitStopJudge waitStopJudge;
    /** 续跑成功后的上交；单测可空，空时只保留临时目录 */
    private final WorkspaceHandoverService workspaceHandover;
    /** 停等前的过程补写（按直播顺序落库）；窄测 / 无直播快照时为空，回落旧口径 */
    private final TrialFailureRecorder pauseTimeline;

    /**
     * @param waits         等待态仓储（一条会话最多一条 WAITING）
     * @param writer        事件落库入口（脱敏 / 截断口径与现网一致）
     * @param events        取会话内下一个序号
     * @param router        串行续跑执行器
     * @param maSpecs       方案执行来源装载（续跑时重新读候选）
     * @param agents        Agent 仓储（旧 Agent 固定串行续跑用）
     * @param reception     默认接待方案解析：嵌套停等要补写「智能网关」入口卡，入口 id 只能由它反查
     * @param waitStopJudge 等待卡「停 / 答」模型兜底；规则吃不准时才调用
     */
    public MaReplyResumer(MaRunWaitRepository waits, TrialEventWriter writer, RunEventRepository events,
                          RouterTrialExecutor router, MaTrialSpecLoader maSpecs, AgentDefRepository agents,
                          ReceptionSchemeResolver reception, MaWaitStopJudge waitStopJudge) {
        this(waits, writer, events, router, maSpecs, agents, reception, waitStopJudge, null);
    }

    /**
     * @param waits         等待态仓储
     * @param writer        事件写入
     * @param events        取会话内下一个序号
     * @param router        串行续跑执行器
     * @param maSpecs       方案执行来源装载（续跑时重新读候选）
     * @param agents        Agent 仓储（旧 Agent 固定串行续跑用）
     * @param reception     默认接待方案解析
     * @param waitStopJudge 等待卡「停 / 答」模型兜底
     * @param workspaceHandover 续跑成功后的工作区上交；可空（窄测）
     * @param live          本轮直播快照：停等时据此把已产出过程补落库；可空（窄测）
     */
    @Autowired
    public MaReplyResumer(MaRunWaitRepository waits, TrialEventWriter writer, RunEventRepository events,
                          RouterTrialExecutor router, MaTrialSpecLoader maSpecs, AgentDefRepository agents,
                          ReceptionSchemeResolver reception, MaWaitStopJudge waitStopJudge,
                          WorkspaceHandoverService workspaceHandover, TrialLiveBuffer live) {
        this.waits = waits;
        this.writer = writer;
        this.events = events;
        this.timeline = new TrialTimelineWriter(writer);
        this.router = router;
        this.maSpecs = maSpecs;
        this.agents = agents;
        this.reception = reception;
        this.waitStopJudge = waitStopJudge;
        this.workspaceHandover = workspaceHandover;
        this.pauseTimeline = live == null ? null : new TrialFailureRecorder(live, events, writer);
    }

    /**
     * 兼容构造：不带直播快照，停等仍按旧口径从快照 {@code done} 补写成员段。
     *
     * @param waits         等待态仓储
     * @param writer        事件写入
     * @param events        取会话内下一个序号
     * @param router        串行续跑执行器
     * @param maSpecs       方案执行来源装载
     * @param agents        Agent 仓储
     * @param reception     默认接待方案解析
     * @param waitStopJudge 等待卡「停 / 答」模型兜底
     * @param workspaceHandover 续跑成功后的工作区上交；可空
     */
    public MaReplyResumer(MaRunWaitRepository waits, TrialEventWriter writer, RunEventRepository events,
                          RouterTrialExecutor router, MaTrialSpecLoader maSpecs, AgentDefRepository agents,
                          ReceptionSchemeResolver reception, MaWaitStopJudge waitStopJudge,
                          WorkspaceHandoverService workspaceHandover) {
        this(waits, writer, events, router, maSpecs, agents, reception, waitStopJudge, workspaceHandover,
                (TrialLiveBuffer) null);
    }

    /**
     * 用户对等待卡的这一次回复该走哪条路。
     *
     * <p>只在「机械交接把结果交给下一步之前」使用：点选已列选项按现有逻辑继续；
     * 用户自己打字则先过规则，规则吃不准才用方案已绑定模型判一次。
     */
    public enum ReplyIntent {
        /** 按现有逻辑继续续跑（点选普通选项，或明显是在回答当前问题） */
        ANSWER,
        /** 点了平台原有的「先停在这里」：沿用现有停等收口 */
        HOLD,
        /** 用户自己打字表达停止：结束本轮，不交给下一步 */
        STOP,
        /**
         * 所选只是承诺在下一条消息里提供内容：不重跑这位，继续等用户下一条消息。
         *
         * <p>与 {@link #HOLD} 不同：这不是结束本轮，选项仍然表示继续，只是内容还没到。
         * 只选定交付方式不是这种承诺，走 {@link #ROUND}。
         */
        WAIT,
        /**
         * 只选定了交付方式：不暂停等用户贴正文，也不把问句和选项拼回去重跑同一位。
         *
         * <p>本轮已有可核对交付就用那份继续检查；检查已记下结构化不通过且没有可核对正文时交回修复。
         */
        ROUND
    }

    /**
     * 一次续跑的结果。
     *
     * <p>{@code failure} 为空串表示正常跑完；非空表示本轮以失败收口，
     * 调用方必须走现有失败收口（{@code fail(...)}）而不是成功收尾。
     *
     * @param turn    本轮正文（等待说明或续跑终答，供响应预览）
     * @param events  已落库事件（调用方并入本轮响应）
     * @param failure 失败说明；正常跑完为空串
     */
    public record Resumed(TrialTurn turn, List<RunEvent> events, String failure) {

        /** 失败说明归一：null → 空串，成功轮与旧调用方都不必判空。 */
        public Resumed {
            failure = failure == null ? "" : failure.trim();
        }

        /**
         * 成功轮 / 停等轮的兼容构造。
         *
         * @param turn   本轮正文
         * @param events 已落库事件
         */
        public Resumed(TrialTurn turn, List<RunEvent> events) {
            this(turn, events, "");
        }

        /**
         * @return true 表示本轮失败，调用方要走失败收口
         */
        public boolean failed() {
            return !failure.isEmpty();
        }
    }

    /**
     * 本会话是否有停在「子专家询问」处的方案运行。
     *
     * @param sessionId 工作台会话 id
     * @return 等待快照；没有时为空
     */
    public Optional<MaPauseSnapshot> waitingRun(long sessionId) {
        return waits.findWaiting(sessionId);
    }

    /**
     * 回执写下之前就失败：先补一条「已答复」CHOICE，避免刷新后停在点不动的等待卡。
     *
     * <p>此时等待行已被 {@link MaRunWaitRepository#markDone(long)} 占掉，若什么都不写，
     * 库里最后一条仍是 waiting 的旧选择，页面上按钮还在、后端却没有可续状态。
     * 补写的回执使用用户这次真实的选择文案；本轮是否结束由调用方按
     * {@link Resumed#failure()} 统一写 ERROR 收口。
     *
     * @param sessionId 会话主键
     * @param state     等待快照
     * @param reply     用户回复文案
     * @param cause     原始失败
     * @return 失败轮结果（带已补写的回执事件）
     */
    private Resumed closeBeforeReply(long sessionId, MaPauseSnapshot state, String reply, RuntimeException cause) {
        List<RunEvent> written = new ArrayList<>();
        /*
         * 普通停等：回执还没写过，失败前补一张「已答复」，避免刷新后停在点不动的等待卡。
         * 回执已经写过（用户先承诺下一条，这条才是正文）时，不能把第二句写进回执；
         * 只把「仍在等下一条」收掉，第一句承诺原文保持不变。
         */
        if (state != null && state.getChoice() != null) {
            try {
                AgentChoice current = state.getChoice();
                AgentChoice closed = null;
                if (!current.hasReply()) {
                    closed = current.replied(reply.trim());
                } else if (current.waiting()) {
                    closed = current.replied(current.reply());
                }
                if (closed != null) {
                    Long waitingChoiceId = events.findLatestWaitingChoice(sessionId)
                            .map(RunEvent::getId).orElse(null);
                    RunEvent replied = timeline.choice(sessionId, events.nextSeq(sessionId),
                            closed, waitingChoiceId);
                    if (replied != null) {
                        written.add(replied);
                    }
                }
            } catch (RuntimeException writeFailure) {
                // 回执补写只是收口辅助：写不进去也不能盖住原始失败
                log.warn("续跑失败前补写已答复回执失败 sessionId={} cause={}",
                        sessionId, CauseDigest.of(writeFailure));
            }
        }
        String reason = TrialFailure.userText(cause, "方案续跑失败");
        log.warn("方案续跑在回执前失败，已补收回执 sessionId={} type={} reason={}",
                sessionId, cause.getClass().getSimpleName(), reason);
        return new Resumed(failureTurn(reason), written, reason);
    }

    /**
     * 停等落库 + 把已完成成员与询问卡补写成时间线事件。
     *
     * <p>顺序与普通轮完全一致：入口身份 → 判定推理 / 决策块 → 每位成员的身份 / 路由 / 正文
     * → 询问选项 → 收尾助手事件。最后一行为空正文，只用于让前端 / 回放确认「这一轮已收口」，
     * 不产生第二条可见气泡。
     *
     * <p>重复停等（续跑后又有人问）时，已写过的成员只追加它这次新产生的正文，
     * 不会再写一遍身份 / 路由，卡片不会分裂成两张。
     *
     * <p>这是「没有直播过程可补」的旧口径（同步调用 / 窄测）：调用方已经按直播顺序补写过
     * 整轮过程时改用五参重载，避免同一位成员写两遍。
     *
     * @param sessionId 会话
     * @param state     本次停等快照
     * @param seq       当前下一条事件序号
     * @param written   本轮已写事件收集器
     * @return 本轮等待态正文（供响应预览；不落库）
     */
    public TrialTurn pauseRun(long sessionId, MaPauseSnapshot state, int seq, List<RunEvent> written) {
        return pauseRun(sessionId, state, seq, written, false);
    }

    /**
     * 停等落库：调用方已把本轮直播过程补写进时间线时，只补等待行 / 选项 / 收口。
     *
     * <p>为什么要这个分支：停等发生在整轮成功落库之前。此前只靠快照里的 {@code done}
     * 逐成员补写，而 {@code done} 每个成员只留最后一位访次，首次上场、交回、复检这些
     * 访次就只存在于直播里，刷新回放只剩停等那一步。调用方改为先按直播顺序补写整轮过程
     * （{@code TrialFailureRecorder#persistBeforePause}）后，这里必须跳过成员段与入口块，
     * 否则同一位成员会写两遍、卡片分裂。
     *
     * <p>跳过的只是「过程」，等待行、等待态选项与空正文收口仍由这里写：
     * 选项要带 {@code waiting} 与落库主键，收尾助手事件决定这一轮在回放里是否算写完。
     *
     * @param sessionId       会话
     * @param state           本次停等快照
     * @param seq             当前下一条事件序号
     * @param written         本轮已写事件收集器
     * @param timelineWritten true 表示本轮过程已按直播顺序补写完毕
     * @return 本轮等待态正文（供响应预览；不落库）
     */
    public TrialTurn pauseRun(long sessionId, MaPauseSnapshot state, int seq, List<RunEvent> written,
                              boolean timelineWritten) {
        state.setSessionId(sessionId);
        /*
         * 记下停等这一刻的 trace：续跑（点选项卡 / 输入框回答）仍是同一轮的继续，
         * 回来后要在这条链路上接着写，不能在调用追踪里另开一条新问题。
         * 取线程上绑定的本轮 scope；同步窄测没有绑定时留空，续跑按原口径新开。
         */
        ObsTraceScope pausedTrace = ObsTraceHolder.current();
        if (pausedTrace != null) {
            state.setTraceId(pausedTrace.traceId());
        }
        // 先落库：写事件失败时，宁可这一轮报错，也不要「页面在等、库里没有可续状态」
        waits.save(state);
        Set<String> alreadyWritten = new LinkedHashSet<>(state.getPreWrittenKeys());
        boolean firstWrite = alreadyWritten.isEmpty();
        List<MaPauseMember> turnOnly = new ArrayList<>();
        List<RouteSegment> segments = new ArrayList<>();
        MaPauseMember paused = state.getPausedMember();
        /*
         * done 的前 seedDoneSize 位是上一次停等已经完整写过的人：只留给续跑摘要，不再补事件。
         * 否则再停等时会把他们的正文追加到当前活跃卡片上（回放会挂错人、同卡出现两遍）。
         */
        if (!timelineWritten) {
            List<MaPauseMember> done = state.getDone();
            int freshFrom = Math.max(0, Math.min(state.getSeedDoneSize(), done.size()));
            for (int i = freshFrom; i < done.size(); i++) {
                MaPauseMember member = done.get(i);
                if (alreadyWritten.contains(keyOf(member)) && !isCheckRetryVisit(member)) {
                    turnOnly.add(member);
                } else {
                    RouteSegment segment = segmentOf(member);
                    if (segment != null) {
                        segments.add(segment);
                    }
                }
            }
            if (paused != null) {
                if (alreadyWritten.contains(keyOf(paused)) && !isCheckRetryVisit(paused)) {
                    turnOnly.add(paused);
                } else {
                    RouteSegment segment = segmentOf(paused);
                    if (segment != null) {
                        segments.add(segment);
                    }
                }
            }
        }
        // 先补已写成员的续跑正文，再写新成员：时间线顺序与真实执行顺序一致
        for (MaPauseMember member : turnOnly) {
            seq = timeline.appendParticipantTurn(sessionId, seq, member.getTurn(), written);
        }
        if (!timelineWritten && (!segments.isEmpty() || firstWrite)) {
            /*
             * 嵌套方案：入口卡与方案卡在正常路径里由外层包装器推，停等时整轮还没落库，
             * 这里必须在成员段之前补两行，否则刷新 / 回放里成员卡找不到父，全部摊平到根上。
             *
             * <p>只在首轮补（重复停等已写过）；补写位置在成员段之前，是为了让后面那条
             * 「正在等待」的 CHOICE 仍归属最后一条成员路由行，而不是被入口 / 方案行抢走。
             */
            if (firstWrite && state.getDepth() > 0) {
                seq = timeline.appendParticipantRow(sessionId, seq, entryGateway(), written);
                /*
                 * 入口判定推理必须排在入口卡之后、方案卡之前：前端按「入口行之后、方案身份行之前
                 * 的无身份 reasoning」归回入口卡；放到方案卡之后会被误认成方案主规划思考。
                 * 这段只在首轮停等有值；重复停等已落过，不再写第二遍。
                 */
                if (state.getEntryReasoning() != null && !state.getEntryReasoning().isBlank()) {
                    written.add(writer.append(sessionId, seq++, EventType.REASONING,
                            state.getEntryReasoning(), null, null));
                }
                seq = timeline.appendParticipantRow(sessionId, seq, schemeCardOf(state), written);
            }
            // 首次停等补入口身份 / 判定推理 / 决策块；重复停等只补新成员段
            // 嵌套时入口已按上面两行补齐，这里不再重复传 gateway
            RoutedTurn routed = new RoutedTurn(
                    "", firstWrite ? state.getDecisionBlock() : null, segments, List.of(),
                    null, null, firstWrite ? state.getJudgeReasoning() : null, null, null,
                    firstWrite && state.getDepth() == 0 ? state.getGateway() : null);
            seq = timeline.appendRouterSegments(sessionId, seq, routed, written);
        }
        // 询问选项：标 waiting，前端把下一句当回复而不是新问题
        if (state.getChoice() != null) {
            RunEvent choiceEvent = timeline.choice(sessionId, seq, state.getChoice().awaiting());
            if (choiceEvent != null) {
                written.add(choiceEvent);
                seq++;
            }
        }
        // 空正文助手事件只用于收口这一轮（前端 hasOpenTurn 据此停止续订），不会多出可见气泡
        written.add(writer.append(sessionId, seq, EventType.ASSISTANT, "", null, null));
        String name = paused == null || paused.getParticipantName() == null
                ? state.getSchemeName() : paused.getParticipantName();
        TrialTurn turn = new TrialTurn();
        turn.setAssistantText("「" + (name == null ? "专家" : name) + "」正在等待你的回复。");
        return turn;
    }

    /**
     * 入口卡身份（「智能网关」）：嵌套停等补写用。
     *
     * <p>为什么必须反查而不是从快照里取：停等快照的 {@code maDefId} 是<b>被停住的方案</b>，
     * 入口 id 不在其中；入口块在直播里由根层包装器推过，停等落库时只能按默认接待方案补回来。
     *
     * @return 入口参与者；没有默认接待方案时为空（此时只丢入口块，不影响成员归属）
     */
    private ParticipantView entryGateway() {
        MaDef entry = reception.snapshot().def();
        if (entry == null || entry.getId() == null) {
            return null;
        }
        String name = entry.getName() == null || entry.getName().isBlank() ? "智能网关" : entry.getName().trim();
        return ParticipantView.gateway("gw-ma-" + entry.getId(), name);
    }

    /**
     * 方案卡身份：与直播里外层包装器推的那张用<b>同一个</b> id 算法。
     *
     * <p>方案卡自己的层级是 {@code depth - 1}（它由上一层派发），父键取当前层方案键；
     * 一层嵌套时正好落在根上（{@code p-0-root-<方案键>}）。
     *
     * @param state 停等快照
     * @return 方案参与者身份
     */
    private static ParticipantView schemeCardOf(MaPauseSnapshot state) {
        int cardDepth = Math.max(0, state.getDepth() - 1);
        String key = state.getParentKey() == null ? "" : state.getParentKey().trim();
        String name = state.getSchemeName() == null || state.getSchemeName().isBlank()
                ? "方案" : state.getSchemeName().trim();
        return ParticipantView.scheme(ChildRunner.participantIdOf(cardDepth, "", key), name, key, cardDepth);
    }

    /**
     * 判断用户对等待卡的这一次回复：按现有逻辑继续、沿用原有 hold，还是用户自己打字要求停止。
     *
     * <p>调用位置固定在机械交接 / 下一步启动之前，不参与续跑本身。
     * 规则见 {@link MaWaitStopIntent}；只有规则吃不准时才调用一次方案已绑定的停止模型，
     * 停止模型不可用 / 失败 / 超时不误杀。自填未停止时再走内容到达判定。
     *
     * <p>模型自己给出的选项还要多判一层：用户明确承诺下一条自己给材料时
     * （见 {@link ReplyIntent#WAIT}）不能把选项文案当成内容已经送到。
     * 只选定交付方式（见 {@link ReplyIntent#ROUND}）也不拼回问句重跑，也不停等用户贴正文。
     * 选项带有结构化到达标记时，直接按该标记分流，不再调用「内容是否已到」的模型。
     * 平台自建的决策选项（停 / 重检 / 再补 / 补人 / 纠错）语义固定，仍按原逻辑继续。
     * 用户自己打字且原文不等于已列选项时，先做停止判定；未停止再走同一套内容到达判定。
     * 判为下一条或没有结论时继续等待；已经给出内容时仍按答复继续。判定不看某一句固定文字。
     *
     * @param session  当前会话；模型兜底用
     * @param state    等待快照（问句与选项的唯一真源）
     * @param optionId 点选 id；自填时为空
     * @param replyText 用户自填原文；点选时为空
     * @return 分流结果；不可能是 null
     */
    public ReplyIntent replyIntent(RunSession session, MaPauseSnapshot state, String optionId, String replyText) {
        AgentChoice choice = state == null ? null : state.getChoice();
        String option = trim(optionId);
        String reply = trim(replyText);
        // 1) 原有「先停在这里」：点选或原样输入该选项，沿用现有停等收口
        if (isHoldSelection(choice, option, reply)) {
            return ReplyIntent.HOLD;
        }
        /*
         * 回执已经写下、运行仍在等下一条内容：这一句就是补上的内容（或明确停止）。
         * 不能再判成「下一条」，否则会再写一张回执把第一句承诺盖掉。
         */
        if (choice != null && choice.hasReply()) {
            if (!reply.isEmpty()) {
                MaWaitStopIntent.Verdict verdict = MaWaitStopIntent.rule(reply, labelsOf(choice));
                if (verdict == MaWaitStopIntent.Verdict.STOP) {
                    return ReplyIntent.STOP;
                }
                if (verdict != MaWaitStopIntent.Verdict.ANSWER && judgeStop(session, state, reply)) {
                    return ReplyIntent.STOP;
                }
            }
            return ReplyIntent.ANSWER;
        }
        // 2) 点选其它已列选项：先看这次选择有没有带来所问的内容
        if (isListedSelection(choice, option, reply)) {
            /*
             * 平台自建的决策选项（含动态补人的确认卡）语义由平台固定：
             * 它们是「停 / 重检 / 再补 / 补人 / 纠错」这类可直接执行的指令，
             * 不存在「内容还在下一条」的形态，不能拿模型判定去改它们原有的续跑。
             */
            if (isPlatformDecision(state, choice, option, reply)) {
                return ReplyIntent.ANSWER;
            }
            /*
             * 点选的是哪一项服务端已经知道。选项生成时若带了结构化到达标记，
             * 直接按标记分流，不必再出站问一次「内容是否已到」。
             * 没有标记或标记认不出时，仍按原来的模型判定。
             */
            MaWaitStopTexts.AnswerArrival arrival = listedArrivalMark(choice, option, reply)
                    .orElseGet(() -> answerArrival(session, state, reply));
            if (arrival == MaWaitStopTexts.AnswerArrival.ROUND) {
                return ReplyIntent.ROUND;
            }
            // 明确承诺下一条，或判定没有结论：先别把这次选择当成内容已经送到
            if (arrival == MaWaitStopTexts.AnswerArrival.NEXT_MESSAGE
                    || arrival == MaWaitStopTexts.AnswerArrival.UNDECIDED) {
                return ReplyIntent.WAIT;
            }
            return ReplyIntent.ANSWER;
        }
        // 3) 只有用户自己打字（含「其它，我自己说」）才进入停用判定
        if (reply.isEmpty()) {
            return ReplyIntent.ANSWER;
        }
        MaWaitStopIntent.Verdict verdict = MaWaitStopIntent.rule(reply, labelsOf(choice));
        if (verdict == MaWaitStopIntent.Verdict.STOP) {
            return ReplyIntent.STOP;
        }
        // 规则吃不准才走停止模型；明确答复跳过停止模型，失败仍按未停止
        if (verdict != MaWaitStopIntent.Verdict.ANSWER && judgeStop(session, state, reply)) {
            return ReplyIntent.STOP;
        }
        /*
         * 停止判定之后、按答复继续之前：自填也走现有内容到达判定。
         * 承诺下一条或没有结论时继续等待，与点选同一口径；已经给出内容才按答复继续。
         * 不按某一句固定文字判断，也不把自填的「只选定交付方式」改成 ROUND。
         */
        return typedArrivalIntent(session, state, reply);
    }

    /**
     * 自填在停止判定之后，用现有内容到达判定决定是等待还是按答复继续。
     *
     * <p>只拦截「下一条」和「没有结论」。判定器返回只选定交付方式时仍按答复继续，
     * 因为自填这一路原先没有交付方式分流，这次只补等待下一条。
     *
     * @param session 当前会话
     * @param state   等待快照
     * @param reply   用户自填原文
     * @return {@link ReplyIntent#WAIT} 或 {@link ReplyIntent#ANSWER}
     */
    private ReplyIntent typedArrivalIntent(RunSession session, MaPauseSnapshot state, String reply) {
        MaWaitStopTexts.AnswerArrival arrival = answerArrival(session, state, reply);
        // 明确承诺下一条，或判定没有结论：先别把这句自填当成内容已经送到
        if (arrival == MaWaitStopTexts.AnswerArrival.NEXT_MESSAGE
                || arrival == MaWaitStopTexts.AnswerArrival.UNDECIDED) {
            return ReplyIntent.WAIT;
        }
        return ReplyIntent.ANSWER;
    }

    /**
     * @param choice 当前选项；可空
     * @param option 点选 id
     * @param reply  用户原文
     * @return true 表示这是平台原有的「先停在这里」
     */
    private static boolean isHoldSelection(AgentChoice choice, String option, String reply) {
        if (!GateReworkPolicy.isHoldCapable(choice)) {
            return false;
        }
        if (GateReworkPolicy.OPTION_HOLD.equalsIgnoreCase(option)) {
            return true;
        }
        return choice.find(GateReworkPolicy.OPTION_HOLD)
                .map(item -> trim(item.label()).equals(reply))
                .orElse(false);
    }

    /**
     * @param choice 当前选项；可空
     * @param option 点选 id
     * @param reply  用户原文
     * @return true 表示点中了已列选项，应按现有逻辑继续
     */
    private static boolean isListedSelection(AgentChoice choice, String option, String reply) {
        if (choice == null) {
            return false;
        }
        if (!option.isEmpty()) {
            Optional<AgentChoice.Option> hit = choice.find(option);
            if (hit.isPresent()) {
                // 带了选项 id 就是点选：即使同时带文案，也按现有逻辑走
                return reply.isEmpty() || trim(hit.get().label()).equals(reply);
            }
        }
        if (reply.isEmpty()) {
            return false;
        }
        return choice.options().stream()
                .anyMatch(item -> item != null && trim(item.label()).equals(reply));
    }

    /**
     * @param choice 当前选项；可空
     * @return 选项文案列表；没有选项时为空
     */
    private static List<String> labelsOf(AgentChoice choice) {
        if (choice == null) {
            return List.of();
        }
        List<String> labels = new ArrayList<>();
        for (AgentChoice.Option option : choice.options()) {
            if (option != null && option.label() != null && !option.label().isBlank()) {
                labels.add(option.label().trim());
            }
        }
        return labels;
    }

    /**
     * 规则吃不准时用方案已绑定模型判一次。
     *
     * <p>方案被停用 / 删除、没有可用模型、出站失败都按「继续」降级，不改写任何运行状态。
     *
     * @param session 当前会话
     * @param state   等待快照
     * @param reply   用户原文
     * @return true 表示模型判定结束本轮
     */
    private boolean judgeStop(RunSession session, MaPauseSnapshot state, String reply) {
        if (session == null || state == null || waitStopJudge == null) {
            return false;
        }
        try {
            AgentDef agent = session.getAgentId() == null || agents == null
                    ? null : agents.findById(session.getAgentId()).orElse(null);
            MaRunSpec spec = maSpecs == null ? null
                    : (state.getDepth() > 0
                    ? maSpecs.requireForWorkbench(state.getMaDefId())
                    : maSpecs.resolve(session, agent));
            AgentChoice choice = state.getChoice();
            long userId = session.getUserId() == null ? 0L : session.getUserId();
            long sessionId = session.getId() == null ? 0L : session.getId();
            return waitStopJudge.shouldStop(agent, spec, userId, sessionId,
                    choice == null ? "" : choice.question(), labelsOf(choice), reply);
        } catch (RuntimeException ex) {
            // 判定只是分流辅助：任何异常都不能把用户的答复卡死，按继续处理
            log.info("等待卡回复判定跳过 sessionId={} reason={}", session.getId(), ex.getMessage());
            return false;
        }
    }

    /**
     * 平台自建决策选项的「内容已到」豁免。
     *
     * <p>为什么必须豁免：这些选项的 id 与语义由平台固定（停 / 重检 / 再补 / 补人 / 纠错），
     * 点中它们就是一条可直接执行的指令，不存在「内容还在下一条」的形态。
     * 若把它们交给模型判定，到顶卡「让检查再判一次」这类最后一次选择机会
     * 可能被判成「还没给内容」而停在等待里，破坏现网到顶口径。
     *
     * <p>判定只看结构，不看成员名 / 会话号 / 某一句话：本次停等挂着动态补人提议时
     * 当前卡就是确认卡；否则看被点的选项 id 是不是平台常量。
     *
     * @param state  等待快照；可空
     * @param choice 当前选项；可空
     * @param option 点选 id；自填时为空
     * @param reply  用户原文
     * @return true 表示这是平台自建的决策选项
     */
    private static boolean isPlatformDecision(MaPauseSnapshot state, AgentChoice choice, String option,
                                              String reply) {
        // 动态补人确认卡：当前停等的唯一问题是「补不补」，两个选项都是平台决策
        if (state != null && state.getMaDynamicAddPending() != null) {
            return true;
        }
        if (choice == null) {
            return false;
        }
        String id = trim(option);
        if (!id.isEmpty()) {
            return PLATFORM_DECISION_OPTIONS.stream().anyMatch(one -> one.equalsIgnoreCase(id))
                    && choice.find(id).isPresent();
        }
        // 自填原文恰好就是某个平台选项的文案：同样按平台决策处理
        return choice.options().stream()
                .filter(item -> item != null && item.id() != null && item.label() != null)
                .filter(item -> PLATFORM_DECISION_OPTIONS.stream()
                        .anyMatch(one -> one.equalsIgnoreCase(item.id().trim())))
                .anyMatch(item -> trim(item.label()).equals(reply));
    }

    /**
     * 读被点选项上的结构化到达标记。
     *
     * <p>只看选项上的 {@code arrival} 字段，不看展示文案里有没有某些字。
     * 按 id 命中；没有 id 时按原文等于某条 label 命中。找不到选项或没有合法标记时为空。
     *
     * @param choice 当前选项；可空
     * @param option 点选 id；自填时为空
     * @param reply  用户原文
     * @return 三种结论之一；没有可用标记时为空
     */
    private static Optional<MaWaitStopTexts.AnswerArrival> listedArrivalMark(AgentChoice choice, String option,
                                                                             String reply) {
        return listedOption(choice, option, reply)
                .map(AgentChoice.Option::arrival)
                .flatMap(MaWaitStopTexts::markedArrival);
    }

    /**
     * 找出这次点中的已列选项。
     *
     * @param choice 当前选项；可空
     * @param option 点选 id；自填时为空
     * @param reply  用户原文
     * @return 命中的选项；没有时为空
     */
    private static Optional<AgentChoice.Option> listedOption(AgentChoice choice, String option, String reply) {
        if (choice == null) {
            return Optional.empty();
        }
        if (!option.isEmpty()) {
            Optional<AgentChoice.Option> hit = choice.find(option);
            if (hit.isPresent() && (reply.isEmpty() || trim(hit.get().label()).equals(reply))) {
                return hit;
            }
        }
        if (reply.isEmpty()) {
            return Optional.empty();
        }
        return choice.options().stream()
                .filter(item -> item != null && trim(item.label()).equals(reply))
                .findFirst();
    }

    /**
     * 用方案已绑定模型判一次：内容本身、承诺下一条，还是只选定交付方式。
     *
     * <p>模型不可用、被拦下、超时或抛错时按未判定。未判定不能当成内容已到，
     * 也不能当成只选定了交付方式。平台自建决策选项不会进到这里。
     *
     * @param session 当前会话
     * @param state   等待快照
     * @param reply   用户这次选择 / 答复原文
     * @return 判定结论；没有判定器时按内容本身，避免无判定器的窄测被卡住
     */
    private MaWaitStopTexts.AnswerArrival answerArrival(RunSession session, MaPauseSnapshot state, String reply) {
        if (session == null || state == null || waitStopJudge == null) {
            return MaWaitStopTexts.AnswerArrival.CONTENT;
        }
        try {
            AgentDef agent = session.getAgentId() == null || agents == null
                    ? null : agents.findById(session.getAgentId()).orElse(null);
            MaRunSpec spec = maSpecs == null ? null
                    : (state.getDepth() > 0
                    ? maSpecs.requireForWorkbench(state.getMaDefId())
                    : maSpecs.resolve(session, agent));
            AgentChoice choice = state.getChoice();
            long userId = session.getUserId() == null ? 0L : session.getUserId();
            long sessionId = session.getId() == null ? 0L : session.getId();
            MaWaitStopTexts.AnswerArrival arrival = waitStopJudge.arrival(agent, spec, userId, sessionId,
                    choice == null ? "" : choice.question(), labelsOf(choice), reply);
            return arrival == null ? MaWaitStopTexts.AnswerArrival.UNDECIDED : arrival;
        } catch (RuntimeException ex) {
            // 判定抛错不能当成内容已到，也不能当成只选定了交付方式
            log.info("回答内容判定异常，按未判定 sessionId={} reason={}", session.getId(), ex.getMessage());
            return MaWaitStopTexts.AnswerArrival.UNDECIDED;
        }
    }

    /**
     * 用输入框原文或选项文案续跑等待中的方案运行。
     *
     * @param session  当前会话
     * @param state    已确认等待中的快照
     * @param reply    用户回复（选项的服务端权威文案或输入原文）
     * @param progress 本轮增量出口；可空
     * @return 续跑结果；没有可续状态时为空
     */
    public Optional<Resumed> resumeWaiting(RunSession session, MaPauseSnapshot state, String reply,
                                           TrialProgress progress) {
        if (session == null || state == null || reply == null || reply.isBlank()) {
            return Optional.empty();
        }
        long sessionId = session.getId();
        long userId = session.getUserId();
        // 先占住等待行：并发重复投递只有第一次能拿到可续状态
        if (!waits.markDone(sessionId)) {
            return Optional.empty();
        }
        AgentDef agent;
        MaRunSpec spec;
        int seq;
        List<RunEvent> written = new ArrayList<>();
        /*
         * 回执已写下、这次才是补上的内容：先落成 USER 事件，回放才能在第一句回执后面
         * 看到这句原话。普通停等答复仍不落 USER，选择只写进询问卡。
         */
        boolean contentAfterPromise = state.getChoice() != null && state.getChoice().hasReply();
        if (contentAfterPromise) {
            seq = events.nextSeq(sessionId);
            written.add(writer.append(sessionId, seq, EventType.USER, reply.trim(), null, null));
        }
        try {
            agent = session.getAgentId() == null ? null
                    : agents.findById(session.getAgentId()).orElse(null);
            /*
             * 嵌套停等：会话根挂的是入口方案，`resolve(session, agent)` 只会把入口方案装回来，
             * 续跑就变成「在入口方案的候选池里找被停住的那位成员」——必然找不到。
             * 此时按快照里的 maDefId 直接装载被停住的方案，恢复坐标才对得上。
             */
            spec = state.getDepth() > 0
                    ? maSpecs.requireForWorkbench(state.getMaDefId())
                    : maSpecs.resolve(session, agent);
            seq = events.nextSeq(sessionId);
        } catch (RuntimeException ex) {
            /*
             * 失败发生在「已答复」回执写下之前：等待行已被 markDone 占掉，刷新后旧卡若仍是
             * waiting 就点不动。这里先把回执补上（卡从等待态收成「您的选择」），再按失败轮
             * 返回，由调用方统一写 ERROR 收口；不给用户留一张失效的等待卡。
             */
            Resumed failed = closeBeforeReply(sessionId, state, reply, ex);
            if (written.isEmpty()) {
                return Optional.of(failed);
            }
            // 补上的内容已经落成 USER：失败收口也不能把这句从本轮事件里拿掉
            List<RunEvent> combined = new ArrayList<>(written);
            combined.addAll(failed.events());
            return Optional.of(new Resumed(failed.turn(), combined, failed.failure()));
        }
        // 嵌套续跑要在同一条嵌套坐标里跑：成员 id / 方案键与停等那一次一致，回放才能挂回原卡
        boolean nested = state.getDepth() > 0;
        /*
         * 先把「已答复」写进时间线再跑续作：等待期间刷新 / 断线时，卡片立刻从
         * 「等你回复」变成「您的选择：…」，不会因为续作还没跑完而继续停在等待态。
         * 选项在这一步清空；续作正文随后追加到同一位专家卡上。
         */
        /*
         * 回执只在「这次回复还没落过」时写。
         *
         * <p>用户选了「下一条再给内容」时，回执已经由 {@link #awaitAnswerContent} 写进
         * 作出选择的那张卡，等待行也原样保留；下一条消息是内容本身，不能再写一张回执
         * 把那句选择盖掉（回执必须留在作出选择的那张卡上）。
         */
        if (state.getChoice() != null && !state.getChoice().hasReply()) {
            AgentChoice repliedChoice = state.getChoice().replied(reply.trim());
            /*
             * 回复是另一条 CHOICE 事件，主键与被答复的那条不同。这里先取出等待事件
             * 的主键，随正文和直播帧一起带上，前端才能原地收口原来那张卡，回放也不会多一张。
             */
            Long waitingChoiceId = events.findLatestWaitingChoice(sessionId)
                    .map(RunEvent::getId).orElse(null);
            RunEvent replied = timeline.choice(sessionId, seq, repliedChoice, waitingChoiceId);
            if (replied != null) {
                written.add(replied);
                /*
                 * 已答复的 CHOICE 已落库，必须同步推给直播：用户点的是中间某一张，
                 * 若只等整轮结束后的回放，直播里那张卡会一直停在「等待你的回复」，
                 * 看起来像没点中。带等待事件主键，前端才能精确收口被点的那一张。
                 */
                if (progress != null) {
                    progress.choice(repliedChoice, waitingChoiceId);
                }
                seq++;
            }
        } else if (contentAfterPromise) {
            /*
             * 内容已经补上：第一句回执原文不动，只把「仍在等下一条」收掉。
             * 另写一条同文案、waiting=false 的 CHOICE，前端合并回原卡；不把第二句写进回执。
             */
            AgentChoice settled = state.getChoice().replied(state.getChoice().reply());
            Long waitingChoiceId = events.findLatestWaitingChoice(sessionId)
                    .map(RunEvent::getId).orElse(null);
            RunEvent closed = timeline.choice(sessionId, seq, settled, waitingChoiceId);
            if (closed != null) {
                written.add(closed);
                if (progress != null) {
                    progress.choice(settled, waitingChoiceId);
                }
                seq++;
            }
            state.setChoice(settled);
        }
        /*
         * 动态加人确认卡上没选「补上并继续」（点「不补」或含糊自填）：不改名单、不升版本，
         * 也不能把「不补」当成被停住成员的输入去重跑。这里把提议前的到顶询问原样挂回去，
         * 让用户按现网到顶路径再选一次；提议已作废，等待行随本次重新落库。
         */
        MaDynamicAddPending pendingAdd = state.getMaDynamicAddPending();
        if (pendingAdd != null && !RouterThenSequenceTopology.dynamicAddConfirmed(state, reply)) {
            log.info("方案动态加人未确认，回到原到顶询问 sessionId={} trigger={}", sessionId, pendingAdd.trigger());
            AgentChoice origin = pendingAdd.originalChoice();
            /*
             * 到顶卡已经用过（用户在上面选过再判一次或补充要求）：这张卡不能再挂回去。
             * 用户又不补人，就没有下一步可选动作了，按当前结论结束本轮，不留可点旧卡。
             * 若用户从未答过到顶卡（补人提议直接顶替了它），仍按原行为把这张卡交回，
             * 让最后一次选择机会真正落到用户手里。
             */
            if (origin != null && origin.find("recheck").isPresent() && capConsumed(state)) {
                state.setMaDynamicAddPending(null);
                state.setChoice(null);
                String unmet = state.getPausedMember() == null || state.getPausedMember().getUnmet().isEmpty()
                        ? "" : String.join("；", state.getPausedMember().getUnmet());
                String conclusion = "检查到顶后已再判一次仍未通过"
                        + (unmet.isBlank() ? "" : "：" + unmet) + "；未补充成员，本轮按当前结论结束。";
                log.info("到顶卡已用过且未补人，按结论收束 sessionId={} trigger={}", sessionId, pendingAdd.trigger());
                return Optional.of(new Resumed(failureTurn(conclusion), written, conclusion));
            }
            state.setChoice(origin == null ? state.getChoice() : origin);
            state.setMaDynamicAddPending(null);
            // 本轮没有新过程要补写：只重落等待行与到顶询问，成员段不再写第二遍
            TrialTurn waiting = pauseRun(sessionId, state, seq, written, true);
            /*
             * 到顶询问重新挂回后也要推给直播：否则页面上只剩确认卡的回执，
             * 用户在刷新前拿不到下一步选项（库里已经有了，直播与回放会不一致）。
             */
            if (progress != null && state.getChoice() != null) {
                progress.choice(state.getChoice().awaiting());
            }
            return Optional.of(new Resumed(waiting, written));
        }
        // 续跑轮同样允许这位专家再次询问：capture 与选项开关都要开
        ChoiceCaptureHolder.begin();
        LeafChoiceHolder.set(true);
        // 续跑沿用首跑同一个临时沙箱：runId 用会话主键，不按新回复重新建目录，也不从根目录重新播种
        WorkspaceScope resumeScope = WorkspaceScope.root("trial-" + sessionId, "trial-" + sessionId,
                WorkspaceRunKind.PLAN,
                state.getMaDefId() == null ? "0" : String.valueOf(state.getMaDefId()),
                String.valueOf(sessionId));
        WorkspaceScopeContext.bind(resumeScope);
        WorkspaceActiveRunRegistry.bind(sessionId, resumeScope);
        WorkspaceRunJournal.begin(resumeScope);
        // 续跑沿用原临时目录，不再从会话根播种；清单基线仍由会话根现有版本兜底
        WorkspaceRunJournal.markSeeded(resumeScope);
        boolean handover = false;
        boolean finish = false;
        // 续跑同样推进计划光标：计划 / 步骤帧先收集，再按发生顺序落库
        MaRoundPlanJournal.begin();
        // 续跑收口与首跑共用同一槽：resumeSerial 里组装，这里在成员分段之后落库
        RoundPlanClosing.beginRequest();
        try {
            List<ChildOutcome> outcomes;
            if (nested) {
                // 只在这一段进入嵌套坐标：退出后写事件不依赖它（身份已在 outcome 里算好）
                MaNestedContext.enter(state.getParentKey());
                try {
                    outcomes = router.resumeSerial(agent, spec, state, reply.trim(), userId, sessionId, progress);
                } finally {
                    MaNestedContext.exit();
                }
            } else {
                outcomes = router.resumeSerial(agent, spec, state, reply.trim(), userId, sessionId, progress);
            }
            // 先落计划 / 步骤帧，再写参与者正文：刷新后计划卡始终在执行卡之前
            seq = timeline.appendPlanFrames(sessionId, seq, MaRoundPlanJournal.drain(), written);
            if (outcomes.isEmpty()) {
                // 没有新回合也要把已经组装好的收口落库，避免直播有卡、刷新没有
                timeline.appendRoundClosings(sessionId, seq, RoundPlanClosing.drain(), written);
                if (state.isUseRoundDelivery()) {
                    /*
                     * 检查已经通过且后面没有成员：回执已经写下，本轮按正常收束结束。
                     * 不能返回空，否则调用方会把这次选择当成没续上、再掉进别的路径。
                     */
                    TrialTurn turn = new TrialTurn();
                    if (!endsWithAssistant(written)) {
                        written.add(writer.append(sessionId, seq, EventType.ASSISTANT, "", null, null));
                    }
                    WorkspaceRunJournal.success(resumeScope);
                    handover = true;
                    finish = true;
                    return Optional.of(new Resumed(turn, written));
                }
                return Optional.empty();
            }
            // 成员分段走同一条投影：成功轮与失败轮共用，避免两套写入顺序
            seq = appendOutcomes(sessionId, state, seq, outcomes, written);
            /*
             * 补课撞限等导致本链提前终止：过程已经落库，本轮按失败收口（不补空正文收口帧）。
             * 失败收口（ERROR + 轮次记账）由调用方的 fail(...) 统一写，这里只报原因。
             * 这种结束不出平台汇总；drain 只是把槽清空，组装器在提前终止时本来就不会记。
             */
            String stopped = MaRoundOutcomeJournal.stopReason();
            if (!stopped.isEmpty()) {
                RoundPlanClosing.drain();
                return Optional.of(new Resumed(failureTurn(stopped), written, stopped));
            }
            // 收口排在成员文件之后，刷新回放才能按同一顺序挂上清单
            seq = timeline.appendRoundClosings(sessionId, seq, RoundPlanClosing.drain(), written);
            TrialTurn turn = new TrialTurn();
            turn.setAssistantText(answerOf(outcomes, reply));
            /*
             * 最后一条不是助手正文时补一条**空正文**收口：否则刷新后这一轮仍会被判成没写完。
             * 不能把整轮正文再写一遍：成员分段（{@link TrialTimelineWriter#appendParticipantTurn}）
             * 的落库顺序是「正文 → 文件」，生成了文件的那一轮末尾正是文件行；再补一条同文正文，
             * 回放会把两段拼起来（同一位参与者的相邻正文会合并），刷新后答案变成两遍。
             */
            if (!endsWithAssistant(written)) {
                written.add(writer.append(sessionId, seq, EventType.ASSISTANT, "", null, null));
            }
            // 续跑完整成功：与首跑同口径，把已结算文件交给会话根并清理临时目录
            WorkspaceRunJournal.success(resumeScope);
            handover = true;
            finish = true;
            return Optional.of(new Resumed(turn, written));
        } catch (MaPauseSignal pause) {
            // 续跑中又有人问：先把已产生的计划帧落库，再按同一套事件补停等
            seq = timeline.appendPlanFrames(sessionId, seq, MaRoundPlanJournal.drain(), written);
            seq = timeline.appendRoundClosings(sessionId, seq, RoundPlanClosing.drain(), written);
            /*
             * 停等前把这一请求里已经推给页面的过程按直播顺序补落库：
             * 首次上场 / 交回 / 复检的正文与思考都在快照里，不补的话刷新回放只剩停等这一步。
             * 补写成功后 pauseRun 只补等待行、等待态选项与收口，避免同一位成员写两遍。
             */
            int beforePause = seq;
            if (pauseTimeline != null) {
                seq = pauseTimeline.persistBeforePause(sessionId, written);
            }
            TrialTurn waiting = pauseRun(sessionId, pause.state(), seq, written, seq > beforePause);
            // 再次停等：已成功结算的线路可以上交，但保留临时目录供下一次续跑
            handover = true;
            return Optional.of(new Resumed(waiting, written));
        } catch (RuntimeException ex) {
            /*
             * 续跑失败也要留痕：先把已产生的计划帧与已跑完的成员回合落库，
             * 再由调用方走现有 fail(...) 写失败收口（ERROR 事件 + 轮次记账）。
             * 顺序与成功轮一致（计划在前、成员在后），刷新后中栏仍能看到后半段跑到哪一步。
             *
             * 这里不再 throw：抛出去调用方拿不到 written，只能写一句失败说明，
             * 那就退回到「跑过、直播看过、库里一行没有」的原现象。
             */
            seq = timeline.appendPlanFrames(sessionId, seq, MaRoundPlanJournal.drain(), written);
            seq = appendOutcomes(sessionId, state, seq, MaRoundOutcomeJournal.drain(), written);
            timeline.appendRoundClosings(sessionId, seq, RoundPlanClosing.drain(), written);
            String reason = TrialFailure.userText(ex, "方案续跑失败");
            // 失败 / 超时 / 中断：关写入闸门，内层晚到写入与上交一律拒绝
            if (TrialFailure.isCancelled(ex) || TrialFailure.isTimeout(ex)) {
                WorkspaceRunJournal.abort(resumeScope);
            } else {
                WorkspaceRunJournal.failure(resumeScope);
            }
            log.warn("方案续跑失败，已落库已产生的过程 sessionId={} type={} reason={}",
                    sessionId, ex.getClass().getSimpleName(), reason);
            return Optional.of(new Resumed(failureTurn(reason), written, reason));
        } finally {
            MaRoundPlanJournal.clear();
            RoundPlanClosing.clearRequest();
            MaRoundOutcomeJournal.clear();
            LeafChoiceHolder.clear();
            ChoiceCaptureHolder.clear();
            // 续跑收尾：成功上交，失败 / 超时不上交；临时目录由 finish 决定是否删
            settleWorkspace(resumeScope, handover, finish);
            // 续跑结束也必须清作用域，避免池化线程把这条线带进下一次运行
            WorkspaceScopeContext.clear();
            WorkspaceActiveRunRegistry.clear(sessionId);
        }
    }

    /**
     * 用户所选只是承诺在下一条消息里再提供内容：留在等待态，等这条内容到了再续跑。
     *
     * <p>为什么不能直接续跑：选项文案只是「我稍后发给你」这类承诺，不是所问的内容。
     * 把它当成回复送进模型，这一位只会换一种说法再问一遍（同一访次里还会把
     * 前一张卡的选择回执顶掉）。这里只把回执留在作出选择的那张卡上，
     * 等待行原样重落库；用户下一条消息仍按同一条运行续跑，不再是新问题。
     *
     * <p>与「先停在这里」的区别：这里不是结束本轮，选项仍然表示继续，只是内容还没到；
     * 等待行仍是 WAITING，下一次发言会交给同一位成员继续，不需要再选一次。
     *
     * @param session  当前会话
     * @param state    等待中的快照
     * @param reply    用户这次选择的服务端权威文案
     * @param progress 本轮增量出口；可空
     * @return 本轮响应载体；快照不可用时为空
     */
    public Optional<Resumed> awaitAnswerContent(RunSession session, MaPauseSnapshot state, String reply,
                                                TrialProgress progress) {
        if (session == null || state == null || reply == null || reply.isBlank()) {
            return Optional.empty();
        }
        long sessionId = session.getId();
        int seq = events.nextSeq(sessionId);
        List<RunEvent> written = new ArrayList<>();
        AgentChoice repliedChoice = state.getChoice() == null
                ? new AgentChoice("", List.of(), reply.trim(), true)
                : state.getChoice().repliedAwaitingContent(reply.trim());
        /*
         * 回执写在这张卡上：主键取当前等待的那条 CHOICE，前端 / 回放都能原地收口，
         * 后面同一访次再出现别的询问，也不会把这条回执盖掉。
         */
        Long waitingChoiceId = events.findLatestWaitingChoice(sessionId).map(RunEvent::getId).orElse(null);
        RunEvent replied = timeline.choice(sessionId, seq, repliedChoice, waitingChoiceId);
        if (replied != null) {
            written.add(replied);
            if (progress != null) {
                progress.choice(repliedChoice, waitingChoiceId);
            }
            seq++;
        }
        /*
         * 快照改成「已回执、仍等下一条」后原样重落等待行：下一条消息仍按同一轮续跑。
         * 回执带 waiting，前端才知道这一轮还没真正答完；刷新后只留回执，不再露出选项。
         * 续跑入口看到 hasReply 也不再写第二张回执。
         */
        state.setChoice(repliedChoice);
        state.setSessionId(sessionId);
        waits.save(state);
        String name = state.getPausedMember() == null || state.getPausedMember().getParticipantName() == null
                || state.getPausedMember().getParticipantName().isBlank()
                ? state.getSchemeName() : state.getPausedMember().getParticipantName();
        TrialTurn turn = new TrialTurn();
        turn.setAssistantText("已记下你的选择，「" + (name == null || name.isBlank() ? "专家" : name)
                + "」等你补充内容后继续。");
        return Optional.of(new Resumed(turn, written));
    }

    /**
     * 续跑收尾的工作区上交。只有显式成功才交；失败 / 超时一律保留临时目录。
     *
     * @param scope    本次续跑作用域
     * @param handover 是否尝试上交
     * @param finish   是否在全部成功后删除临时目录
     */
    private void settleWorkspace(WorkspaceScope scope, boolean handover, boolean finish) {
        try {
            if (workspaceHandover != null && handover && !WorkspaceRunJournal.aborted(scope)) {
                // 与首跑同口径：先等内层终态，再只交已成功结算的部分；短窗口到点不判失败
                workspaceHandover.handoverSettled(scope);
                if (finish && !WorkspaceRunJournal.hasFailure(scope)) {
                    workspaceHandover.finish(scope);
                }
            }
        } catch (RuntimeException ex) {
            log.warn("[Agent][workspace] 续跑收尾上交失败 session={} cause={}",
                    scope.sessionKey(), ex.getMessage());
        } finally {
            WorkspaceRunJournal.end(scope);
        }
    }

    /**
     * 把本轮成员结果按直播顺序写成时间线事件。
     *
     * <p>成功与失败共用同一条路径：失败轮也必须让刷新后的中栏看到设计 / 实现 / 检查 / 打回的过程，
     * 不能只在内存里出现过。身份只认执行时那一份（{@link ChildOutcome#participant()}）。
     *
     * @param sessionId 会话主键
     * @param state     停等快照（判定本轮是否交接给下一位）
     * @param seq       下一条事件序号
     * @param outcomes  已跑完的成员结果；空则一行都不写
     * @param written   已写事件收集器
     * @return 推进后的下一条序号
     */
    private int appendOutcomes(long sessionId, MaPauseSnapshot state, int seq, List<ChildOutcome> outcomes,
                               List<RunEvent> written) {
        if (outcomes == null || outcomes.isEmpty()) {
            return seq;
        }
        List<RouteSegment> allSegments = segmentsOf(outcomes);
        if (allSegments.isEmpty()) {
            return seq;
        }
        /*
         * 检查缺结论后用户选了「让检查重新检查」：这次重检是同一成员的新访次，
         * 必须整段补写新的机械路由行，前端才会另起一张结论卡；旧卡的停等问句与用户选择
         * 已经在上方落库，保留为已结束的询问记录，不能和新结论叠在一起。
         */
        boolean checkRetry = state != null && state.getPausedMember() != null
                && MaPauseMember.STEP_CHECK_RETRY.equals(state.getPausedMember().getStepKind());
        /*
         * 只有「第 0 段确实是被回复的那位」时，身份 / 路由才算已经写过，可以只追加正文。
         *
         * <p>为什么不能只看「outcome 里有没有被停住的那位」：补人确认后的续跑里，
         * 第 0 段常常是刚补进来、还没上过场的成员，而被停住的那位排在后面。
         * 那种情况下第 0 段的身份行压根没写过，按旧口径跳过它，刷新后这一位
         * 第一次上场的思考 / 正文就会粘到上一位名下。
         */
        boolean firstContinuesPaused = continuesPausedMember(state, outcomes.get(0));
        if (checkRetry || handOffToNext(state, outcomes) || !firstContinuesPaused) {
            RoutedTurn routed = new RoutedTurn(
                    "", null, allSegments, List.of(), null, null, null, null, null, null);
            return timeline.appendRouterSegments(sessionId, seq, routed, written);
        }
        ChildOutcome first = outcomes.get(0);
        /*
         * 被回复的那位身份 / 路由已经写过：只追加它这次续跑新产生的思考与正文，
         * 卡片仍是同一张；回复行已在上方落库，这里不再重复写。
         */
        int next = timeline.appendParticipantTurn(sessionId, seq, first.turn(), written);
        List<RouteSegment> rest = segmentsOf(outcomes.subList(1, outcomes.size()));
        if (rest.isEmpty()) {
            return next;
        }
        RoutedTurn routed = new RoutedTurn(
                "", null, rest, List.of(), null, null, null, null, null, null);
        return timeline.appendRouterSegments(sessionId, next, routed, written);
    }

    /**
     * 失败轮的正文载体：只用来把原因带出续跑入口，不落库（失败收口由 ERROR 事件承担）。
     *
     * @param reason 失败说明
     * @return 带失败说明的回合
     */
    private static TrialTurn failureTurn(String reason) {
        TrialTurn turn = new TrialTurn();
        turn.setAssistantText(reason);
        return turn;
    }

    /**
     * 第 0 段是不是被回复的那位（身份 / 路由已经写过，只追加正文）。
     *
     * <p>与 {@link #handOffToNext} 互补：那只回答「被答复的那位还跑不跑」，
     * 这里回答「跑在最前面的这一段是不是它」。补人确认后的续跑两者会同时为真，
     * 必须按这一段自己的路由键判断，不能拿「列表里存在它」当第 0 段的身份证明。
     *
     * @param state 停等快照；可空
     * @param first 第 0 段续跑结果
     * @return true 表示这一段就是被回复的那位
     */
    private static boolean continuesPausedMember(MaPauseSnapshot state, ChildOutcome first) {
        MaPauseMember paused = state == null ? null : state.getPausedMember();
        String pausedKey = paused == null || paused.getRouteKey() == null ? "" : paused.getRouteKey().trim();
        if (pausedKey.isEmpty()) {
            return false;
        }
        return pausedKey.equals(routeKeyOf(first));
    }

    /**
     * 续跑是否交接给计划下一位（询问者不再重跑）。
     *
     * <p>判定与 {@link RouterTrialExecutor#resumeSerial} 同口径，但不重复读候选：
     * 询问者一旦交接就不再出现在本轮 outcome 里，所以「outcome 里有被答复的那位」
     * 说明它自己接着干了，否则就是新上场的成员。remaining 为空的旧停等一律不算交接。
     *
     * @param state    停等快照
     * @param outcomes 本轮续跑结果
     * @return true 表示本轮 outcome 都是新上场的成员
     */
    private static boolean handOffToNext(MaPauseSnapshot state, List<ChildOutcome> outcomes) {
        MaPauseMember paused = state.getPausedMember();
        if (paused == null || state.getRemaining() == null || state.getRemaining().isEmpty()) {
            return false;
        }
        String key = paused.getRouteKey() == null ? "" : paused.getRouteKey().trim();
        if (key.isEmpty() || outcomes == null) {
            return false;
        }
        // 被答复的询问者若自己重跑，outcome 里一定有它的 route_key；没有才是交接
        return outcomes.stream().noneMatch(outcome -> key.equals(routeKeyOf(outcome)));
    }

    /**
     * 从续跑结果里取路由键：优先取意图上的候选（生产路径总有），
     * 退化到参与者身份（测试 / 旧结果可能没有完整意图）。
     *
     * @param outcome 续跑结果；可空
     * @return 路由键；都缺时为空串
     */
    private static String routeKeyOf(ChildOutcome outcome) {
        if (outcome == null) {
            return "";
        }
        if (outcome.intent() != null && outcome.intent().candidate() != null
                && outcome.intent().candidate().route() != null
                && outcome.intent().candidate().route().getRouteKey() != null) {
            return outcome.intent().candidate().route().getRouteKey().trim();
        }
        ParticipantView participant = outcome.participant();
        return participant == null || participant.routeKey() == null ? "" : participant.routeKey().trim();
    }

    /**
     * 停止等待中的方案运行：按现网中断口径收口，会话本身仍可继续。
     *
     * <p>等待期间没有请求线程在跑；不显式收口的话，刷新后卡内仍停在「等待你的回复」。
     * 这里把等待行迁成 CANCELLED，并补一条回复态 CHOICE（清掉 chips）+「已中断」闭环。
     *
     * @param sessionId 会话
     * @param userId    会话归属人（仅日志用，不落正文）
     * @return true 表示确实停掉了一条等待中的运行
     */
    public boolean stopWaiting(long sessionId, long userId) {
        return stopWaitingInternal(sessionId, userId, "已中断", "已中断") != null;
    }

    /**
     * 按用户选择真正停住等待中的方案运行：不再开下一位、不再调模型。
     *
     * <p>用于平台缺结论停等的「先停在这里」与自填「不做了 / 就这样吧」：
     * 若把这些话当续跑输入交给当前停等成员，就会空转或把验收假记成通过。
     *
     * @param sessionId  会话
     * @param userId     会话归属人（仅日志）
     * @param replyLabel 写进 CHOICE.reply 的展示文案（如「先停在这里」）
     * @return 已落库事件与预览正文；没有等待行时为空
     */
    public Optional<Resumed> stopWaitingAsReply(long sessionId, long userId, String replyLabel) {
        String label = replyLabel == null || replyLabel.isBlank() ? "先停在这里" : replyLabel.trim();
        String close = "已按你的选择停在这里，本轮不再继续。";
        List<RunEvent> written = stopWaitingInternal(sessionId, userId, label, close, false);
        if (written == null) {
            return Optional.empty();
        }
        TrialTurn turn = new TrialTurn();
        turn.setAssistantText(close);
        return Optional.of(new Resumed(turn, written));
    }

    /**
     * 用户自己打字明确要求停止：结束本轮，不交给下一位，也不写成失败。
     *
     * <p>与 {@link #stopWaitingAsReply} 的区别只在收口形态：
     * 等待卡同样收成已答复并保留用户原话；但**不写 ERROR**，而是复用现有
     * {@code scheme-main} 短交接投影，由方案主说一句「已按你的意思结束本轮」，
     * 再补一条空正文助手事件让本轮正常收口。
     *
     * @param sessionId  会话
     * @param userId     会话归属人（仅日志）
     * @param replyLabel 写进 CHOICE.reply 的用户原话
     * @return 已落库事件与预览正文；没有等待行时为空
     */
    public Optional<Resumed> stopWaitingAsUserStop(long sessionId, long userId, String replyLabel) {
        String label = replyLabel == null || replyLabel.isBlank() ? "不做了" : replyLabel.trim();
        String close = "已按你的意思结束本轮";
        List<RunEvent> written = stopWaitingInternal(sessionId, userId, label, close, true);
        if (written == null) {
            return Optional.empty();
        }
        TrialTurn turn = new TrialTurn();
        turn.setAssistantText(close);
        return Optional.of(new Resumed(turn, written));
    }

    /**
     * 停止等待中的方案运行（可自定义回复行与收口说明）。
     *
     * @param sessionId  会话
     * @param userId     会话归属人（仅日志）
     * @param replyLabel CHOICE 回复展示文案
     * @param closeText  收口说明
     * @return 本方法新落库的事件；没有可停等待行时 null
     */
    private List<RunEvent> stopWaitingInternal(long sessionId, long userId, String replyLabel, String closeText) {
        return stopWaitingInternal(sessionId, userId, replyLabel, closeText, false);
    }

    /**
     * 停止等待中的方案运行。
     *
     * <p>两种收口共用同一条「等待行迁 CANCELLED + CHOICE 已答复」路径：
     * <ul>
     *   <li>{@code schemeMainClosure=false}：原有中断 / hold 口径，补一条 ERROR 闭环；</li>
     *   <li>{@code schemeMainClosure=true}：用户自己打字要求停止，补方案主短交接 + 空正文助手事件，
     *       不写成失败 ERROR。</li>
     * </ul>
     *
     * @param sessionId         会话
     * @param userId            会话归属人（仅日志）
     * @param replyLabel        CHOICE 回复展示文案
     * @param closeText         收口说明
     * @param schemeMainClosure true 表示用方案主短交接收口（用户自己打字停止）
     * @return 本方法新落库的事件；没有可停等待行时 null
     */
    private List<RunEvent> stopWaitingInternal(long sessionId, long userId, String replyLabel, String closeText,
                                               boolean schemeMainClosure) {
        Optional<MaPauseSnapshot> found = waits.findWaiting(sessionId);
        if (found.isEmpty()) {
            return null;
        }
        if (!waits.markCancelled(sessionId)) {
            return null;
        }
        MaPauseSnapshot state = found.get();
        List<RunEvent> written = new ArrayList<>();
        int seq = events.nextSeq(sessionId);
        String label = replyLabel == null || replyLabel.isBlank() ? "已中断" : replyLabel.trim();
        String close = closeText == null || closeText.isBlank() ? "已中断" : closeText.trim();
        if (state.getChoice() != null) {
            // 同样把「被答复的等待事件」主键写进回复，回放才能原地收口而不是多一张卡
            Long waitingChoiceId = events.findLatestWaitingChoice(sessionId)
                    .map(RunEvent::getId).orElse(null);
            RunEvent replied = timeline.choice(sessionId, seq++, state.getChoice().replied(label), waitingChoiceId);
            if (replied != null) {
                written.add(replied);
            }
        }
        // 等待中的本轮计划也要收成「已结束」：否则刷新后计划卡 / 头像仍按光标显示「执行中」
        if (state.getMaPlanId() != null && !state.getMaPlanId().isBlank()) {
            int stepIndex = state.getDone() == null ? 1 : state.getDone().size() + 1;
            String pausedKey = state.pausedKey();
            MaRoundPlan cancelled = new MaRoundPlan(state.getMaPlanId().trim(),
                    Math.max(1, state.getMaPlanVersion()), List.of(), List.of(), MaPlanJoin.DEFAULT,
                    new MaPlanCursor(stepIndex, pausedKey, 1, MaPlanCursor.STATE_CANCELLED));
            PlanView plan = new PlanView(cancelled.planId(), PlanState.CANCELLED, List.of(), cancelled);
            written.add(writer.append(sessionId, seq++, EventType.PLAN, plan.summary(),
                    PlanJson.planPayload(plan), null, null));
        }
        if (schemeMainClosure) {
            // 方案主一句机械收口：复用现有 scheme-main 投影，不拉下一位、不写失败
            seq = timeline.appendSchemeMainLine(sessionId, seq, stopLineParticipantId(state), schemeNameOf(state),
                    close, written);
            // 空正文助手事件只用于收口本轮，不产生第二条可见气泡
            written.add(writer.append(sessionId, seq, EventType.ASSISTANT, "", null, null));
        } else {
            written.add(writer.append(sessionId, seq, EventType.ERROR, close, null, null));
        }
        log.info("停止等待回复的方案运行 sessionId={} userId={} scheme={} reply={} schemeMainClosure={}",
                sessionId, userId, state.getSchemeName(), label, schemeMainClosure);
        return written;
    }

    /**
     * 方案主短交接的参与者 id：同一方案内稳定，前端据此把收口句与方案主认到一起。
     *
     * @param state 停等快照
     * @return 非空参与者 id
     */
    private static String stopLineParticipantId(MaPauseSnapshot state) {
        Long maId = state == null ? null : state.getMaDefId();
        return "ma-stop-" + (maId == null ? "agent" : maId);
    }

    /**
     * 方案主展示名：优先方案名，缺失时用中性称呼，不拿位成员名充数。
     *
     * @param state 停等快照
     * @return 非空展示名
     */
    private static String schemeNameOf(MaPauseSnapshot state) {
        String name = state == null ? "" : trim(state.getSchemeName());
        return name.isEmpty() ? "方案" : name;
    }

    /**
     * @param value 原文；可空
     * @return 去空白后的文本；空值返回空串
     */
    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    /**
     * 把一位快照成员还原成时间线分段。
     *
     * @param member 成员
     * @return 分段；没有身份时 null（跳过行不建卡）
     */
    private static RouteSegment segmentOf(MaPauseMember member) {
        if (member == null) {
            return null;
        }
        ParticipantView participant = member.participant();
        if (participant == null) {
            return null;
        }
        return new RouteSegment(member.getRouteLine(), member.getTurn(), member.getError(),
                member.getChildren(), member.getReasoning(), member.getWorkflow(),
                member.getConclusionName(), member.getConclusionReasoning(), participant,
                // 停等时补写已跑完成员：判定短句与思考一起写回，否则刷新 / 回放整段消失
                member.getMainNote());
    }

    /**
     * 成员结果 → 时间线分段。
     *
     * <p>身份只取 {@link ChildOutcome#participant()}（子执行时在嵌套上下文内算好的那一份）。
     * 不能在这里调 {@link ChildRunner#viewOf} 重算：续跑时 {@link MaNestedContext} 已退出，
     * 深度 / 父键都丢了，剩余成员会被落成 {@code p-0-root-*}，回放时跑出方案内框。
     *
     * @param outcome 子结果
     * @return 分段；身份不可识别时 null
     */
    private static RouteSegment segmentOf(ChildOutcome outcome) {
        if (outcome == null) {
            return null;
        }
        ParticipantView participant = outcome.participant();
        if (participant == null) {
            return null;
        }
        String line = outcome.intent().routeLine();
        return new RouteSegment(line, outcome.turn(), outcome.error(), outcome.children(),
                outcome.reasoning(), outcome.workflow(), outcome.conclusionName(),
                outcome.conclusionReasoning(), participant,
                /*
                 * 续跑（询问选完 / 停等恢复）同样要把判定短句带进落库事件：
                 * 直播由 emitMainNote 推过一遍，缺了这一项，刷新 / 回放只剩成员正文，
                 * 「无严重偏离，交给 X」和它的判定思考都会消失。
                 */
                outcome.mainNote());
    }

    /**
     * 一批成员结果 → 时间线分段；没有身份的行跳过（不建空卡）。
     *
     * @param outcomes 成员结果；可空
     * @return 分段列表；不会为 null
     */
    private static List<RouteSegment> segmentsOf(List<ChildOutcome> outcomes) {
        if (outcomes == null || outcomes.isEmpty()) {
            return List.of();
        }
        List<RouteSegment> segments = new ArrayList<>();
        for (ChildOutcome outcome : outcomes) {
            RouteSegment segment = segmentOf(outcome);
            if (segment != null) {
                segments.add(segment);
            }
        }
        return segments;
    }

    /**
     * 本轮响应正文：优先最后一位有正文的成员，其次被回复成员，最后用一句明确的说明。
     *
     * @param outcomes 续跑结果
     * @param reply    用户回复
     * @return 非空正文
     */
    private static String answerOf(List<ChildOutcome> outcomes, String reply) {
        for (int i = outcomes.size() - 1; i >= 0; i--) {
            ChildOutcome outcome = outcomes.get(i);
            if (outcome != null && outcome.turn() != null && outcome.turn().getAssistantText() != null
                    && !outcome.turn().getAssistantText().isBlank()) {
                return outcome.turn().getAssistantText();
            }
        }
        return "已根据你的回复继续完成：" + reply;
    }

    /**
     * 已写事件末尾是否已经有一条助手正文（回放据此收口）。
     *
     * @param written 已写事件
     * @return true 表示已收口
     */
    private static boolean endsWithAssistant(List<RunEvent> written) {
        for (int i = written.size() - 1; i >= 0; i--) {
            RunEvent event = written.get(i);
            if (event == null || event.getEventType() == null) {
                continue;
            }
            return EventType.ASSISTANT.code().equalsIgnoreCase(event.getEventType());
        }
        return false;
    }

    /**
     * 判断该成员是否是「让检查重新检查」之后的按新访次续跑。
     *
     * <p>重检沿用上一张停等卡的 routeKey，这个键一定已经进过 writtenKeys；
     * 若再按旧口径走 turnOnly，新结论 / 新问句会被追加到旧停等卡上。
     * 因此只要标记了 CHECK_RETRY，或路由行是平台机械生成的「重新检查 · …」，
     * 都按新成员段写入，旧卡保留为已结束的询问记录。
     *
     * @param member 停等快照里的成员
     * @return true 表示按新访次写路由行
     */
    private static boolean isCheckRetryVisit(MaPauseMember member) {
        if (member == null) {
            return false;
        }
        if (MaPauseMember.STEP_CHECK_RETRY.equals(member.getStepKind())) {
            return true;
        }
        String line = member.getRouteLine();
        return line != null && line.trim().startsWith("重新检查");
    }

    /**
     * 到顶卡这一次机会是否已经被用户用掉。
     *
     * <p>标记与回修计数同存一份 map，键是 {@link SchemeRoundPlanTracker#CAP_RECHECK_PREFIX}
     * 加闸门路由键；停等快照落库 / 恢复都会带上它。只读，不改状态。
     *
     * @param state 等待快照
     * @return true 表示用户已经在这道闸门的到顶卡上作过选择
     */
    private static boolean capConsumed(MaPauseSnapshot state) {
        if (state == null || state.getGateReworks() == null) {
            return false;
        }
        String key = state.pausedKey();
        return key != null && !key.isEmpty()
                && state.getGateReworks().containsKey(SchemeRoundPlanTracker.CAP_RECHECK_PREFIX + key);
    }

    /**
     * 成员去重键：与 ChildRunner 的 route_key 口径一致，空键退回参与者 id。
     *
     * @param member 成员
     * @return 非空键
     */
    private static String keyOf(MaPauseMember member) {
        if (member == null) {
            return "";
        }
        String key = member.getRouteKey();
        if (key != null && !key.isBlank()) {
            return key.trim();
        }
        return member.getParticipantId() == null ? "" : member.getParticipantId().trim();
    }
}
