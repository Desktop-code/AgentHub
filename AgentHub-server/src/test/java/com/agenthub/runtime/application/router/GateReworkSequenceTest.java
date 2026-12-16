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
import com.agenthub.runtime.domain.model.MemberConclusionCapture;
import com.agenthub.runtime.domain.model.MaPauseMember;
import com.agenthub.runtime.domain.model.MaPauseSnapshot;
import com.agenthub.runtime.domain.model.MaPlanGate;
import com.agenthub.runtime.domain.model.MaPlanMember;
import com.agenthub.runtime.domain.model.PlanState;
import com.agenthub.runtime.domain.model.PlanView;
import com.agenthub.runtime.domain.model.StepState;
import com.agenthub.runtime.domain.model.StepView;
import com.agenthub.runtime.domain.model.TrialPlan;
import com.agenthub.runtime.domain.model.TrialTurn;
import com.agenthub.runtime.domain.service.ChoiceCaptureHolder;
import com.agenthub.runtime.domain.service.GateResultCaptureHolder;
import com.agenthub.runtime.domain.service.limit.LimitHitReasons;
import com.agenthub.runtime.domain.service.MemberConclusionCaptureHolder;
import com.agenthub.runtime.domain.service.TrialFailure;
import com.agenthub.runtime.domain.service.TrialProgress;
import com.agenthub.runtime.infra.agentscope.ReActTrialExecutor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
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
import static org.mockito.Mockito.when;

/**
 * 检查不通过后的交回 / 复检串行链。所属域：runtime 的测试（MA 专用）。
 *
 * <p>不连库、不打模型，用桩把「检查给出结构化结论」这一环接进真实串行执行器：
 * 第一次 FAIL 必须把同一份名单里的交付者再次带上场，只补缺口后回检查复检；
 * 通过才继续名单或收口；缺结论 / 需要问用户 / 回修到顶都走现有停等，不伪装通过。
 */
class GateReworkSequenceTest {

    private static final long DEADLINE = System.nanoTime() + 60_000_000_000L;

    private TrialBindingLoader loader;
    private ReActTrialExecutor react;
    private TrialMemoryCoordinator memory;
    private ChildRunner runner;
    private final AtomicInteger checkVisits = new AtomicInteger();
    private final AtomicInteger deliverVisits = new AtomicInteger();

    @BeforeEach
    void setUp() {
        loader = mock(TrialBindingLoader.class);
        react = mock(ReActTrialExecutor.class);
        memory = mock(TrialMemoryCoordinator.class);
        runner = new ChildRunner(loader, react, memory, mock(PlanTrialExecutor.class),
                new ChildPlanApprovalRegistry(),
                mock(org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor.class),
                mock(MaTargetRunner.class));
        when(memory.recallDurable(any(), anyString()))
                .thenReturn(new TrialMemoryCoordinator.Augmented("", List.of()));
        when(loader.loadReact(any(), any(), any())).thenAnswer(inv ->
                planFor(inv.getArgument(0)));
        when(loader.loadReact(any(), any(), any(), org.mockito.ArgumentMatchers.anyBoolean()))
                .thenAnswer(inv -> planFor(inv.getArgument(0)));
        ChoiceCaptureHolder.begin();
    }

    @AfterEach
    void tearDown() {
        ChoiceCaptureHolder.clear();
        MaRoundPlanScope.clear();
        MaRoundOutcomeJournal.clear();
        while (GateResultCaptureHolder.current() != null) {
            GateResultCaptureHolder.end();
        }
        while (MemberConclusionCaptureHolder.current() != null) {
            MemberConclusionCaptureHolder.end();
        }
    }

    /**
     * 第一次检查 FAIL：交付者第二次上场只补缺口，补完检查再次上场并 PASS。
     */
    @Test
    void failHandsBackToDelivererThenRechecks() {
        List<RoutedIntent> intents = roster();
        Capture progress = new Capture();
        SchemeRoundPlanTracker tracker = startTracker(intents, progress);
        MaRoundPlanScope.bind(tracker);
        stubAnswers((plan, visit) -> {
            GateResultCapture capture = GateResultCaptureHolder.current();
            assertNotNull(capture, "检查角色必须安装闸门结论工具");
            if (visit == 1) {
                capture.accept(new MaGateResult(MaGateResult.FAIL, List.of("没有平局判定"), "还缺一项"));
                return "不通过：缺平局判定";
            }
            capture.accept(new MaGateResult(MaGateResult.PASS, List.of(), "规则都满足"));
            return "复检通过";
        });

        List<ChildOutcome> outcomes = run(intents, tracker, true);

        assertEquals(5, outcomes.size(), "询问 → 实现 → 检查 → 补课 → 复检");
        assertEquals(2, checkVisits.get(), "检查必须再上场复检一次");
        assertEquals(2, deliverVisits.get(), "交付者第二次上场补课");
        assertTrue(outcomes.get(3).intent().routeLine().contains("交回游戏实现"),
                "交回的是已经上场的交付者：" + outcomes.get(3).intent().routeLine());
        assertTrue(outcomes.get(4).intent().routeLine().contains("复检"),
                "补完回同一位检查复检：" + outcomes.get(4).intent().routeLine());
        assertTrue(outcomes.get(3).turn().getAssistantText().contains("已补平局判定"));
        // 同一 planId，步骤仍是三行；没有第二张计划、没有第二次派发
        Set<String> planIds = new LinkedHashSet<>();
        progress.plans.forEach(view -> planIds.add(view.planId()));
        assertEquals(Set.of(tracker.planId()), planIds);
        assertEquals(3, tracker.plan().size());
        assertEquals(1, tracker.reworkCount("game_experience_check"));
    }

    /**
     * 检查一次通过：按名单继续，不产生补课，也不把「跑完」当验收。
     */
    @Test
    void passContinuesWithoutRework() {
        List<RoutedIntent> intents = roster();
        Capture progress = new Capture();
        SchemeRoundPlanTracker tracker = startTracker(intents, progress);
        MaRoundPlanScope.bind(tracker);
        stubAnswers((plan, visit) -> {
            GateResultCaptureHolder.current().accept(new MaGateResult(MaGateResult.PASS, List.of(), "规则都满足"));
            return "验收通过";
        });

        List<ChildOutcome> outcomes = run(intents, tracker, true);
        tracker.finish(outcomes);

        assertEquals(3, outcomes.size(), "通过后没有补课 / 复检");
        assertEquals("通过：规则都满足", outcomes.get(2).turn().getMemberConclusion(),
                "检查的展示结论由验收结果加原因生成");
        assertEquals(0, tracker.reworkCount("game_experience_check"));
        assertEquals("DONE", progress.plans.get(progress.plans.size() - 1).state().name());
    }

    /**
     * 检查没有调用结论工具，但正文第一行是「通过：原因」：必须结算为结论并继续，
     * 不能因为只认结构化字段就进入缺结论停等。
     */
    @Test
    void textualPassSettlesWithoutGateTool() {
        List<RoutedIntent> intents = roster();
        Capture progress = new Capture();
        SchemeRoundPlanTracker tracker = startTracker(intents, progress);
        MaRoundPlanScope.bind(tracker);
        stubAnswers((plan, visit) -> "通过：棋盘、落子、胜负判定都正常，可以收口。");

        List<ChildOutcome> outcomes = run(intents, tracker, true);
        tracker.finish(outcomes);

        assertEquals(3, outcomes.size(), "正文结论通过后没有补课 / 复检");
        assertEquals("通过：棋盘、落子、胜负判定都正常，可以收口。",
                outcomes.get(2).turn().getMemberConclusion(),
                "文本结论要写回检查的展示结论");
        assertEquals(0, tracker.reworkCount("game_experience_check"));
        assertEquals("DONE", progress.plans.get(progress.plans.size() - 1).state().name());
    }

    /**
     * 检查正文以「不通过：原因」起头、没有调工具：按不通过交回交付者修复，不能当缺结论停等。
     */
    @Test
    void textualFailHandsBackWithoutGateTool() {
        List<RoutedIntent> intents = roster();
        SchemeRoundPlanTracker tracker = startTracker(intents, new Capture());
        MaRoundPlanScope.bind(tracker);
        stubAnswers((plan, visit) -> visit == 1
                ? "不通过：没有平局判定。"
                : "通过：平局判定已补。");

        List<ChildOutcome> outcomes = run(intents, tracker, true);

        assertEquals(5, outcomes.size(), "询问 → 实现 → 检查 → 补课 → 复检");
        assertEquals(2, checkVisits.get(), "文本不通过后必须再复检一次");
        assertEquals(2, deliverVisits.get(), "交付者要被交回修复一次");
        assertEquals(1, tracker.reworkCount("game_experience_check"));
        assertTrue(outcomes.get(3).intent().routeLine().contains("交回游戏实现"),
                "交回的是已经上场的交付者：" + outcomes.get(3).intent().routeLine());
        assertEquals("不通过：没有平局判定。", outcomes.get(2).turn().getMemberConclusion());
        assertEquals("通过：平局判定已补。", outcomes.get(4).turn().getMemberConclusion());
    }

    /**
     * 缺结论停等后用户选「让检查重新检查」：续跑按新访次重建检查步，
     * 这次正文给出「通过：」时必须结算为结论，且路由行是新的「重新检查 · 检查」。
     */
    @Test
    void checkRetryStepSettlesTextualPassAsNewVisit() {
        List<RoutedIntent> intents = roster();
        SchemeRoundPlanTracker tracker = startTracker(intents, new Capture());
        MaRoundPlanScope.bind(tracker);
        MaPauseMember retry = new MaPauseMember();
        retry.setRouteKey("game_experience_check");
        retry.setStepKind(MaPauseMember.STEP_CHECK_RETRY);
        retry.setGateKey("game_experience_check");
        AtomicInteger seenUser = new AtomicInteger();
        when(react.execute(any(), anyString(), anyLong(), anyLong(), any())).thenAnswer(inv -> {
            TrialPlan plan = inv.getArgument(0);
            String modelUser = inv.getArgument(1);
            if (plan.getAgentId() == 3L) {
                checkVisits.incrementAndGet();
                if (modelUser != null && modelUser.contains("让检查重新检查")) {
                    seenUser.incrementAndGet();
                }
                // 不调闸门工具：只写正文结论
                return turn("通过：落子声音已接入，交互正常。");
            }
            return turn("已完成");
        });
        RoutedIntent retryIntent = new RoutedIntent(intents.get(2).candidate(), "做一局井字棋", "判定",
                GateReworkTexts.retryCheckLine("游戏体验检查"));

        List<ChildOutcome> outcomes = runner.runFixedSequence(parent(), "做一局井字棋", "做一局井字棋",
                7L, 51L, DEADLINE, new Capture(), null, null, List.of(retryIntent),
                AgentRuntimeConfig.parse("{}", AgentRunMode.ROUTER.name()),
                MaPauseScope.root(7L, "游戏研发团队", "router_then_sequence", 0, "",
                        "做一局井字棋", "做一局井字棋", List.of(), null, "", "", tracker.planId(), 1),
                List.of(), "让检查重新检查", true, GateReworkPolicy.of(intents), null,
                List.of(retry), true);

        assertEquals(1, outcomes.size());
        assertEquals("重新检查 · 游戏体验检查", outcomes.get(0).intent().routeLine(),
                "重检必须写新的机械路由行，前端才会另起一张卡");
        assertEquals("通过：落子声音已接入，交互正常。",
                outcomes.get(0).turn().getMemberConclusion());
        assertEquals(1, checkVisits.get(), "重检只跑一次");
        assertEquals(1, seenUser.get(), "重检输入必须带用户这次答复");
    }

    /**
     * 「让检查重新检查」后第二次仍没有「通过：/不通过：」：缺结论停等必须仍在，
     * 不能因为重检过就默认放行，也不能把这次重检标成模型调用失败。
     */
    @Test
    void checkRetryWithoutVerdictStillPauses() {
        List<RoutedIntent> intents = roster();
        SchemeRoundPlanTracker tracker = startTracker(intents, new Capture());
        MaRoundPlanScope.bind(tracker);
        when(react.execute(any(), anyString(), anyLong(), anyLong(), any())).thenAnswer(inv -> {
            TrialPlan plan = inv.getArgument(0);
            if (plan.getAgentId() == 3L) {
                checkVisits.incrementAndGet();
                return turn("还是看起来差不多");
            }
            return turn("已完成");
        });
        MaPauseMember retry = new MaPauseMember();
        retry.setRouteKey("game_experience_check");
        retry.setStepKind(MaPauseMember.STEP_CHECK_RETRY);
        retry.setGateKey("game_experience_check");
        RoutedIntent retryIntent = new RoutedIntent(intents.get(2).candidate(), "做一局井字棋", "判定",
                GateReworkTexts.retryCheckLine("游戏体验检查"));

        MaPauseSignal signal = assertThrows(MaPauseSignal.class, () -> runner.runFixedSequence(
                parent(), "做一局井字棋", "做一局井字棋", 7L, 52L, DEADLINE, new Capture(), null, null,
                List.of(retryIntent), AgentRuntimeConfig.parse("{}", AgentRunMode.ROUTER.name()),
                MaPauseScope.root(7L, "游戏研发团队", "router_then_sequence", 0, "",
                        "做一局井字棋", "做一局井字棋", List.of(), null, "", "", tracker.planId(), 1),
                List.of(), "让检查重新检查", true, GateReworkPolicy.of(intents), null,
                List.of(retry), true));

        assertEquals("game_experience_check", signal.state().pausedKey());
        assertTrue(signal.state().getChoice().find(GateReworkPolicy.OPTION_RETRY).isPresent(),
                "仍缺结论时应保留「让检查重新检查」");
        assertNull(signal.state().getPausedMember().getError(), "缺结论不是模型调用失败");
        assertFalse(signal.state().getPausedMember().isFailed(), "缺结论不是失败终态");
    }

    /**
     * 检查只开口、没有结构化结论：不能当成通过，必须停等补结果。
     */
    @Test
    void missingVerdictPausesInsteadOfPassing() {
        List<RoutedIntent> intents = roster();
        SchemeRoundPlanTracker tracker = startTracker(intents, new Capture());
        MaRoundPlanScope.bind(tracker);
        // 桩里什么都不写：模拟检查只输出正文、没有调用闸门工具
        when(react.execute(any(), anyString(), anyLong(), anyLong(), any())).thenAnswer(inv -> {
            TrialPlan plan = inv.getArgument(0);
            if (plan.getAgentId() == 3L) {
                checkVisits.incrementAndGet();
            }
            sealIfDeliverer(plan);
            return turn(plan.getAgentId() == 3L ? "看起来差不多" : "已完成");
        });

        MaPauseSignal signal = assertThrows(MaPauseSignal.class, () -> run(intents, tracker, true));
        MaPauseSnapshot state = signal.state();
        assertNotNull(state.getChoice(), "停等必须给用户可点选择");
        assertTrue(state.getGateReworks() == null || state.getGateReworks().isEmpty(),
                "缺结论不是打回，不能消耗回修次数");
        assertEquals(1, checkVisits.get(), "先把检查的结论补回来，不擅自再派回交付者");
        assertEquals("game_experience_check", state.pausedKey(), "缺结论停等必须停在检查本步");
        assertTrue(state.getRemaining().stream().noneMatch(m -> "game_experience_check".equals(m.getRouteKey())));
        // 缺结论不是模型调用失败：停等卡不能带失败说明，否则前端会把它当成真失败
        assertNull(state.getPausedMember().getError(), "缺结论不得标记为模型调用失败");
        assertFalse(state.getPausedMember().isFailed(), "缺结论不是失败终态");
    }

    /**
     * 名单含点评时：检查缺结论必须停在检查，不能先交给点评再在点评名下停等。
     */
    @Test
    void missingVerdictDoesNotAdvanceToReviewer() {
        List<RoutedIntent> intents = rosterWithReviewer();
        SchemeRoundPlanTracker tracker = startTracker(intents, new Capture());
        MaRoundPlanScope.bind(tracker);
        AtomicInteger reviewVisits = new AtomicInteger();
        when(react.execute(any(), anyString(), anyLong(), anyLong(), any())).thenAnswer(inv -> {
            TrialPlan plan = inv.getArgument(0);
            if (plan.getAgentId() == 3L) {
                checkVisits.incrementAndGet();
                return turn("走查结论记为通过");
            }
            if (plan.getAgentId() == 4L) {
                reviewVisits.incrementAndGet();
                return turn("点评正文");
            }
            if (plan.getAgentId() == 2L) {
                deliverVisits.incrementAndGet();
                sealIfDeliverer(plan);
            }
            return turn("已完成");
        });

        MaPauseSignal signal = assertThrows(MaPauseSignal.class, () -> run(intents, tracker, true));
        assertEquals("game_experience_check", signal.state().pausedKey(),
                "停等卡必须挂在检查名下，不能挂到点评");
        assertEquals(0, reviewVisits.get(), "缺结论时点评不得上场");
        assertTrue(signal.state().getChoice().find(GateReworkPolicy.OPTION_HOLD).isPresent());
    }

    /**
     * 缺结论重试到顶：停等选项不再只剩「重新检查」。
     */
    @Test
    void missingRetryCapChangesOptions() {
        List<RoutedIntent> intents = roster();
        SchemeRoundPlanTracker tracker = startTracker(intents, new Capture());
        MaRoundPlanScope.bind(tracker);
        tracker.restoreMissingVerdictCounts(java.util.Map.of(
                "game_experience_check", GateReworkPolicy.DEFAULT_MISSING_RETRIES));
        when(react.execute(any(), anyString(), anyLong(), anyLong(), any())).thenAnswer(inv -> {
            TrialPlan plan = inv.getArgument(0);
            if (plan.getAgentId() == 3L) {
                checkVisits.incrementAndGet();
                return turn("看起来差不多");
            }
            return turn("已完成");
        });

        MaPauseSignal signal = assertThrows(MaPauseSignal.class, () -> run(intents, tracker, true));
        assertTrue(signal.state().getChoice().find(GateReworkPolicy.OPTION_RETRY).isEmpty(),
                "到顶后不能再只靠重新检查空转");
        assertTrue(signal.state().getChoice().find(GateReworkPolicy.OPTION_HOLD).isPresent());
        assertEquals(GateReworkPolicy.DEFAULT_MISSING_RETRIES,
                signal.state().getGateMissingRetries().get("game_experience_check"));
    }

    /**
     * 回修到顶仍不通过：停等问用户，不换人、不无限循环。
     */
    @Test
    void exhaustedReworkPausesForUser() {
        List<RoutedIntent> intents = roster();
        SchemeRoundPlanTracker tracker = startTracker(intents, new Capture());
        MaRoundPlanScope.bind(tracker);
        stubAnswers((plan, visit) -> {
            GateResultCaptureHolder.current().accept(new MaGateResult(MaGateResult.FAIL,
                    List.of("仍然缺平局判定"), "还是不通过"));
            return "不通过";
        });

        MaPauseSignal signal = assertThrows(MaPauseSignal.class, () -> run(intents, tracker, true));
        assertEquals(2, tracker.reworkCount("game_experience_check"), "默认上限 2 次，到顶就停");
        assertEquals(2, signal.state().getGateReworks().get("game_experience_check"),
                "回修计数随停等快照落库，续跑不会被清零");
        assertNotNull(signal.state().getChoice());
        assertEquals(3, deliverVisits.get(), "原实现一次 + 两次补课；到顶仍不通过就直接停，不再派回");
    }

    /**
     * 闸门已打回到上限后恢复计数再跑：下一次 FAIL 必须停等问用户，不得再自动获得打回名额。
     */
    @Test
    void restoredReworkCapPausesInsteadOfAutoRework() {
        List<RoutedIntent> intents = roster();
        SchemeRoundPlanTracker tracker = startTracker(intents, new Capture());
        MaRoundPlanScope.bind(tracker);
        tracker.restoreReworkCounts(java.util.Map.of("game_experience_check", 2));
        stubAnswers((plan, visit) -> {
            GateResultCaptureHolder.current().accept(new MaGateResult(MaGateResult.FAIL,
                    List.of("仍然缺平局判定"), "还是不通过"));
            return "不通过";
        });

        MaPauseSignal signal = assertThrows(MaPauseSignal.class, () -> run(intents, tracker, true));
        assertEquals(2, tracker.reworkCount("game_experience_check"), "续跑恢复后不得再涨一轮");
        assertEquals(1, deliverVisits.get(), "到顶后不再自动派补课");
        assertEquals(2, signal.state().getGateReworks().get("game_experience_check"));
        assertFalse(signal.state().getPlanGates().isEmpty(), "门禁声明随停等快照落库");
        assertEquals("game_experience_check", signal.state().getPlanGates().get(0).gateKey());
    }

    /**
     * 补课中途停等：快照必须带 REWORK + unmet，剩余队列里要有 RECHECK，续跑才能只补缺口再复检。
     */
    @Test
    void pauseDuringReworkKeepsStepKindAndRecheck() {
        List<RoutedIntent> intents = roster();
        SchemeRoundPlanTracker tracker = startTracker(intents, new Capture());
        MaRoundPlanScope.bind(tracker);
        when(react.execute(any(), anyString(), anyLong(), anyLong(), any())).thenAnswer(inv -> {
            TrialPlan plan = inv.getArgument(0);
            if (plan.getAgentId() == 3L) {
                checkVisits.incrementAndGet();
                GateResultCaptureHolder.current().accept(new MaGateResult(MaGateResult.FAIL,
                        List.of("没有平局判定"), "还缺一项"));
                return turn("不通过：缺平局判定");
            }
            if (plan.getAgentId() == 2L) {
                int visit = deliverVisits.incrementAndGet();
                sealIfDeliverer(plan);
                if (visit == 2) {
                    // 第二次是补课：中途问用户，踩中「停等发生在补课过程中」
                    ChoiceCaptureHolder.current().accept(AgentChoice.of("补课前先确认配色？", List.of(
                            new AgentChoice.Option("dark", "深色"),
                            new AgentChoice.Option("light", "浅色"))));
                    return turn("补课前先确认配色");
                }
                return turn("已写入 tic-tac-toe.html");
            }
            return turn("HTML/CSS/JavaScript 单页");
        });

        MaPauseSignal signal = assertThrows(MaPauseSignal.class, () -> run(intents, tracker, true));
        MaPauseMember paused = signal.state().getPausedMember();
        assertEquals("REWORK", paused.getStepKind(), "停等成员必须是补课步，不能落成普通步");
        assertEquals("game_experience_check", paused.getGateKey());
        assertEquals(List.of("没有平局判定"), paused.getUnmet());
        assertTrue(signal.state().getRemaining().stream().anyMatch(m -> "RECHECK".equals(m.getStepKind())),
                "剩余队列必须保留复检步");
        assertFalse(signal.state().getPlanGates().isEmpty(), "门禁声明锁定进快照");
    }

    /**
     * 复检续跑：按快照重建 RECHECK，必须再上场，不能当成普通检查步丢掉上一轮正文。
     */
    @Test
    void resumeRecheckStepKeepsPreviousGateText() {
        List<RoutedIntent> intents = roster();
        SchemeRoundPlanTracker tracker = startTracker(intents, new Capture());
        MaRoundPlanScope.bind(tracker);
        MaPauseMember recheck = new MaPauseMember();
        recheck.setRouteKey("game_experience_check");
        recheck.setStepKind("RECHECK");
        recheck.setGateKey("game_experience_check");
        recheck.setDelivererKey("game_implement");
        recheck.setUnmet(List.of("没有平局判定"));
        recheck.setPreviousGateText("上一轮：缺平局判定");
        AtomicInteger seenPrev = new AtomicInteger();
        when(react.execute(any(), anyString(), anyLong(), anyLong(), any())).thenAnswer(inv -> {
            TrialPlan plan = inv.getArgument(0);
            String modelUser = inv.getArgument(1);
            if (plan.getAgentId() == 3L) {
                checkVisits.incrementAndGet();
                if (modelUser != null && modelUser.contains("上一轮：缺平局判定")) {
                    seenPrev.incrementAndGet();
                }
                GateResultCaptureHolder.current().accept(new MaGateResult(MaGateResult.PASS, List.of(), "规则都满足"));
                return turn("复检通过");
            }
            return turn("已完成");
        });

        List<ChildOutcome> outcomes = runner.runFixedSequence(parent(), "做一局井字棋", "做一局井字棋",
                7L, 51L, DEADLINE, new Capture(), null, null, List.of(intents.get(2)),
                AgentRuntimeConfig.parse("{}", AgentRunMode.ROUTER.name()),
                MaPauseScope.root(7L, "游戏研发团队", "router_then_sequence", 0, "",
                        "做一局井字棋", "做一局井字棋", List.of(), null, "", "", tracker.planId(), 1),
                List.of(), null, true, GateReworkPolicy.of(intents), null,
                List.of(recheck), true);

        assertEquals(1, outcomes.size());
        assertEquals(1, checkVisits.get(), "复检必须再上场");
        assertEquals(1, seenPrev.get(), "复检输入必须带上一轮检查正文");
    }

    /**
     * 检查要求问用户：停等并带上检查给的问题，不擅自打回。
     */
    @Test
    void needUserPausesWithQuestion() {
        List<RoutedIntent> intents = roster();
        SchemeRoundPlanTracker tracker = startTracker(intents, new Capture());
        MaRoundPlanScope.bind(tracker);
        stubAnswers((plan, visit) -> {
            GateResultCaptureHolder.current().accept(new MaGateResult(MaGateResult.NEED_USER, List.of(),
                    "「再来一局」是重开还是撤销？"));
            return "需要确认";
        });

        MaPauseSignal signal = assertThrows(MaPauseSignal.class, () -> run(intents, tracker, true));
        assertNotNull(signal.state().getChoice());
        assertTrue(signal.state().getChoice().question().contains("检查没有给出可执行的验收结论"),
                signal.state().getChoice().question());
        assertTrue(signal.state().getChoice().find(GateReworkPolicy.OPTION_RETRY).isPresent());
        assertEquals("game_experience_check", signal.state().pausedKey());
        assertEquals(0, tracker.reworkCount("game_experience_check"), "问用户不算打回");
    }

    /**
     * 检查给出需用户，并且自己带了问题和选项：用这套选项停在检查，不编造按钮、不交给下一位。
     */
    @Test
    void needUserWithChoiceStaysOnChecker() {
        List<RoutedIntent> intents = roster();
        SchemeRoundPlanTracker tracker = startTracker(intents, new Capture());
        MaRoundPlanScope.bind(tracker);
        when(react.execute(any(), anyString(), anyLong(), anyLong(), any())).thenAnswer(inv -> {
            TrialPlan plan = inv.getArgument(0);
            sealIfDeliverer(plan);
            if (plan.getAgentId() == 3L) {
                checkVisits.incrementAndGet();
                GateResultCaptureHolder.current().accept(new MaGateResult(MaGateResult.NEED_USER, List.of(),
                        "任务可能被理解错了"));
                ChoiceCaptureHolder.current().accept(AgentChoice.of("再来一局是重开还是撤销？", List.of(
                        new AgentChoice.Option("restart", "重开一局"),
                        new AgentChoice.Option("undo", "撤销上一步"))));
                return turn("需要你确认");
            }
            return turn("已完成");
        });

        MaPauseSignal signal = assertThrows(MaPauseSignal.class, () -> run(intents, tracker, true));
        assertEquals("game_experience_check", signal.state().pausedKey());
        assertTrue(signal.state().getChoice().question().contains("再来一局"));
        assertTrue(signal.state().getChoice().find("restart").isPresent());
        assertEquals(0, tracker.reworkCount("game_experience_check"));
    }

    /**
     * 实现没有交出结论字段：停在实现，不从正文补，也不先交给检查。
     */
    @Test
    void delivererMissingConclusionStaysPut() {
        List<RoutedIntent> intents = roster();
        SchemeRoundPlanTracker tracker = startTracker(intents, new Capture());
        MaRoundPlanScope.bind(tracker);
        when(react.execute(any(), anyString(), anyLong(), anyLong(), any())).thenAnswer(inv -> {
            TrialPlan plan = inv.getArgument(0);
            if (plan.getAgentId() == 2L) {
                deliverVisits.incrementAndGet();
                return turn("正文第一句是总结，但没有调用结论字段。\n\n后面是完整实现。");
            }
            if (plan.getAgentId() == 3L) {
                checkVisits.incrementAndGet();
            }
            return turn("先问语言");
        });

        MaPauseSignal signal = assertThrows(MaPauseSignal.class, () -> run(intents, tracker, true));
        assertEquals("game_implement", signal.state().pausedKey());
        assertEquals(0, checkVisits.get(), "缺结论不能先交给检查");
        assertTrue(signal.state().getChoice().question().contains("游戏实现没有给出结论"),
                signal.state().getChoice().question());
        assertTrue(signal.state().getChoice().find(MemberConclusionTexts.OPTION_REFILL).isPresent());
        assertTrue(signal.state().getChoice().find(GateReworkPolicy.OPTION_HOLD).isPresent());
        assertFalse(signal.state().getChoice().question().contains("检查没有给出"));
    }

    /**
     * 点评在检查之后、没有结论字段：停在点评本人补一句，不当成闸门打回，也不许先收口。
     */
    @Test
    void reviewerMissingConclusionPausesInsteadOfClosing() {
        List<RoutedIntent> intents = rosterWithReviewer();
        SchemeRoundPlanTracker tracker = startTracker(intents, new Capture());
        MaRoundPlanScope.bind(tracker);
        AtomicInteger reviewVisits = new AtomicInteger();
        when(react.execute(any(), anyString(), anyLong(), anyLong(), any())).thenAnswer(inv -> {
            TrialPlan plan = inv.getArgument(0);
            if (plan.getAgentId() == 3L) {
                checkVisits.incrementAndGet();
                GateResultCaptureHolder.current().accept(new MaGateResult(MaGateResult.PASS, List.of(), "规则都满足"));
                return turn("验收通过");
            }
            if (plan.getAgentId() == 4L) {
                reviewVisits.incrementAndGet();
                assertNotNull(MemberConclusionCaptureHolder.current(), "点评也要装同一个结论工具");
                // 只写正文、不调结论工具：正文里的总评不能顶替字段
                return turn("## 总评\n\n整体手感顺，但 AI 棋力偏弱。");
            }
            if (plan.getAgentId() == 2L) {
                deliverVisits.incrementAndGet();
                sealIfDeliverer(plan);
                return turn("已写出可运行的井字棋页面");
            }
            return turn("HTML/CSS/JavaScript 单页");
        });

        MaPauseSignal signal = assertThrows(MaPauseSignal.class, () -> run(intents, tracker, true));

        assertEquals(1, reviewVisits.get(), "点评必须上场一次");
        assertEquals("play_review", signal.state().pausedKey(), "缺结论停在点评本人，不能先收口");
        assertTrue(signal.state().getChoice().question().contains("游戏点评没有给出结论"),
                signal.state().getChoice().question());
        assertTrue(signal.state().getChoice().find(MemberConclusionTexts.OPTION_REFILL).isPresent());
        assertEquals(0, tracker.reworkCount("game_experience_check"), "缺结论不是打回，检查不重新上场");
        assertEquals(1, checkVisits.get(), "检查只跑一次");
        assertTrue(signal.state().getGateReworks() == null || signal.state().getGateReworks().isEmpty(),
                "点评缺结论不产生回修计数");
    }

    /**
     * 点评交出结论：写回它自己的回合，收口汇总能按名单顺序读到；不触发任何回修。
     */
    @Test
    void reviewerConclusionIsCapturedForClosing() {
        List<RoutedIntent> intents = rosterWithReviewer();
        SchemeRoundPlanTracker tracker = startTracker(intents, new Capture());
        MaRoundPlanScope.bind(tracker);
        when(react.execute(any(), anyString(), anyLong(), anyLong(), any())).thenAnswer(inv -> {
            TrialPlan plan = inv.getArgument(0);
            if (plan.getAgentId() == 3L) {
                checkVisits.incrementAndGet();
                GateResultCaptureHolder.current().accept(new MaGateResult(MaGateResult.PASS, List.of(), "规则都满足"));
                return turn("验收通过");
            }
            if (plan.getAgentId() == 4L) {
                MemberConclusionCaptureHolder.current().accept(MemberConclusion.of("整体手感顺，只是 AI 棋力偏弱"));
                return turn("## 总评\n\n整体手感顺，但 AI 棋力偏弱。");
            }
            if (plan.getAgentId() == 2L) {
                sealIfDeliverer(plan);
                return turn("已写出可运行的井字棋页面");
            }
            return turn("HTML/CSS/JavaScript 单页");
        });

        List<ChildOutcome> outcomes = run(intents, tracker, true);
        tracker.finish(outcomes);

        assertEquals(4, outcomes.size(), "询问 → 实现 → 检查 → 点评，没有补课 / 复检");
        assertEquals("整体手感顺，只是 AI 棋力偏弱", outcomes.get(3).turn().getMemberConclusion());
        assertEquals("DONE", tracker.plan().cursor().state());
        assertEquals(0, tracker.reworkCount("game_experience_check"));
        // 汇总只读结构化字段：点评这一句排在检查之后
        List<RoundPlanClosing.MemberInput> inputs = RoundPlanClosing.fromIntents(intents, outcomes);
        String text = RoundPlanClosing.textOf(inputs);
        assertTrue(text.indexOf("游戏体验检查：通过：规则都满足") < text.indexOf("游戏点评：整体手感顺"),
                text);
        assertFalse(text.contains("## 总评"), "正文不抄进汇总");
    }

    /**
     * 补课撞限：不打穿整条串行，也不再复检。
     *
     * <p>降级为该补课步的可见失败段并停止本链：前面询问 / 实现 / 检查已经跑完的结果必须留在
     * outcomes 和旁路里（续跑入口靠它补落库），本轮由入口写失败收口，
     * 而不是整轮被当成「无产出」、库里一行都没有。
     */
    @Test
    void reworkLimitDowngradesAndStopsSequence() {
        List<RoutedIntent> intents = roster();
        Capture progress = new Capture();
        SchemeRoundPlanTracker tracker = startTracker(intents, progress);
        MaRoundPlanScope.bind(tracker);
        when(react.execute(any(), anyString(), anyLong(), anyLong(), any())).thenAnswer(inv -> {
            TrialPlan plan = inv.getArgument(0);
            if (plan.getAgentId() == 3L) {
                checkVisits.incrementAndGet();
                GateResultCaptureHolder.current().accept(new MaGateResult(MaGateResult.FAIL,
                        List.of("没有平局判定"), "还缺一项"));
                return turn("不通过：缺平局判定");
            }
            if (plan.getAgentId() == 2L) {
                int visit = deliverVisits.incrementAndGet();
                if (visit >= 2) {
                    // 补课撞 ReAct 轮次上限：子执行器抛限，由 ChildRunner 压成失败结果
                    throw new TrialFailure("撞限：max_rounds（超过 8 轮）");
                }
                sealIfDeliverer(plan);
                return turn("已写出可运行的井字棋页面");
            }
            return turn("HTML/CSS/JavaScript 单页");
        });
        // 续跑入口会开这条旁路；这里手动开，验证「已跑完的成员」确实被抄下来
        MaRoundOutcomeJournal.begin(MaNestedContext.depth());

        List<ChildOutcome> outcomes = run(intents, tracker, true);

        assertEquals(4, outcomes.size(), "询问 → 实现 → 检查 → 补课失败，后面不再复检");
        assertEquals(1, checkVisits.get(), "补课失败后不得再复检，否则空产出会被判成通过");
        ChildOutcome rework = outcomes.get(3);
        assertNull(rework.turn(), "补课撞限没有成文结论");
        assertTrue(rework.error() != null && rework.error().contains("max_rounds"),
                "失败摘要要能看出撞的是哪条限：" + rework.error());
        assertEquals(4, MaRoundOutcomeJournal.drain().size(),
                "已跑完的成员（含失败的补课步）都要抄下来，失败轮才写得出后半段");
        assertTrue(MaRoundOutcomeJournal.stopReason().contains("修复未完成"),
                "必须记下提前终止原因，入口据此写失败收口：" + MaRoundOutcomeJournal.stopReason());
    }

    /**
     * 第一位成员就撞时限：串行立即停，不再交给下一位；已开的卡必须收口并带真实原因。
     */
    @Test
    void timeoutClosesCardAndStopsSequence() {
        List<RoutedIntent> intents = roster();
        Capture progress = new Capture();
        SchemeRoundPlanTracker tracker = startTracker(intents, progress);
        MaRoundPlanScope.bind(tracker);
        when(react.execute(any(), anyString(), anyLong(), anyLong(), any())).thenAnswer(inv -> {
            throw new TrialFailure("模型流式响应超时", LimitHitReasons.TIMEOUT);
        });

        TrialFailure failure = assertThrows(TrialFailure.class, () -> runner.runFixedSequence(
                parent(), "做一局井字棋", "做一局井字棋", 7L, 53L, DEADLINE, progress, null, null, intents,
                AgentRuntimeConfig.parse("{}", AgentRunMode.ROUTER.name()),
                MaPauseScope.root(7L, "游戏研发团队", "router_then_sequence", 0, "",
                        "做一局井字棋", "做一局井字棋", List.of(), null, "", "", tracker.planId(), 1),
                List.of(), null, true, GateReworkPolicy.of(intents)));

        assertEquals("模型流式响应超时", failure.getMessage(), "真实原因不能换成通用失败文案");
        assertEquals(1, progress.begins.size(), "只上场第一位");
        assertEquals(1, progress.ends.size(), "开过的卡必须收口，不能留空白上场卡");
        assertEquals(TrialProgress.PARTICIPANT_FAILED, progress.ends.get(0)[1],
                "流式超时是有原因的失败，不是用户中断");
        assertEquals("模型流式响应超时", progress.ends.get(0)[2], "卡片要写明撞的是哪条限");
        assertEquals(StepState.FAILED, progress.steps.get(progress.steps.size() - 1).state(),
                "被打断那一步的 STEP 必须收成 FAILED，不能留 RUNNING");
        assertEquals(PlanState.FAILED, progress.plans.get(progress.plans.size() - 1).state(),
                "计划卡也要收成 FAILED，与成员卡同源");
    }

    /**
     * 补课撞流式超时：不再复检、不按「已完成」往下交，整轮由入口按失败收口。
     */
    @Test
    void timeoutDuringReworkStopsInsteadOfRechecking() {
        List<RoutedIntent> intents = roster();
        SchemeRoundPlanTracker tracker = startTracker(intents, new Capture());
        MaRoundPlanScope.bind(tracker);
        when(react.execute(any(), anyString(), anyLong(), anyLong(), any())).thenAnswer(inv -> {
            TrialPlan plan = inv.getArgument(0);
            if (plan.getAgentId() == 3L) {
                checkVisits.incrementAndGet();
                GateResultCaptureHolder.current().accept(new MaGateResult(MaGateResult.FAIL,
                        List.of("没有平局判定"), "还缺一项"));
                return turn("不通过：缺平局判定");
            }
            if (plan.getAgentId() == 2L) {
                int visit = deliverVisits.incrementAndGet();
                if (visit >= 2) {
                    throw new TrialFailure("模型流式响应超时", LimitHitReasons.TIMEOUT);
                }
                sealIfDeliverer(plan);
                return turn("已写出可运行的井字棋页面");
            }
            return turn("HTML/CSS/JavaScript 单页");
        });

        TrialFailure failure = assertThrows(TrialFailure.class, () -> run(intents, tracker, true));

        assertEquals("模型流式响应超时", failure.getMessage());
        assertEquals(2, deliverVisits.get(), "交付者补课一次");
        assertEquals(1, checkVisits.get(), "补课撞限后不得再复检，否则会把没写完的终答当通过");
        assertEquals(1, tracker.reworkCount("game_experience_check"), "只打回一次");
    }

    /**
     * 检查不通过后按计划交回它依赖的那位成员，再复检。
     *
     * <p>计划里检查前面已经排了成员时，回修交回的就是这位，不另插一步，
     * 也不绕回更早的交付者。
     */
    @Test
    void reworkReturnsToPlannedDeliverer() {
        List<RoutedIntent> roster = List.of(
                intent("game_implement", 2L, 20, "游戏实现", "按确认的语言写代码，输出完整可运行程序"),
                intent("play_review", 4L, 40, "游戏点评", "先看成品再给出说明"),
                intent("game_experience_check", 3L, 30, "游戏体验检查", "按验收标准检查实现，缺项只列清单"));
        List<MaPlanMember> members = List.of(
                new MaPlanMember("game_implement", "游戏实现", MaPlanMember.ROLE_WORK, "实现", List.of(), false),
                new MaPlanMember("play_review", "游戏点评", MaPlanMember.ROLE_WORK, "看一遍再说明",
                        List.of("game_implement"), false),
                new MaPlanMember("game_experience_check", "游戏体验检查", MaPlanMember.ROLE_GATE, "验收",
                        List.of("play_review"), true));
        List<MaPlanGate> gates = List.of(new MaPlanGate("game_experience_check", "play_review",
                SchemePlanRoster.DEFAULT_GATE_REWORK_ROUNDS, MaPlanGate.ON_EXHAUST_STOP));
        SchemeRoundPlanTracker tracker = SchemeRoundPlanTracker.startPlanned(7L, 0, "",
                "turn-rework", members, gates, new Capture());
        assertNotNull(tracker);
        tracker.start();
        MaRoundPlanScope.bind(tracker);

        when(react.execute(any(), anyString(), anyLong(), anyLong(), any())).thenAnswer(inv -> {
            TrialPlan plan = inv.getArgument(0);
            if (plan.getAgentId() == 3L) {
                int visit = checkVisits.incrementAndGet();
                GateResultCaptureHolder.current().accept(visit == 1
                        ? new MaGateResult(MaGateResult.FAIL, List.of("没有平局判定"), "还缺一项")
                        : new MaGateResult(MaGateResult.PASS, List.of(), "规则都满足"));
                return turn(visit == 1 ? "不通过：缺平局判定" : "复检通过");
            }
            if (plan.getAgentId() == 4L) {
                MemberConclusionCapture capture = MemberConclusionCaptureHolder.current();
                if (capture != null) {
                    capture.accept(MemberConclusion.of("已看过这一版"));
                }
                return turn("已看过这一版");
            }
            sealIfDeliverer(plan);
            return turn("已写出可运行的井字棋页面");
        });

        List<ChildOutcome> outcomes = runFixed(roster, tracker, GateReworkPolicy.ofLocked(gates, roster));

        assertEquals(5, outcomes.size(), "实现、点评、检查、交回点评、复检");
        assertTrue(outcomes.get(3).intent().routeLine().contains("交回游戏点评"),
                outcomes.get(3).intent().routeLine());
        assertTrue(outcomes.get(4).intent().routeLine().contains("复检"),
                outcomes.get(4).intent().routeLine());
        for (ChildOutcome outcome : outcomes) {
            String line = outcome.intent() == null ? "" : outcome.intent().routeLine();
            assertTrue(line == null || !line.contains("修复写入文件"), line);
        }
    }

    /**
     * 执行一次带闸门回修的串行链。
     *
     * @param intents 本次要跑的名单
     * @param tracker 计划跟踪器
     * @param policy  闸门策略
     * @return 各步结果
     */
    private List<ChildOutcome> runFixed(List<RoutedIntent> intents, SchemeRoundPlanTracker tracker,
                                        GateReworkPolicy policy) {
        MaPauseScope scope = MaPauseScope.root(7L, "游戏研发团队", "router_then_sequence", 0, "",
                "做一局井字棋", "做一局井字棋", List.of(), null, "", "", tracker.planId(), 1);
        return runner.runFixedSequence(parent(), "做一局井字棋", "做一局井字棋", 7L, 51L, DEADLINE,
                new Capture(), null, null, intents, AgentRuntimeConfig.parse("{}", AgentRunMode.ROUTER.name()),
                scope, List.of(), null, true, policy);
    }

    /**
     * 执行一次串行链，传入允许停等的 scope。
     *
     * @param intents   名单
     * @param tracker   计划跟踪器
     * @param leafChoice 是否允许成员询问 / 停等
     * @return 各步结果
     */
    private List<ChildOutcome> run(List<RoutedIntent> intents, SchemeRoundPlanTracker tracker, boolean leafChoice) {
        MaPauseScope scope = MaPauseScope.root(7L, "游戏研发团队", "router_then_sequence", 0, "",
                "做一局井字棋", "做一局井字棋", List.of(), null, "", "", tracker.planId(), 1);
        return runner.runFixedSequence(parent(), "做一局井字棋", "做一局井字棋", 7L, 51L, DEADLINE,
                new Capture(), null, null, intents, AgentRuntimeConfig.parse("{}", AgentRunMode.ROUTER.name()),
                scope, List.of(), null, leafChoice, GateReworkPolicy.of(intents));
    }

    private SchemeRoundPlanTracker startTracker(List<RoutedIntent> intents, TrialProgress progress) {
        SchemeRoundPlanTracker tracker = SchemeRoundPlanTracker.start(7L, 0, "", "turn-" + System.nanoTime(),
                intents, SchemePlanRoster.gatesOf(intents), progress);
        assertNotNull(tracker);
        tracker.start();
        return tracker;
    }

    /**
     * 按「是不是闸门」决定返回什么：闸门访问计数 + 结构化结论由用例自己写。
     *
     * @param answer 闸门回答（plan, 第几次上场）
     */
    private void stubAnswers(GateAnswer answer) {
        when(react.execute(any(), anyString(), anyLong(), anyLong(), any())).thenAnswer(inv -> {
            TrialPlan plan = inv.getArgument(0);
            if (plan.getAgentId() == 3L) {
                int visit = checkVisits.incrementAndGet();
                return turn(answer.reply(plan, visit));
            }
            if (plan.getAgentId() == 2L) {
                deliverVisits.incrementAndGet();
                sealIfDeliverer(plan);
                return turn("已补平局判定");
            }
            return turn("HTML/CSS/JavaScript 单页");
        });
    }

    /** 闸门回答回调。 */
    @FunctionalInterface
    private interface GateAnswer {
        /**
         * @param plan  本轮装配结果
         * @param visit 第几次上场（从 1 开始）
         * @return 检查正文
         */
        String reply(TrialPlan plan, int visit);
    }

    private static TrialPlan planFor(AgentDef agent) {
        TrialPlan plan = new TrialPlan();
        plan.setAgentId(agent.getId());
        plan.setAgentName(agent.getName());
        plan.setModelInstanceId(9L);
        plan.setSystemPrompt("系统提示");
        plan.setLimits(new EffectiveLimits(60_000L, 8, 10_000L, 1, 20, 10_000L, 10, 3, 4000));
        return plan;
    }

    /**
     * 实现成员的桩补上结论字段。没补的用例是在测「缺结论停等」。
     *
     * @param plan 本轮装配；不是实现角色时不动
     */
    private static void sealIfDeliverer(TrialPlan plan) {
        if (plan == null || plan.getAgentId() == null || plan.getAgentId() != 2L) {
            return;
        }
        MemberConclusionCapture capture = MemberConclusionCaptureHolder.current();
        if (capture != null) {
            capture.accept(MemberConclusion.of("已写出可运行的井字棋页面"));
        }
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

    /**
     * 检查后面再挂一位点评：简介含「走查」也不能被当成强制闸门。
     */
    private static List<RoutedIntent> rosterWithReviewer() {
        return List.of(
                intent("game_ask_language", 1L, 10, "询问实现语言", "只负责询问用户想用哪种语言，不写代码"),
                intent("game_implement", 2L, 20, "游戏实现", "按确认的语言写代码，输出完整可运行程序"),
                intent("game_experience_check", 3L, 30, "游戏体验检查", "按验收标准检查实现，缺项只列清单"),
                intent("play_review", 4L, 40, "游戏点评", "先走查成品体验，再给出点评；有缺口只列清单"));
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
     * 只收集计划与步骤的进度出口。
     */
    private static final class Capture implements TrialProgress {
        private final List<PlanView> plans = new ArrayList<>();
        /** 步骤帧：按推送顺序记下，用于断言失败步骤不再停在 RUNNING */
        private final List<StepView> steps = new ArrayList<>();
        /** 上场卡：按 begin 顺序记下参与者 */
        private final List<com.agenthub.runtime.domain.model.ParticipantView> begins = new ArrayList<>();
        /** 收口帧：{participantId, state, note} */
        private final List<String[]> ends = new ArrayList<>();

        @Override
        public void beginParticipant(com.agenthub.runtime.domain.model.ParticipantView participant) {
            begins.add(participant);
        }

        @Override
        public void endParticipant(com.agenthub.runtime.domain.model.ParticipantView participant,
                                   String state, String note) {
            ends.add(new String[]{participant.id(), state, note});
        }

        @Override
        public void phase(String phase) {
        }

        @Override
        public void route(String summary) {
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
        public void plan(PlanView plan) {
            plans.add(plan);
        }

        @Override
        public void step(StepView step) {
            steps.add(step);
        }
    }
}
