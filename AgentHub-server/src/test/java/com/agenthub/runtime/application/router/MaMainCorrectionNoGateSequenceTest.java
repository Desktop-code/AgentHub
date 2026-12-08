package com.agenthub.runtime.application.router;

import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.agent.domain.model.AgentRoute;
import com.agenthub.agent.domain.model.AgentRunMode;
import com.agenthub.agent.domain.model.AgentRuntimeConfig;
import com.agenthub.runtime.application.ChildPlanApprovalRegistry;
import com.agenthub.runtime.application.PlanTrialExecutor;
import com.agenthub.runtime.application.TrialBindingLoader;
import com.agenthub.runtime.application.TrialMemoryCoordinator;
import com.agenthub.runtime.domain.model.EffectiveLimits;
import com.agenthub.runtime.domain.model.MaMainNote;
import com.agenthub.runtime.domain.model.MaPauseSnapshot;
import com.agenthub.runtime.domain.model.MaRunSpec;
import com.agenthub.runtime.domain.model.MemberConclusion;
import com.agenthub.runtime.domain.model.MemberConclusionCapture;
import com.agenthub.runtime.domain.model.PlanView;
import com.agenthub.runtime.domain.model.TrialPlan;
import com.agenthub.runtime.domain.model.TrialTurn;
import com.agenthub.runtime.domain.service.ChoiceCaptureHolder;
import com.agenthub.runtime.domain.service.MemberConclusionCaptureHolder;
import com.agenthub.runtime.domain.service.TrialProgress;
import com.agenthub.runtime.infra.agentscope.ReActTrialExecutor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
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
 * 方案没有检查 / 验收闸门时的主及时纠错。所属域：runtime 的测试（MA 专用）。
 *
 * <p>锁一条产品口径：主及时纠错是独立的方案级开关，不是验收闸门。名单里没有检查 /
 * 验收 / 评审 / 测试角色时，只要「本轮计划」和「主及时纠错」都打开，成员交卷后方案主
 * 仍要判断是否严重偏离；没有偏离按计划继续，严重偏离交回刚交卷的同一成员，到顶停等问用户。
 *
 * <p>同时守住反向边界：没有闸门时不能凭空补检查、不能跑闸门打回；开关关闭时不调判定模型；
 * 闸门回修计数与主纠错计数互不吞并。
 *
 * <p>不连库、不打模型：方案主判定走 {@link ReActTrialExecutor#evaluate} 桩，成员走
 * {@link ReActTrialExecutor#execute} 桩。
 */
class MaMainCorrectionNoGateSequenceTest {

    private static final long DEADLINE = System.nanoTime() + 60_000_000_000L;
    /** 方案主判定模型实例 id：与 spec 的 judge 槽一致 */
    private static final long MAIN_MODEL = 9L;

    private ReActTrialExecutor react;
    private AnswerAggregator answers;
    private ChildRunner runner;
    private final AtomicInteger deliverVisits = new AtomicInteger();
    private final AtomicInteger mainJudges = new AtomicInteger();

    @BeforeEach
    void setUp() {
        TrialBindingLoader loader = mock(TrialBindingLoader.class);
        react = mock(ReActTrialExecutor.class);
        TrialMemoryCoordinator memory = mock(TrialMemoryCoordinator.class);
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
        while (MemberConclusionCaptureHolder.current() != null) {
            MemberConclusionCaptureHolder.end();
        }
    }

    /**
     * 无闸门 + 本轮计划打开 + 主纠错打开、判定无偏离：主纠错真的执行，按原计划继续。
     */
    @Test
    void noGateAlignedRunsJudgeAndKeepsPlan() {
        List<RoutedIntent> intents = roster();
        Capture progress = new Capture();
        SchemeRoundPlanTracker tracker = startTracker(intents, progress, true);
        MaRoundPlanScope.bind(tracker);
        stubChildren();
        stubMain(verdict -> "{\"verdict\":\"NO_DEVIATION\",\"reason\":\"\"}");

        List<ChildOutcome> outcomes = run(intents, tracker, true, progress);

        assertEquals(3, outcomes.size(), "询问 → 实现 → 说明：没有偏离就不改名单");
        assertEquals(1, mainJudges.get(), "没有闸门也要真正做一次主纠错判断");
        MaMainNote note = outcomes.get(1).mainNote();
        assertNotNull(note, "实现交卷后应有一条方案主短交接");
        assertEquals("无严重偏离，交给上线说明", note.line());
        // 没有闸门就不该凭空补检查：计划仍只有原先的三人
        assertEquals(3, tracker.plan().size());
        assertTrue(tracker.reworkCounts().isEmpty(), "无闸门不得产生闸门回修计数");
    }

    /**
     * 无闸门 + 严重偏离：交回刚刚交卷的同一成员，不换人、不补检查。
     */
    @Test
    void noGateDeviationHandsBackToSameMember() {
        List<RoutedIntent> intents = roster();
        Capture progress = new Capture();
        SchemeRoundPlanTracker tracker = startTracker(intents, progress, true);
        MaRoundPlanScope.bind(tracker);
        stubChildren();
        stubMain(verdict -> verdict == 1
                ? "{\"verdict\":\"SEVERE_DEVIATION\",\"reason\":\"做成了另一款游戏\"}"
                : "{\"verdict\":\"NO_DEVIATION\",\"reason\":\"\"}");

        List<ChildOutcome> outcomes = run(intents, tracker, true, progress);

        assertEquals(4, outcomes.size(), "询问 → 实现 → 交回补偏离 → 说明");
        assertEquals(2, deliverVisits.get(), "交回的是刚交卷的实现者本人");
        assertTrue(outcomes.get(2).intent().routeLine().contains("交回游戏实现"));
        assertEquals(1, tracker.mainCorrectionCount("game_implement"), "主纠错次数单独计一次");
        assertTrue(tracker.reworkCounts().isEmpty(), "主纠错不占闸门回修次数");
        assertEquals(3, tracker.plan().size(), "交回仍是原计划三步，不补检查角色");
    }

    /**
     * 无闸门 + 连续偏离到上限：停等问用户，计数与开关锁进快照，不得直接交给下一位。
     */
    @Test
    void noGateExhaustedPausesWithLockedCounters() {
        List<RoutedIntent> intents = roster();
        SchemeRoundPlanTracker tracker = startTracker(intents, new Capture(), true);
        MaRoundPlanScope.bind(tracker);
        stubChildren();
        stubMain(verdict -> "{\"verdict\":\"SEVERE_DEVIATION\",\"reason\":\"仍然不是井字棋\"}");

        MaPauseSignal signal = assertThrows(MaPauseSignal.class,
                () -> run(intents, tracker, true, new Capture()));
        MaPauseSnapshot state = signal.state();

        assertEquals(2, tracker.mainCorrectionCount("game_implement"), "默认上限 2 次，到顶就停");
        assertEquals(2, state.getMainReworks().get("game_implement"),
                "没有闸门也要把主纠错次数写进停等快照");
        assertTrue(state.isMaMainCorrection(), "没有闸门也要锁定本轮开关");
        assertNotNull(state.getChoice(), "到顶必须给用户可点选择");
        assertTrue(state.getChoice().question().contains("主纠错"));
        assertEquals(3, deliverVisits.get(), "原实现一次 + 两次补偏离；到顶不再派回");
        assertNotNull(state.getMaPlanId(), "主纠错停等仍沿用同一张计划卡");
    }

    /**
     * 无闸门但开关关闭：交卷后不做主纠错判断，也不多出检查打回。
     */
    @Test
    void noGateSwitchOffNeverJudges() {
        List<RoutedIntent> intents = roster();
        SchemeRoundPlanTracker tracker = startTracker(intents, new Capture(), false);
        MaRoundPlanScope.bind(tracker);
        stubChildren();

        List<ChildOutcome> outcomes = run(intents, tracker, true, new Capture());

        assertEquals(3, outcomes.size(), "关闭时名单与改前一致");
        assertEquals(0, mainJudges.get(), "关闭时不调方案主判定模型");
        verify(react, never()).evaluate(any(), anyString(), anyString(), any(), any());
        assertNull(outcomes.get(1).mainNote(), "关闭时没有主纠错短交接");
        assertTrue(tracker.reworkCounts().isEmpty(), "无闸门没有检查打回");
    }

    /**
     * 无闸门、成员没跑完：不应把失败步误当交卷去判偏离。
     */
    @Test
    void noGateFailedMemberSkipsJudge() {
        List<RoutedIntent> intents = roster();
        SchemeRoundPlanTracker tracker = startTracker(intents, new Capture(), true);
        MaRoundPlanScope.bind(tracker);
        when(react.execute(any(), anyString(), anyLong(), anyLong(), any())).thenAnswer(inv -> {
            TrialPlan plan = inv.getArgument(0);
            if (plan.getAgentId() == 2L) {
                deliverVisits.incrementAndGet();
                return null;
            }
            // 说明者照样要交结论：这条用例只让实现者失败，别让说明在缺结论处先停下
            sealConclusion();
            return turn("已完成");
        });
        stubMain(verdict -> "{\"verdict\":\"SEVERE_DEVIATION\",\"reason\":\"跑题\"}");

        List<ChildOutcome> outcomes = run(intents, tracker, true, new Capture());

        assertEquals(3, outcomes.size());
        assertEquals(0, mainJudges.get(), "没有成文交卷就不判断");
    }

    /**
     * 无闸门、且调用方根本没传闸门策略：主纠错仍要执行，停等快照仍要写回主纠错次数。
     *
     * <p>这条把「有没有闸门」和「开没开主及时纠错」真正拆开：主纠错的创建与触发不依赖
     * {@code gatePolicy} 对象本身，只依赖本轮计划锁定、开关与停等边界。
     */
    @Test
    void absentGatePolicyStillRunsMainCorrection() {
        List<RoutedIntent> intents = roster();
        SchemeRoundPlanTracker tracker = startTracker(intents, new Capture(), true);
        MaRoundPlanScope.bind(tracker);
        stubChildren();
        stubMain(verdict -> "{\"verdict\":\"SEVERE_DEVIATION\",\"reason\":\"仍然不是井字棋\"}");

        MaPauseSignal signal = assertThrows(MaPauseSignal.class,
                () -> runWithPolicy(intents, tracker, true, new Capture(), null));
        MaPauseSnapshot state = signal.state();

        assertEquals(2, tracker.mainCorrectionCount("game_implement"), "没有闸门策略也要交回并计数");
        assertEquals(2, state.getMainReworks().get("game_implement"), "快照仍写回 main_reworks_json");
        assertTrue(state.isMaMainCorrection());
        assertNotNull(state.getMaPlanId(), "没有闸门也要沿用同一张计划卡");
    }

    /**
     * 执行一次串行链：允许停等，带方案来源；闸门策略按真实名单生成（无闸门时为空声明）。
     *
     * @param intents 名单
     * @param tracker 计划跟踪器
     * @param leafChoice 是否允许停等
     * @param progress 进度出口
     * @return 各步结果
     */
    private List<ChildOutcome> run(List<RoutedIntent> intents, SchemeRoundPlanTracker tracker,
                                   boolean leafChoice, TrialProgress progress) {
        return runWithPolicy(intents, tracker, leafChoice, progress, GateReworkPolicy.of(intents));
    }

    /**
     * 执行一次串行链（可指定闸门策略；用于验证无策略时主纠错仍生效）。
     *
     * @param intents 名单
     * @param tracker 计划跟踪器
     * @param leafChoice 是否允许停等
     * @param progress 进度出口
     * @param gatePolicy 闸门策略；可空
     * @return 各步结果
     */
    private List<ChildOutcome> runWithPolicy(List<RoutedIntent> intents, SchemeRoundPlanTracker tracker,
                                             boolean leafChoice, TrialProgress progress,
                                             GateReworkPolicy gatePolicy) {
        MaPauseScope scope = MaPauseScope.root(7L, "游戏研发团队", "router_then_sequence", 0, "",
                "做一局井字棋", "做一局井字棋", List.of(), null, "", "", tracker.planId(), 1);
        return runner.runFixedSequence(parent(), "做一局井字棋", "做一局井字棋", 7L, 51L, DEADLINE,
                progress, null, null, intents, AgentRuntimeConfig.parse("{}", AgentRunMode.ROUTER.name()),
                scope, List.of(), null, leafChoice, gatePolicy, spec());
    }

    /**
     * 生成并启动本轮计划；开关值在计划生成时锁定。
     *
     * @param intents 名单
     * @param progress 进度出口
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
     * 子成员桩：实现者与说明者都交出结构化结论。说明不是询问，同样要交一句，
     * 否则会在说明这一步按缺结论停等。
     */
    private void stubChildren() {
        when(react.execute(any(), anyString(), anyLong(), anyLong(), any())).thenAnswer(inv -> {
            TrialPlan plan = inv.getArgument(0);
            if (plan.getAgentId() == 2L) {
                deliverVisits.incrementAndGet();
                MemberConclusionCapture conclusion = MemberConclusionCaptureHolder.current();
                if (conclusion != null) {
                    conclusion.accept(MemberConclusion.of("已写出可运行的井字棋页面"));
                }
                return turn("HTML/CSS/JavaScript 单页");
            }
            sealConclusion();
            return turn("已完成");
        });
    }

    /**
     * 模拟成员调用结论工具：本轮计划里非询问成员都有采集槽，桩里直接写入一句。
     */
    private static void sealConclusion() {
        MemberConclusionCapture capture = MemberConclusionCaptureHolder.current();
        if (capture != null) {
            capture.accept(MemberConclusion.of("已按名单交出这一步"));
        }
    }

    /**
     * 方案主判定桩：按第几次判定返回结构化 JSON。
     *
     * @param verdict 判定序号 → 模型原文
     */
    private void stubMain(java.util.function.IntFunction<String> verdict) {
        when(react.evaluate(any(), anyString(), anyString(), any(), any())).thenAnswer(inv -> {
            mainJudges.incrementAndGet();
            return verdict.apply(mainJudges.get());
        });
    }

    /** 方案来源：业务方案，判路由 / 汇总模型已解析。 */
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

    /**
     * 无闸门名单：询问 → 实现 → 说明，没有检查 / 验收 / 评审 / 测试角色。
     */
    private static List<RoutedIntent> roster() {
        return List.of(
                intent("game_ask_language", 1L, 10, "询问实现语言", "只负责询问用户想用哪种语言，不写代码"),
                intent("game_implement", 2L, 20, "游戏实现", "按确认的语言写代码，输出完整可运行程序"),
                intent("game_release_note", 4L, 40, "上线说明", "把玩法与操作写成说明"));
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
     * 只收集计划推送的出口。
     */
    private static final class Capture implements TrialProgress {
        private final List<PlanView> plans = new ArrayList<>();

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
    }
}
