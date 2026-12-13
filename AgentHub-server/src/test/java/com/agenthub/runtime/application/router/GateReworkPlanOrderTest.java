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
import com.agenthub.runtime.domain.model.GateResultCapture;
import com.agenthub.runtime.domain.model.MaGateResult;
import com.agenthub.runtime.domain.model.MaPlanGate;
import com.agenthub.runtime.domain.model.MaPlanMember;
import com.agenthub.runtime.domain.model.MaRunSpec;
import com.agenthub.runtime.domain.model.MemberConclusion;
import com.agenthub.runtime.domain.model.MemberConclusionCapture;
import com.agenthub.runtime.domain.model.ParticipantView;
import com.agenthub.runtime.domain.model.PlanView;
import com.agenthub.runtime.domain.model.StepView;
import com.agenthub.runtime.domain.model.TrialPlan;
import com.agenthub.runtime.domain.model.TrialTurn;
import com.agenthub.runtime.domain.service.GateResultCaptureHolder;
import com.agenthub.runtime.domain.service.MemberConclusionCaptureHolder;
import com.agenthub.runtime.domain.service.TrialProgress;
import com.agenthub.runtime.infra.agentscope.ReActTrialExecutor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 检查不通过后的回修按当前计划顺序继续（依赖派工路径）。所属域：runtime 的测试（MA 专用）。
 *
 * <p>锁的是「闸门屏障先上场、计划里排在它前面且还没跑的成员被绕开」这个缺口：
 * 计划是「实现 → 点评 → 检查」，检查只依赖实现。检查第一次不通过时，
 * 回修必须先交回实现修复，再按当前计划把还没上场的点评带上，最后回到同一道检查复检；
 * 已经跑过的实现不重跑，也不为写文件另插一步落盘。
 *
 * <p>不连库、不打模型：成员走 {@link ReActTrialExecutor#execute} 桩，闸门结论由用例直接写。
 *
 * <p>回传顺序锁的是发生顺序：原实现 → 失败的检查 → 交回实现 → 点评 → 复检；
 * 同一成员的两次访次不被计划下标拢到一起，落库块序才与直播一致。
 */
class GateReworkPlanOrderTest {

    private static final long DEADLINE_NANOS = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);

    private TrialBindingLoader loader;
    private ReActTrialExecutor react;
    private TrialMemoryCoordinator memory;
    private ChildRunner runner;

    private final AtomicInteger implementVisits = new AtomicInteger();
    private final AtomicInteger reviewVisits = new AtomicInteger();
    private final AtomicInteger checkVisits = new AtomicInteger();
    /** 成员真正上场的顺序：{@code route_key#第几次}，用于断言「点评在复检之前」。 */
    private final List<String> visits = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() {
        loader = mock(TrialBindingLoader.class);
        react = mock(ReActTrialExecutor.class);
        memory = mock(TrialMemoryCoordinator.class);
        runner = new ChildRunner(loader, react, memory, mock(PlanTrialExecutor.class),
                new ChildPlanApprovalRegistry(), pool(), mock(MaTargetRunner.class));
        when(memory.recallDurable(any(), anyString()))
                .thenReturn(new TrialMemoryCoordinator.Augmented("", List.of()));
        when(loader.loadReact(any(), any(), any())).thenAnswer(inv -> planFor(inv.getArgument(0)));
        when(loader.loadReact(any(), any(), any(), anyBoolean()))
                .thenAnswer(inv -> planFor(inv.getArgument(0)));
    }

    @AfterEach
    void tearDown() {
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
     * 检查第一次不通过：先交回实现修复，再带上计划里还没上场的点评，最后复检。
     */
    @Test
    void reworkReplaysPlanPendingMemberBeforeRecheck() throws Exception {
        List<MaPlanMember> members = List.of(
                new MaPlanMember("game_implement", "游戏实现", MaPlanMember.ROLE_WORK,
                        "按确认的语言写代码，输出完整可运行程序", List.of(), false),
                // 点评排在检查前面，却不是这道检查的依赖：不能因为检查先上场就被绕开
                new MaPlanMember("play_review", "游戏点评", MaPlanMember.ROLE_WORK,
                        "看过成品再给出总评", List.of("game_implement"), false),
                // 检查只依赖实现
                new MaPlanMember("game_experience_check", "游戏体验检查", MaPlanMember.ROLE_GATE,
                        "按验收标准检查实现，缺项只列清单", List.of("game_implement"), true));
        List<MaPlanGate> gates = List.of(new MaPlanGate("game_experience_check", "game_implement",
                SchemePlanRoster.DEFAULT_GATE_REWORK_ROUNDS, MaPlanGate.ON_EXHAUST_STOP));
        List<RoutedIntent> intents = List.of(
                intent("game_implement", 2L, 20, "游戏实现", "按确认的语言写代码，输出完整可运行程序"),
                intent("play_review", 4L, 40, "游戏点评", "看过成品再给出总评"),
                intent("game_experience_check", 3L, 30, "游戏体验检查", "按验收标准检查实现，缺项只列清单"));
        SchemeRoundPlanTracker tracker = SchemeRoundPlanTracker.startPlanned(7L, 0, "",
                "turn-rework-order-" + System.nanoTime(), members, gates, new Capture());
        assertNotNull(tracker);
        tracker.start();
        stubMembers();

        List<ChildOutcome> outcomes = runPlan(members, intents, tracker, gates);

        // 实际执行顺序：实现 → 检查（不通过）→ 交回实现 → 点评 → 同一检查复检
        assertEquals(List.of("game_implement#1", "game_experience_check#1", "game_implement#2",
                "play_review#1", "game_experience_check#2"), visits,
                "回修按当前计划继续：实现修复在前，点评不被绕开，复检在最后");
        assertEquals(2, implementVisits.get(), "只补一次缺口，已经跑过的实现不重跑");
        assertEquals(1, reviewVisits.get(), "点评只上场一次");
        assertEquals(2, checkVisits.get(), "同一道检查上场两次：判定 + 复检");
        assertEquals(1, tracker.reworkCount("game_experience_check"), "回修只计一次");
        assertEquals(5, outcomes.size(), "实现、检查、交回实现、点评、复检");
        /*
         * 结果按发生顺序回传：原实现 → 这次失败的检查 → 交回实现修复 → 点评 → 复检。
         * 同一成员的两次访次各自留在它发生的那一拍，不再按计划下标拢到一起——
         * 拢到一起时方案主的「未通过检查，交回 X」会被顶到检查交卷之前，回放与直播就不是同一条时序。
         */
        assertEquals("game_implement", outcomes.get(0).intent().candidate().route().getRouteKey());
        assertEquals("game_experience_check", outcomes.get(1).intent().candidate().route().getRouteKey(),
                "第二位是这次判不通过的检查，紧跟在原实现之后");
        assertEquals("未通过检查，交回游戏实现", outcomes.get(2).intent().routeLine(),
                "第三位是实现被交回修复的那一访");
        assertEquals("play_review", outcomes.get(3).intent().candidate().route().getRouteKey(),
                "计划里排在检查前面的点评按计划位置留在结果里");
        assertEquals("修复完成，交给游戏体验检查复检", outcomes.get(4).intent().routeLine(),
                "最后一访回到同一道检查复检");
        for (ChildOutcome outcome : outcomes) {
            String line = outcome.intent() == null ? "" : outcome.intent().routeLine();
            // 写文件由轮到的那位成员自己做：回修里不出现专门的落盘步
            assertTrue(line == null || (!line.contains("写入文件") && !line.contains("落盘")), String.valueOf(line));
        }
        assertTrue(reviewVisits.get() == 1, "点评没有在复检之后再补跑一次");
    }

    /**
     * 中间成员在检查第一次不通过之前已经跑过：交付者修好之后仍按当前计划再上场一次，然后才复检。
     *
     * <p>计划是「实现 → 点评 → 检查」，检查同时依赖实现与点评，所以点评在检查之前已经跑过一次。
     * 第一次检查不通过后，回修必须「实现修复 → 点评再上场 → 同一道检查复检」，
     * 不能因为点评这一轮更早跑过就跳过；交付者之前的步骤不重跑，也不为写文件另插一步落盘。
     */
    @Test
    void reworkReplaysMiddleMemberThatAlreadyRan() throws Exception {
        List<MaPlanMember> members = List.of(
                new MaPlanMember("game_implement", "游戏实现", MaPlanMember.ROLE_WORK,
                        "按确认的语言写代码，输出完整可运行程序", List.of(), false),
                // 点评是检查的依赖：检查第一次上场前它已经跑过一次
                new MaPlanMember("play_review", "游戏点评", MaPlanMember.ROLE_WORK,
                        "看过成品再给出总评", List.of("game_implement"), false),
                new MaPlanMember("game_experience_check", "游戏体验检查", MaPlanMember.ROLE_GATE,
                        "按验收标准检查实现，缺项只列清单", List.of("game_implement", "play_review"), true));
        List<MaPlanGate> gates = List.of(new MaPlanGate("game_experience_check", "game_implement",
                SchemePlanRoster.DEFAULT_GATE_REWORK_ROUNDS, MaPlanGate.ON_EXHAUST_STOP));
        List<RoutedIntent> intents = List.of(
                intent("game_implement", 2L, 20, "游戏实现", "按确认的语言写代码，输出完整可运行程序"),
                intent("play_review", 4L, 40, "游戏点评", "看过成品再给出总评"),
                intent("game_experience_check", 3L, 30, "游戏体验检查", "按验收标准检查实现，缺项只列清单"));
        SchemeRoundPlanTracker tracker = SchemeRoundPlanTracker.startPlanned(7L, 0, "",
                "turn-rework-already-ran-" + System.nanoTime(), members, gates, new Capture());
        assertNotNull(tracker);
        tracker.start();
        stubMembers();

        List<ChildOutcome> outcomes = runPlan(members, intents, tracker, gates);

        // 实际执行顺序：实现 → 点评 → 检查（不通过）→ 交回实现 → 点评再上场 → 同一检查复检
        assertEquals(List.of("game_implement#1", "play_review#1", "game_experience_check#1",
                "game_implement#2", "play_review#2", "game_experience_check#2"), visits,
                "点评跑过一次也在交付者修好后按当前计划再上场，然后才复检");
        assertEquals(2, implementVisits.get(), "交付者只在回修里再上场一次");
        assertEquals(2, reviewVisits.get(), "点评第一次 + 回修里再上场一次");
        assertEquals(2, checkVisits.get(), "同一道检查上场两次：判定 + 复检");
        assertEquals(1, tracker.reworkCount("game_experience_check"), "回修只计一次");
        assertEquals(6, outcomes.size(), "实现、点评、检查、交回实现、点评、复检");
        for (ChildOutcome outcome : outcomes) {
            String line = outcome.intent() == null ? "" : outcome.intent().routeLine();
            // 写文件由轮到的那位成员自己做：回修里不出现专门的落盘步
            assertTrue(line == null || (!line.contains("写入文件") && !line.contains("落盘")), String.valueOf(line));
        }
    }

    /**
     * 成员桩：实现交可运行版本、点评交一句总评；检查第一次输出不通过，复检通过。
     */
    private void stubMembers() {
        when(react.execute(any(), anyString(), anyLong(), anyLong(), any())).thenAnswer(inv -> {
            TrialPlan plan = inv.getArgument(0);
            Long agentId = plan.getAgentId();
            if (agentId != null && agentId == 2L) {
                visits.add("game_implement#" + implementVisits.incrementAndGet());
                seal("已写出可运行的井字棋页面");
                return turn("已写出可运行的井字棋页面");
            }
            if (agentId != null && agentId == 4L) {
                visits.add("play_review#" + reviewVisits.incrementAndGet());
                seal("整体手感顺，只是 AI 棋力偏弱");
                return turn("## 总评\n\n整体手感顺，只是 AI 棋力偏弱。");
            }
            int visit = checkVisits.incrementAndGet();
            visits.add("game_experience_check#" + visit);
            GateResultCapture capture = GateResultCaptureHolder.current();
            assertNotNull(capture, "检查角色必须安装闸门结论工具");
            capture.accept(visit == 1
                    ? new MaGateResult(MaGateResult.FAIL, List.of("没有平局判定"), "还缺一项")
                    : new MaGateResult(MaGateResult.PASS, List.of(), "规则都满足"));
            return turn(visit == 1 ? "不通过：缺平局判定" : "复检通过");
        });
    }

    /**
     * 交一句话结论：普通成员缺结论会先停在本人，这里按真实成员卡同形补上。
     *
     * @param text 结论短句
     */
    private static void seal(String text) {
        MemberConclusionCapture capture = MemberConclusionCaptureHolder.current();
        if (capture != null) {
            capture.accept(MemberConclusion.of(text));
        }
    }

    /**
     * 按依赖派工执行整份计划（与生产入口同一条链）。
     *
     * @param members 当前计划成员
     * @param intents 本轮候选意图
     * @param tracker 当前计划跟踪器
     * @param gates   闸门声明
     * @return 本轮结果，按计划坐标回传
     */
    private List<ChildOutcome> runPlan(List<MaPlanMember> members, List<RoutedIntent> intents,
                                       SchemeRoundPlanTracker tracker, List<MaPlanGate> gates) throws Exception {
        FutureTask<List<ChildOutcome>> task = new FutureTask<>(() -> {
            MaRoundPlanScope.bind(tracker);
            try {
                return runner.runPlanSteps(parent(), "做一局井字棋", "做一局井字棋", 7L, 61L,
                        DEADLINE_NANOS, new Capture(), null, null, intents, members,
                        AgentRuntimeConfig.parse("{}", AgentRunMode.ROUTER.name()), scope(tracker), true,
                        GateReworkPolicy.ofLocked(gates, intents), spec());
            } finally {
                MaRoundPlanScope.clear();
            }
        });
        Thread worker = new Thread(task, "gate-rework-plan-order-" + System.nanoTime());
        worker.setDaemon(true);
        worker.start();
        try {
            return task.get(20, TimeUnit.SECONDS);
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause() == null ? ex : ex.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw ex;
        }
    }

    /**
     * @param tracker 当前计划跟踪器
     * @return 停等边界（允许成员询问）
     */
    private static MaPauseScope scope(SchemeRoundPlanTracker tracker) {
        return MaPauseScope.root(7L, "游戏研发团队", "router_then_sequence", 0, "",
                "做一局井字棋", "做一局井字棋", List.of(), null, "", "", tracker.planId(), 1);
    }

    /**
     * @return 本轮方案执行来源（判路由模型槽 9，非默认接待）
     */
    private static MaRunSpec spec() {
        return new MaRunSpec(7L, "game_team", "游戏研发团队", "ROUTER_THEN_SEQUENCE",
                AgentRuntimeConfig.parse("{}", AgentRunMode.ROUTER.name()), List.of(), null, 9L, false);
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

    private static TrialPlan planFor(AgentDef agent) {
        TrialPlan plan = new TrialPlan();
        plan.setAgentId(agent.getId());
        plan.setAgentName(agent.getName());
        plan.setModelInstanceId(9L);
        plan.setSystemPrompt("系统提示");
        plan.setLimits(new EffectiveLimits(60_000L, 8, 10_000L, 1, 20, 10_000L, 10, 3, 4000));
        plan.setNotices(new ArrayList<>());
        return plan;
    }

    private static AgentDef parent() {
        AgentDef parent = new AgentDef();
        parent.setId(1L);
        parent.setName("游戏研发团队");
        return parent;
    }

    private static TrialTurn turn(String text) {
        TrialTurn turn = new TrialTurn();
        turn.setAssistantText(text);
        return turn;
    }

    /**
     * @return 容器同口径的固定小池；屏障仍在调用线程原地跑
     */
    private static ThreadPoolTaskExecutor pool() {
        ThreadPoolTaskExecutor pool = new ThreadPoolTaskExecutor();
        pool.setCorePoolSize(4);
        pool.setMaxPoolSize(4);
        pool.setQueueCapacity(16);
        pool.initialize();
        return pool;
    }

    /**
     * 只收集计划与步骤的空进度出口：本测试只看成员上场顺序与结果。
     */
    private static final class Capture implements TrialProgress {
        private final List<PlanView> plans = new ArrayList<>();
        private final List<StepView> steps = new ArrayList<>();

        @Override
        public void beginParticipant(ParticipantView participant) {
        }

        @Override
        public void endParticipant(ParticipantView participant, String state, String note) {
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
