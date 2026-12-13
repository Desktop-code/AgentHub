package com.agenthub.runtime.application.router;

import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.agent.domain.model.AgentRoute;
import com.agenthub.agent.domain.model.AgentRunMode;
import com.agenthub.agent.domain.model.AgentRuntimeConfig;
import com.agenthub.agent.domain.model.AgentStatus;
import com.agenthub.runtime.application.ChildPlanApprovalRegistry;
import com.agenthub.runtime.application.PlanTrialExecutor;
import com.agenthub.runtime.application.TrialBindingLoader;
import com.agenthub.runtime.application.TrialMemoryCoordinator;
import com.agenthub.runtime.domain.model.EffectiveLimits;
import com.agenthub.runtime.domain.model.MaPlanMember;
import com.agenthub.runtime.domain.model.MemberConclusion;
import com.agenthub.runtime.domain.model.MemberConclusionCapture;
import com.agenthub.runtime.domain.model.TrialPlan;
import com.agenthub.runtime.domain.model.TrialTurn;
import com.agenthub.runtime.domain.service.MemberConclusionCaptureHolder;
import com.agenthub.runtime.domain.service.TrialProgress;
import com.agenthub.runtime.infra.agentscope.ReActTrialExecutor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 本轮计划按依赖派工的窄测。所属域：runtime（MA 专用）。
 *
 * <p>不连库、不打模型：成员执行走 {@link ReActTrialExecutor#execute} 桩，用闸门 latch 控制谁先收口。
 * 锁定三件事：
 * <ol>
 *   <li>开跑时互不依赖的普通成员同时派出，不按数组成员下标排队；</li>
 *   <li>某位结束后只派「依赖已满足」的下一步，数组里的下一位不会抢先上场；</li>
 *   <li>询问 / 闸门 / 委托这类屏障仍一次只派一位，不混进并行波次。</li>
 * </ol>
 *
 * <p>未打开本轮计划的旧方案、智能网关、单 Agent、工作流不经过本入口，行为与改前一致。
 */
class PlanDependencyDispatchTest {

    private TrialBindingLoader loader;
    private ReActTrialExecutor react;
    private TrialMemoryCoordinator memory;
    private ThreadPoolTaskExecutor pool;
    private ChildRunner runner;

    @BeforeEach
    void setUp() {
        loader = mock(TrialBindingLoader.class);
        react = mock(ReActTrialExecutor.class);
        memory = mock(TrialMemoryCoordinator.class);
        when(memory.recallDurable(any(), anyString()))
                .thenReturn(new TrialMemoryCoordinator.Augmented("", List.of()));
        pool = new ThreadPoolTaskExecutor();
        pool.setCorePoolSize(6);
        pool.setMaxPoolSize(6);
        pool.setQueueCapacity(16);
        pool.initialize();
        runner = new ChildRunner(loader, react, memory,
                mock(PlanTrialExecutor.class), new ChildPlanApprovalRegistry(), pool,
                mock(MaTargetRunner.class), null, mock(AnswerAggregator.class));
        when(loader.loadReact(any(), anyString(), any()))
                .thenAnswer(inv -> planFor(inv.getArgument(0)));
        when(loader.loadReact(any(), anyString(), any(), org.mockito.ArgumentMatchers.anyBoolean()))
                .thenAnswer(inv -> planFor(inv.getArgument(0)));
    }

    @AfterEach
    void tearDown() {
        pool.shutdown();
        MaRoundPlanScope.clear();
        while (MemberConclusionCaptureHolder.current() != null) {
            MemberConclusionCaptureHolder.end();
        }
    }

    /**
     * 两路互不依赖的普通执行成员：开跑时同时派出，不能等其中一位做完再开另一位。
     */
    @Test
    void independentRootsDispatchTogetherBeforeEitherFinishes() throws Exception {
        List<MaPlanMember> members = List.of(
                member("draft", "文稿起草", List.of()),
                member("game_design", "玩法设计", List.of()),
                member("game_implement", "游戏实现", List.of("game_design")),
                member("copy_review", "文案审核", List.of("draft")));
        List<RoutedIntent> intents = List.of(
                intent("draft", 1L, "文稿起草"),
                intent("game_design", 2L, "玩法设计"),
                intent("game_implement", 3L, "游戏实现"),
                intent("copy_review", 4L, "文案审核"));

        CountDownLatch rootsStarted = new CountDownLatch(2);
        CountDownLatch releaseRoots = new CountDownLatch(1);
        Set<Long> started = ConcurrentHashMap.newKeySet();
        stubChildren(plan -> {
            long id = plan.getAgentId();
            started.add(id);
            if (id == 1L || id == 2L) {
                rootsStarted.countDown();
                await(releaseRoots);
            }
            return "结论 " + id;
        });

        FutureTask<List<ChildOutcome>> run = runPlan(members, intents);
        assertTrue(rootsStarted.await(2, TimeUnit.SECONDS),
                "文稿起草与玩法设计必须同时开跑；实际已开跑：" + started);
        assertEquals(Set.of(1L, 2L), started, "两位根成员收口前不得抢派下游成员");

        releaseRoots.countDown();
        List<ChildOutcome> outcomes = await(run);
        assertEquals(4, outcomes.size(), "两路各自向下串完");
        List<String> keys = outcomes.stream()
                .map(item -> item.intent().candidate().route().getRouteKey()).toList();
        assertEquals(Set.of("draft", "game_design", "game_implement", "copy_review"), Set.copyOf(keys),
                "两路各自向下串完：" + keys);
        /*
         * 回传按发生顺序：两位根成员谁先收口可以交错，但每条线的下游一定排在自己的根之后。
         * 这里不再要求整份列表与计划名单同序——那正是把同一成员的多次访次拢到一起、
         * 让方案主短句离开它发生那一拍的旧口径（回修场景见 GateReworkPlanOrderTest）。
         */
        assertTrue(keys.indexOf("draft") < keys.indexOf("copy_review"), "文案审核排在自己的根之后：" + keys);
        assertTrue(keys.indexOf("game_design") < keys.indexOf("game_implement"),
                "游戏实现排在自己的根之后：" + keys);
    }

    /**
     * A 先结束：只派依赖 A 的文案审核；游戏实现要等玩法设计结束，不能按数组下一位抢派。
     */
    @Test
    void finishedRootOnlyDispatchesItsOwnDependents() throws Exception {
        List<MaPlanMember> members = List.of(
                member("draft", "文稿起草", List.of()),
                member("game_design", "玩法设计", List.of()),
                member("game_implement", "游戏实现", List.of("game_design")),
                member("copy_review", "文案审核", List.of("draft")));
        List<RoutedIntent> intents = List.of(
                intent("draft", 1L, "文稿起草"),
                intent("game_design", 2L, "玩法设计"),
                intent("game_implement", 3L, "游戏实现"),
                intent("copy_review", 4L, "文案审核"));

        CountDownLatch releaseDesign = new CountDownLatch(1);
        CountDownLatch reviewStarted = new CountDownLatch(1);
        CountDownLatch implementStarted = new CountDownLatch(1);
        AtomicBoolean draftFinished = new AtomicBoolean();
        AtomicBoolean reviewSawDraft = new AtomicBoolean();
        AtomicBoolean implementSawDesign = new AtomicBoolean();

        stubChildren(plan -> {
            long id = plan.getAgentId();
            if (id == 1L) {
                draftFinished.set(true);
                return "文案初稿";
            }
            if (id == 2L) {
                await(releaseDesign);
                return "玩法设计稿";
            }
            if (id == 4L) {
                reviewSawDraft.set(draftFinished.get());
                reviewStarted.countDown();
                return "审核意见";
            }
            if (id == 3L) {
                implementSawDesign.set(true);
                implementStarted.countDown();
                return "游戏实现";
            }
            return "结论";
        });

        FutureTask<List<ChildOutcome>> run = runPlan(members, intents);
        assertTrue(reviewStarted.await(2, TimeUnit.SECONDS),
                "文稿起草结束后应立即派文案审核");
        assertTrue(reviewSawDraft.get(), "文案审核上场时起草必须已经完成");
        assertFalse(implementStarted.await(150, TimeUnit.MILLISECONDS),
                "玩法设计未结束前，游戏实现不能被数组顺序提前派出");

        releaseDesign.countDown();
        assertTrue(implementStarted.await(2, TimeUnit.SECONDS),
                "玩法设计结束后应立即派游戏实现");
        assertTrue(implementSawDesign.get(), "游戏实现上场时设计必须已经完成");

        List<ChildOutcome> outcomes = await(run);
        assertEquals(4, outcomes.size());
    }

    /**
     * 询问类屏障：即使两位都就绪，也一次只派一位，不混进并行波。
     */
    @Test
    void askBarriersStaySerial() throws Exception {
        List<MaPlanMember> members = List.of(
                member("ask_language", "询问实现语言", List.of()),
                member("ask_style", "询问视觉风格", List.of()));
        List<RoutedIntent> intents = List.of(
                intent("ask_language", 11L, "询问实现语言"),
                intent("ask_style", 12L, "询问视觉风格"));

        AtomicInteger running = new AtomicInteger();
        AtomicInteger maxRunning = new AtomicInteger();
        stubChildren(plan -> {
            int now = running.incrementAndGet();
            maxRunning.accumulateAndGet(now, Math::max);
            try {
                Thread.sleep(60L);
                return "已确认";
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new AssertionError("屏障测试等待被中断", ex);
            } finally {
                running.decrementAndGet();
            }
        });

        List<ChildOutcome> outcomes = await(runPlan(members, intents));
        assertEquals(2, outcomes.size());
        assertEquals(1, maxRunning.get(), "询问屏障同一时刻只能有一位在跑");
    }

    /**
     * 起线程跑本轮计划执行；主线程用 latch 观察派工时序。
     */
    private FutureTask<List<ChildOutcome>> runPlan(List<MaPlanMember> members, List<RoutedIntent> intents) {
        SchemeRoundPlanTracker tracker = SchemeRoundPlanTracker.startPlanned(
                7L, 0, "", "turn-" + System.nanoTime(), members, List.of(), null);
        TrialProgress progress = new NoopProgress();
        FutureTask<List<ChildOutcome>> task = new FutureTask<>(() -> {
            // 计划坐标是 ThreadLocal：测试自己在工作线程里绑定，不能依赖主线程的绑定
            MaRoundPlanScope.bind(tracker);
            try {
                return runner.runPlanSteps(
                        parent(), "做两件互不依赖的事", "做两件互不依赖的事", 7L, 51L,
                        System.nanoTime() + TimeUnit.SECONDS.toNanos(20), progress, null, null,
                        intents, members, AgentRuntimeConfig.parse("{}", AgentRunMode.ROUTER.name()),
                        null, false, null, null);
            } finally {
                MaRoundPlanScope.clear();
            }
        });
        Thread worker = new Thread(task, "plan-dispatch-test-" + System.nanoTime());
        worker.setDaemon(true);
        worker.start();
        return task;
    }

    /** 子执行桩：统一由用例按 Agent id 决定阻塞与返回值。 */
    private void stubChildren(java.util.function.Function<TrialPlan, String> body) {
        when(react.execute(any(), anyString(), anyLong(), anyLong(), any())).thenAnswer(inv -> {
            TrialPlan plan = inv.getArgument(0);
            String text = body.apply(plan);
            MemberConclusionCapture capture = MemberConclusionCaptureHolder.current();
            if (capture != null) {
                capture.accept(MemberConclusion.of(text));
            }
            return turn(text);
        });
    }

    private static List<ChildOutcome> await(FutureTask<List<ChildOutcome>> task) throws Exception {
        return task.get(5, TimeUnit.SECONDS);
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("等待 latch 超时");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AssertionError("等待 latch 被中断", ex);
        }
    }

    private static MaPlanMember member(String key, String title, List<String> dependsOn) {
        return new MaPlanMember(key, title, MaPlanMember.ROLE_WORK, title, dependsOn);
    }

    private static RoutedIntent intent(String key, long agentId, String name) {
        AgentRoute route = new AgentRoute();
        route.setId(agentId);
        route.setRouteKey(key);
        route.setSortOrder((int) agentId);
        AgentDef agent = new AgentDef();
        agent.setId(agentId);
        agent.setName(name);
        agent.setStatus(AgentStatus.ENABLED);
        agent.setRunMode(AgentRunMode.REACT.name());
        return new RoutedIntent(new Candidate(route, agent), name, "判定", null);
    }

    private static TrialPlan planFor(AgentDef agent) {
        TrialPlan plan = new TrialPlan();
        plan.setAgentId(agent.getId());
        plan.setAgentName(agent.getName());
        plan.setModelInstanceId(9L);
        plan.setSystemPrompt("系统提示");
        plan.setLimits(new EffectiveLimits(30_000L, 6, 10_000L, 1, 20, 10_000L, 20, 3, 4000));
        plan.setNotices(new ArrayList<>());
        return plan;
    }

    private static AgentDef parent() {
        AgentDef parent = new AgentDef();
        parent.setId(1L);
        parent.setName("测试方案");
        return parent;
    }

    private static TrialTurn turn(String text) {
        TrialTurn turn = new TrialTurn();
        turn.setAssistantText(text);
        return turn;
    }

    /** 空进度出口：本测试只看派工时序，不校验页面帧。 */
    private static final class NoopProgress implements TrialProgress {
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
        public void beginParticipant(com.agenthub.runtime.domain.model.ParticipantView participant) {
        }

        @Override
        public void endParticipant(com.agenthub.runtime.domain.model.ParticipantView participant,
                                   String state, String note) {
        }
    }
}
