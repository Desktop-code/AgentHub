package com.agenthub.runtime.application.router;

import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.agent.domain.model.AgentRoute;
import com.agenthub.agent.domain.model.AgentRunMode;
import com.agenthub.agent.domain.model.AgentRuntimeConfig;
import com.agenthub.runtime.application.ChildPlanApprovalRegistry;
import com.agenthub.runtime.application.PlanTrialExecutor;
import com.agenthub.runtime.application.TrialBindingLoader;
import com.agenthub.runtime.application.TrialMemoryCoordinator;
import com.agenthub.runtime.domain.model.AgentChoice;
import com.agenthub.runtime.domain.model.EffectiveLimits;
import com.agenthub.runtime.domain.model.GateResultCapture;
import com.agenthub.runtime.domain.model.MaGateResult;
import com.agenthub.runtime.domain.model.MemberConclusion;
import com.agenthub.runtime.domain.model.MaMainNote;
import com.agenthub.runtime.domain.model.MaPauseSnapshot;
import com.agenthub.runtime.domain.model.MaRunSpec;
import com.agenthub.runtime.domain.model.ParticipantView;
import com.agenthub.runtime.domain.model.PlanView;
import com.agenthub.runtime.domain.model.TrialPlan;
import com.agenthub.runtime.domain.model.TrialTurn;
import com.agenthub.runtime.domain.service.ChoiceCaptureHolder;
import com.agenthub.runtime.domain.service.GateResultCaptureHolder;
import com.agenthub.runtime.domain.model.MemberConclusionCapture;
import com.agenthub.runtime.domain.service.MemberConclusionCaptureHolder;
import com.agenthub.runtime.domain.service.TrialProgress;
import com.agenthub.runtime.infra.agentscope.ReActTrialExecutor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 主及时纠错（方案级开关，默认关闭）的串行链行为。所属域：runtime 的测试（MA 专用）。
 *
 * <p>不连库、不打模型：方案主判定走 {@link ReActTrialExecutor#evaluate} 桩，子成员走
 * {@link ReActTrialExecutor#execute} 桩，检查仍由真实的 {@code GateReworkPolicy} 判定。
 *
 * <p>硬约束验证：
 * <ul>
 *   <li>开关关闭 / 旧方案未配置：交接不调模型，名单、检查上场与闸门打回与改前一致；</li>
 *   <li>打开且没有严重偏离：只署短交接交给下一位，检查仍上场，主不写长审稿；</li>
 *   <li>打开且严重偏离：交回刚刚交卷的同一成员只补偏离，补完再判一次，同一 planId 不第二次派发；</li>
 *   <li>连续交回到顶 / 任务可能理解有误：走现有停等问用户，不换人、不无限循环；</li>
 *   <li>主认为没有严重偏离不等于验收通过：检查仍可不通过并走已落地的闸门打回。</li>
 * </ul>
 */
class MaMainCorrectionSequenceTest {

    private static final long DEADLINE = System.nanoTime() + 60_000_000_000L;
    /** 方案主判定模型实例 id：与 spec 的 judge 槽一致，确保走同一份模型配置 */
    private static final long MAIN_MODEL = 9L;

    private TrialBindingLoader loader;
    private ReActTrialExecutor react;
    private TrialMemoryCoordinator memory;
    private AnswerAggregator answers;
    private ChildRunner runner;    private final AtomicInteger checkVisits = new AtomicInteger();
    private final AtomicInteger deliverVisits = new AtomicInteger();
    private final AtomicInteger mainJudges = new AtomicInteger();

    @BeforeEach
    void setUp() {
        loader = mock(TrialBindingLoader.class);
        react = mock(ReActTrialExecutor.class);
        memory = mock(TrialMemoryCoordinator.class);
        answers = mock(AnswerAggregator.class);
        runner = new ChildRunner(loader, react, memory,
                mock(PlanTrialExecutor.class), new ChildPlanApprovalRegistry(),
                mock(org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor.class),
                mock(MaTargetRunner.class), null, answers);
        when(memory.recallDurable(any(), anyString()))
                .thenReturn(new TrialMemoryCoordinator.Augmented("", List.of()));
        when(answers.resolveRouterModel(any(), any())).thenReturn(Optional.of(MAIN_MODEL));
        // 生产链路会给平台手拼的判定提示补 L1；窄测的 executor 是桩，这里按同形返回
        when(react.systemPromptWithPrefix(anyString())).thenAnswer(inv -> "【平台前缀】\n\n" + inv.getArgument(0));
        when(loader.loadReact(any(), any(), any())).thenAnswer(inv -> planFor(inv.getArgument(0)));
        when(loader.loadReact(any(), any(), any(), org.mockito.ArgumentMatchers.anyBoolean()))
                .thenAnswer(inv -> planFor(inv.getArgument(0)));
        ChoiceCaptureHolder.begin();
    }

    @AfterEach
    void tearDown() {
        ChoiceCaptureHolder.clear();
        MaRoundPlanScope.clear();
        while (GateResultCaptureHolder.current() != null) {
            GateResultCaptureHolder.end();
        }
        while (MemberConclusionCaptureHolder.current() != null) {
            MemberConclusionCaptureHolder.end();
        }
    }

    /**
     * 开关关闭：交接不调模型，检查照常上场并通过，名单与改前一致。
     */
    @Test
    void disabledNeverCallsMainModel() {
        List<RoutedIntent> intents = roster();
        Capture progress = new Capture();
        SchemeRoundPlanTracker tracker = startTracker(intents, progress, false);
        MaRoundPlanScope.bind(tracker);
        stubChildren(true);

        List<ChildOutcome> outcomes = run(intents, tracker, true, progress);

        assertEquals(3, outcomes.size(), "询问 → 实现 → 检查");
        assertEquals(1, checkVisits.get(), "检查仍要上场");
        assertEquals(0, mainJudges.get(), "关闭时不调方案主判定模型");
        verify(react, never()).evaluate(any(), anyString(), anyString(), any(), any());
        assertNull(outcomes.get(1).mainNote(), "关闭时没有主纠错短交接");
    }

    /**
     * 打开且没有严重偏离：只署短交接交给检查，不写长审稿、不跳过检查。
     */
    @Test
    void alignedHandsOffToCheckWithShortLine() {
        List<RoutedIntent> intents = roster();
        Capture progress = new Capture();
        SchemeRoundPlanTracker tracker = startTracker(intents, progress, true);
        MaRoundPlanScope.bind(tracker);
        stubChildren(true);
        stubMain(verdict -> "{\"verdict\":\"NO_DEVIATION\",\"reason\":\"\"}");

        List<ChildOutcome> outcomes = run(intents, tracker, true, progress);

        assertEquals(3, outcomes.size(), "没有严重偏离就不交回、不改名单");
        assertEquals(1, checkVisits.get(), "检查必须上场，主判断不等于验收");
        MaMainNote note = outcomes.get(1).mainNote();
        assertNotNull(note, "实现交卷后应有一条主短交接");
        assertEquals("无严重偏离，交给游戏体验检查", note.line(), "只署一句短交接");
        assertNull(note.reasoning(), "没有思考时不编造");
        // 直播侧：短交接按方案主身份推送，正文仍是短句
        assertEquals(List.of("无严重偏离，交给游戏体验检查"), progress.mainRoutes);
        assertEquals(ParticipantView.KIND_SCHEME_MAIN, progress.mainKind);
    }

    /**
     * 打开且严重偏离：交回刚刚交卷的同一成员，补完再判一次，没有偏离才交给检查。
     */
    @Test
    void deviationHandsBackToSameMemberThenAligned() {
        List<RoutedIntent> intents = roster();
        Capture progress = new Capture();
        SchemeRoundPlanTracker tracker = startTracker(intents, progress, true);
        MaRoundPlanScope.bind(tracker);
        stubChildren(true);
        stubMain(verdict -> verdict == 1
                ? "{\"verdict\":\"SEVERE_DEVIATION\",\"reason\":\"做成了另一款游戏\"}"
                : "{\"verdict\":\"NO_DEVIATION\",\"reason\":\"\"}");

        List<ChildOutcome> outcomes = run(intents, tracker, true, progress);

        assertEquals(4, outcomes.size(), "询问 → 实现 → 交回补偏离 → 检查");
        assertEquals(2, deliverVisits.get(), "同一成员第二次上场只补偏离");
        assertEquals(1, checkVisits.get(), "补完后仍由检查验收");
        assertTrue(outcomes.get(2).intent().routeLine().contains("交回游戏实现"),
                "交回的是刚交卷的已上场成员：" + outcomes.get(2).intent().routeLine());
        assertEquals(1, tracker.mainCorrectionCount("game_implement"), "主纠错次数单独计一次");
        assertEquals(0, tracker.reworkCount("game_experience_check"), "主纠错不占闸门回修次数");
        // 同一 planId、同一张计划，没有第二次派发
        Set<String> planIds = new LinkedHashSet<>();
        progress.plans.forEach(view -> planIds.add(view.planId()));
        assertEquals(Set.of(tracker.planId()), planIds);
        assertEquals(3, tracker.plan().size(), "交回仍是原计划的三步");
    }

    /**
     * 连续交回到顶仍严重偏离：停等问用户，不换人、不无限循环。
     */
    @Test
    void exhaustedMainCorrectionPausesForUser() {
        List<RoutedIntent> intents = roster();
        SchemeRoundPlanTracker tracker = startTracker(intents, new Capture(), true);
        MaRoundPlanScope.bind(tracker);
        stubChildren(true);
        stubMain(verdict -> "{\"verdict\":\"SEVERE_DEVIATION\",\"reason\":\"仍然不是井字棋\"}");

        MaPauseSignal signal = assertThrows(MaPauseSignal.class,
                () -> run(intents, tracker, true, new Capture()));
        MaPauseSnapshot state = signal.state();
        assertEquals(2, tracker.mainCorrectionCount("game_implement"), "默认上限 2 次，到顶就停");
        assertEquals(2, state.getMainReworks().get("game_implement"),
                "主纠错次数随停等快照落库，续跑不会被清零");
        assertTrue(state.isMaMainCorrection(), "停等快照锁定本轮开关");
        assertNotNull(state.getChoice(), "到顶必须给用户可点选择");
        assertTrue(state.getChoice().question().contains("主纠错"), state.getChoice().question());
        assertEquals(3, deliverVisits.get(), "原实现一次 + 两次补偏离；到顶不再派回");
        assertEquals(0, checkVisits.get(), "没到检查就被主拦住（严重偏离）");
    }

    /**
     * 主认为任务可能被理解错：停等问用户，不擅自打回、不换人。
     */
    @Test
    void misunderstoodPausesWithQuestion() {
        List<RoutedIntent> intents = roster();
        SchemeRoundPlanTracker tracker = startTracker(intents, new Capture(), true);
        MaRoundPlanScope.bind(tracker);
        stubChildren(true);
        stubMain(verdict -> "{\"verdict\":\"TASK_MISUNDERSTOOD\",\"reason\":\"「再来一局」是重开还是撤销？\"}");

        MaPauseSignal signal = assertThrows(MaPauseSignal.class,
                () -> run(intents, tracker, true, new Capture()));
        assertNotNull(signal.state().getChoice());
        assertTrue(signal.state().getChoice().question().contains("没有对上任务"),
                signal.state().getChoice().question());
        assertEquals(0, tracker.mainCorrectionCount("game_implement"), "问用户不算交回");
    }

    /**
     * 成员自己停等问用户时，不再叠一次主判断：交卷正文是问句，主不评价、不推交接。
     */
    @Test
    void memberPausedQuestionSkipsMainJudge() {
        List<RoutedIntent> intents = roster();
        SchemeRoundPlanTracker tracker = startTracker(intents, new Capture(), true);
        MaRoundPlanScope.bind(tracker);
        stubChildren(true);
        stubMain(verdict -> "{\"verdict\":\"NO_DEVIATION\",\"reason\":\"\"}");
        // 实现者交卷时同时挂了可点询问：本轮已经停在它这里问用户
        // 用 doAnswer 重写桩：when(...) 会在注册时先打一次 mock，命中旧桩里的空 plan
        org.mockito.Mockito.doAnswer(inv -> {
            TrialPlan plan = inv.getArgument(0);
            if (plan.getAgentId() == 2L) {
                deliverVisits.incrementAndGet();
                ChoiceCaptureHolder.current().accept(AgentChoice.of("要用哪种棋盘配色？", List.of(
                        new AgentChoice.Option("dark", "深色"),
                        new AgentChoice.Option("light", "浅色"))));
                return turn("实现前先确认棋盘配色");
            }
            return turn("已完成");
        }).when(react).execute(any(), anyString(), anyLong(), anyLong(), any());

        MaPauseSignal signal = assertThrows(MaPauseSignal.class,
                () -> run(intents, tracker, true, new Capture()));
        assertEquals(0, mainJudges.get(), "成员已经停等问用户，主不再叠一次判定");
        assertTrue(signal.state().getChoice().question().contains("棋盘配色"));
        assertEquals(1, deliverVisits.get(), "停等只停在当前成员，不往后派");
        assertTrue(signal.state().getPausedMember().getAnswer().contains("确认棋盘配色"),
                "停的是刚交卷的成员本人，快照里没有主短交接");
    }

    /**
     * 到顶停等后用户点了「再交回」：这位成员先按用户的话再交一次，
     * 仍偏离才再次停下问用户，不会「点了立刻又被问一遍」，也不会无限自动循环。
     *
     * <p>放行靠显式 resumePassFirst，不用 index==0：否则新计划第一位到顶也会被误放。
     */
    @Test
    void resumeAfterExhaustedLetsMemberTryOnceMore() {
        List<RoutedIntent> intents = roster();
        SchemeRoundPlanTracker tracker = startTracker(intents, new Capture(), true);
        MaRoundPlanScope.bind(tracker);
        // 停等快照里恢复的既有次数：这位成员已经用满 2 次交回
        tracker.restoreMainCorrectionCounts(java.util.Map.of("game_implement", 2));
        stubChildren(true);
        stubMain(verdict -> "{\"verdict\":\"SEVERE_DEVIATION\",\"reason\":\"还是不完整\"}");

        // 用户答复后续跑：显式打上放行标记；检查仍在名单里
        MaPauseSignal signal = assertThrows(MaPauseSignal.class,
                () -> runResumed(intents.subList(1, 3), tracker, true, new Capture()));
        assertEquals(2, deliverVisits.get(), "用户答复后该成员再交一次 + 一次补偏离；到顶不再派回");
        assertEquals(3, tracker.mainCorrectionCount("game_implement"), "补偏离仍计入上限，下一次就停");
        assertEquals(0, checkVisits.get(), "仍严重偏离，没到检查就被主拦住（不换人）");
        assertTrue(signal.state().getChoice().question().contains("主纠错"));
    }

    /**
     * 全新计划第一位就是普通交付者：连续严重偏离到顶必须停问用户，不得因下标是 0 放行。
     */
    @Test
    void freshPlanFirstMemberAtCapPausesWithoutResumeFlag() {
        List<RoutedIntent> intents = List.of(roster().get(1), roster().get(2));
        SchemeRoundPlanTracker tracker = startTracker(intents, new Capture(), true);
        MaRoundPlanScope.bind(tracker);
        stubChildren(true);
        stubMain(verdict -> "{\"verdict\":\"SEVERE_DEVIATION\",\"reason\":\"仍然不是井字棋\"}");

        MaPauseSignal signal = assertThrows(MaPauseSignal.class,
                () -> run(intents, tracker, true, new Capture()));
        assertEquals(2, tracker.mainCorrectionCount("game_implement"), "到顶就停");
        assertEquals(3, deliverVisits.get(), "原实现一次 + 两次补偏离；不得因 index==0 再放一次");
        assertEquals(0, checkVisits.get(), "没到检查");
        assertTrue(signal.state().getChoice().question().contains("主纠错"));
    }

    /**
     * 主认为没有严重偏离之后，检查仍可不通过并走已落地的闸门打回。
     */
    @Test
    void alignedStillAllowsGateRework() {
        List<RoutedIntent> intents = roster();
        SchemeRoundPlanTracker tracker = startTracker(intents, new Capture(), true);
        MaRoundPlanScope.bind(tracker);
        stubChildren(false);
        stubMain(verdict -> "{\"verdict\":\"NO_DEVIATION\",\"reason\":\"\"}");

        List<ChildOutcome> outcomes = run(intents, tracker, true, new Capture());

        assertEquals(5, outcomes.size(), "询问 → 实现 → 检查 → 补课 → 复检");
        assertEquals(2, checkVisits.get(), "检查先不通过、再复检");
        assertEquals(1, tracker.reworkCount("game_experience_check"), "细验收仍走闸门打回");
        assertEquals(0, tracker.mainCorrectionCount("game_implement"), "闸门打回不占主纠错次数");
    }

    /**
     * 执行一次串行链，传入允许停等的 scope 与方案来源。
     *
     * @param intents    名单
     * @param tracker    计划跟踪器
     * @param leafChoice 是否允许成员询问 / 停等
     * @return 各步结果
     */
    private List<ChildOutcome> run(List<RoutedIntent> intents, SchemeRoundPlanTracker tracker, boolean leafChoice,
                                   TrialProgress progress) {
        MaPauseScope scope = MaPauseScope.root(7L, "游戏研发团队", "router_then_sequence", 0, "",
                "做一局井字棋", "做一局井字棋", List.of(), null, "", "", tracker.planId(), 1);
        return runner.runFixedSequence(parent(), "做一局井字棋", "做一局井字棋", 7L, 51L, DEADLINE,
                progress, null, null, intents, AgentRuntimeConfig.parse("{}", AgentRunMode.ROUTER.name()),
                scope, List.of(), null, leafChoice, GateReworkPolicy.of(intents), spec());
    }

    /**
     * 用户答复后的续跑：显式 resumePassFirst，步骤元数据按普通步（与真实续跑入口对齐）。
     *
     * @param intents    续跑名单
     * @param tracker    计划跟踪器
     * @param leafChoice 是否允许停等
     * @param progress   进度出口
     * @return 各步结果
     */
    private List<ChildOutcome> runResumed(List<RoutedIntent> intents, SchemeRoundPlanTracker tracker,
                                          boolean leafChoice, TrialProgress progress) {
        MaPauseScope scope = MaPauseScope.root(7L, "游戏研发团队", "router_then_sequence", 0, "",
                "做一局井字棋", "做一局井字棋", List.of(), null, "", "", tracker.planId(), 1);
        return runner.runFixedSequence(parent(), "做一局井字棋", "做一局井字棋", 7L, 51L, DEADLINE,
                progress, null, null, intents, AgentRuntimeConfig.parse("{}", AgentRunMode.ROUTER.name()),
                scope, List.of(), null, leafChoice, GateReworkPolicy.of(intents), spec(),
                null, true);
    }

    /**
     * 生成并启动本轮计划；{@code mainCorrection} 即方案开关在计划生成时锁定的生效值。
     *
     * @param intents        名单
     * @param progress       进度出口
     * @param mainCorrection 主及时纠错是否生效
     * @return 跟踪器
     */
    private SchemeRoundPlanTracker startTracker(List<RoutedIntent> intents, TrialProgress progress,
                                                boolean mainCorrection) {
        SchemeRoundPlanTracker tracker = SchemeRoundPlanTracker.start(7L, 0, "", "turn-" + System.nanoTime(),
                intents, SchemePlanRoster.gatesOf(intents), progress);
        assertNotNull(tracker);
        tracker.mainCorrection(mainCorrection);
        tracker.start();
        return tracker;
    }

    /**
     * 子成员桩：实现角色第一次可能「跑题」（由用例决定检查是否通过）。
     *
     * @param gatePass true 表示检查通过
     */
    private void stubChildren(boolean gatePass) {
        when(react.execute(any(), anyString(), anyLong(), anyLong(), any())).thenAnswer(inv -> {
            TrialPlan plan = inv.getArgument(0);
            if (plan.getAgentId() == 3L) {
                int visit = checkVisits.incrementAndGet();
                GateResultCapture capture = GateResultCaptureHolder.current();
                if (capture != null) {
                    if (!gatePass && visit == 1) {
                        capture.accept(new MaGateResult(MaGateResult.FAIL, List.of("没有平局判定"), "还缺一项"));
                        return turn("不通过：缺平局判定");
                    }
                    capture.accept(new MaGateResult(MaGateResult.PASS, List.of(), "规则都满足"));
                }
                return turn("验收通过");
            }
            if (plan.getAgentId() == 2L) {
                deliverVisits.incrementAndGet();
                MemberConclusionCapture conclusion = MemberConclusionCaptureHolder.current();
                if (conclusion != null) {
                    conclusion.accept(MemberConclusion.of("已写出可运行的井字棋页面"));
                }
            }
            return turn("HTML/CSS/JavaScript 单页");
        });
    }

    /**
     * 方案主判定桩：按「第几次判定」返回结构化 JSON，正文不参与解析。
     *
     * @param verdict 判定序号（从 1 开始）→ 模型原文
     */
    private void stubMain(java.util.function.IntFunction<String> verdict) {
        when(react.evaluate(any(), anyString(), anyString(), any(), any())).thenAnswer(inv -> {
            mainJudges.incrementAndGet();
            return verdict.apply(mainJudges.get());
        });
    }

    /** 方案来源：业务方案，判路由 / 汇总模型已解析，供主及时纠错复用。 */
    private static MaRunSpec spec() {
        return new MaRunSpec(7L, "game_team", "游戏研发团队", "ROUTER_THEN_SEQUENCE",
                AgentRuntimeConfig.parse("{}", AgentRunMode.ROUTER.name()), List.of(), null, MAIN_MODEL, false);
    }

    private static TrialPlan planFor(AgentDef agent) {
        TrialPlan plan = new TrialPlan();
        plan.setAgentId(agent.getId());
        plan.setAgentName(agent.getName());
        plan.setModelInstanceId(MAIN_MODEL);
        plan.setSystemPrompt("系统提示");
        plan.setLimits(new EffectiveLimits(60_000L, 8, 10_000L, 1, 20, 10_000L, 10, 3, 4000));
        return plan;
    }

    private static TrialTurn turn(String text) {
        TrialTurn turn = new TrialTurn();
        turn.setAssistantText(text);
        return turn;
    }

    private static AgentDef parent() {
        AgentDef parent = new AgentDef();
        parent.setId(1L);
        parent.setName("游戏研发团队");
        return parent;
    }

    private static List<RoutedIntent> roster() {
        return List.of(
                intent("game_ask_language", 1L, 10, "询问实现语言", "只负责询问用户想用哪种语言，不写代码"),
                intent("game_implement", 2L, 20, "游戏实现", "按确认的语言写代码，输出完整可运行程序"),
                intent("game_experience_check", 3L, 30, "游戏体验检查", "按验收标准检查实现，缺项只列清单"));
    }

    private static RoutedIntent intent(String key, long agentId, int order, String name, String description) {
        AgentRoute route = new AgentRoute();
        route.setId(agentId);
        route.setRouteKey(key);
        route.setSortOrder(order);
        AgentDef agent = new AgentDef();
        agent.setId(agentId);
        agent.setName(name);
        agent.setDescription(description);
        return new RoutedIntent(new Candidate(route, agent), "做一局井字棋", "判定", null);
    }

    /**
     * 只收集计划与「方案主短交接」推送的出口。
     */
    private static final class Capture implements TrialProgress {
        private final List<PlanView> plans = new ArrayList<>();
        /** 方案主短交接的推送正文 */
        private final List<String> mainRoutes = new ArrayList<>();
        /** 方案主短交接的参与者类型（只认 BEGIN 推来的那份） */
        private String mainKind;
        private boolean mainPending;

        @Override
        public void phase(String phase) {
        }

        @Override
        public void route(String summary) {
            if (mainPending) {
                mainRoutes.add(summary);
            }
        }

        @Override
        public void reasoning(String delta) {
        }

        @Override
        public void tool(String name, String arguments, String result, boolean success) {
        }

        @Override
        public void assistant(String delta) {
        }

        @Override
        public void beginParticipant(ParticipantView participant) {
            mainPending = participant != null
                    && ParticipantView.KIND_SCHEME_MAIN.equals(participant.kind());
            if (mainPending) {
                mainKind = participant.kind();
            }
        }

        @Override
        public void endParticipant(ParticipantView participant, String state, String note) {
            mainPending = false;
        }

        @Override
        public void plan(PlanView plan) {
            plans.add(plan);
        }
    }
}
