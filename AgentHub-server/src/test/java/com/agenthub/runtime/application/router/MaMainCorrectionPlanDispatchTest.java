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
import com.agenthub.runtime.domain.model.MaMainNote;
import com.agenthub.runtime.domain.model.MaPauseMember;
import com.agenthub.runtime.domain.model.MaPauseSnapshot;
import com.agenthub.runtime.domain.model.MaPlanMember;
import com.agenthub.runtime.domain.model.MaRunSpec;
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
import org.mockito.ArgumentCaptor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 依赖派工下主及时纠错的窄测。所属域：runtime（MA 专用）。
 *
 * <p>背景：本轮计划按 {@code dependsOn} 派工后，普通成员走
 * {@link ChildRunner#dispatchPlanWork}，不再经过旧的整队串行循环；若不补判定，
 * 打开「主及时纠错」的方案会静默跳过所有判断。本测试锁定：
 * <ol>
 *   <li>线性计划交卷后真的调一次判定，短句与判定思考挂在该成员结果上；</li>
 *   <li>开关关闭时不调用判定模型，也不多出短句 / 思考；</li>
 *   <li>严重偏离只交回刚交卷的这位，依赖他的成员在通过前不上场；</li>
 *   <li>两路互不依赖时，一路的判定不阻塞另一路；</li>
 *   <li>到顶停等带上计划坐标与已交回次数。</li>
 * </ol>
 *
 * <p>不连库、不打模型：成员走 {@link ReActTrialExecutor#execute} 桩，
 * 方案主判定走 {@link ReActTrialExecutor#evaluate} 桩。
 */
class MaMainCorrectionPlanDispatchTest {

    private static final long MAIN_MODEL = 9L;

    private TrialBindingLoader loader;
    private ReActTrialExecutor react;
    private TrialMemoryCoordinator memory;
    private AnswerAggregator answers;
    private ThreadPoolTaskExecutor pool;
    private ChildRunner runner;
    private final AtomicInteger mainJudges = new AtomicInteger();
    private final AtomicInteger memberVisits = new AtomicInteger();

    @BeforeEach
    void setUp() {
        loader = mock(TrialBindingLoader.class);
        react = mock(ReActTrialExecutor.class);
        memory = mock(TrialMemoryCoordinator.class);
        answers = mock(AnswerAggregator.class);
        pool = new ThreadPoolTaskExecutor();
        pool.setCorePoolSize(6);
        pool.setMaxPoolSize(6);
        pool.setQueueCapacity(16);
        pool.initialize();
        runner = new ChildRunner(loader, react, memory,
                mock(PlanTrialExecutor.class), new ChildPlanApprovalRegistry(), pool,
                mock(MaTargetRunner.class), null, answers);
        when(memory.recallDurable(any(), anyString()))
                .thenReturn(new TrialMemoryCoordinator.Augmented("", List.of()));
        when(answers.resolveRouterModel(any(), any())).thenReturn(Optional.of(MAIN_MODEL));
        // 生产链路会给平台手拼的判定提示补 L1；窄测的 executor 是桩，这里按同形返回
        when(react.systemPromptWithPrefix(anyString())).thenAnswer(inv -> "【平台前缀】\n\n" + inv.getArgument(0));
        when(loader.loadReact(any(), any(), any())).thenAnswer(inv -> planFor(inv.getArgument(0)));
        when(loader.loadReact(any(), any(), any(), org.mockito.ArgumentMatchers.anyBoolean()))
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
     * 线性 A → B：A 交卷后真正做一次判定，短句交给依赖他的 B，思考挂在这条结果上。
     */
    @Test
    void alignedJudgesPlanMemberAndAttachesThinking() throws Exception {
        List<MaPlanMember> members = List.of(
                member("draft", "文稿起草", List.of()),
                member("review", "文案润色", List.of("draft")));
        List<RoutedIntent> intents = List.of(
                intent("draft", 1L, "文稿起草", "写一份初稿"),
                intent("review", 2L, "文案润色", "润色初稿文字"));
        stubChildren(id -> id == 2L ? "审核通过" : "初稿正文");
        stubMain(verdict -> "{\"verdict\":\"NO_DEVIATION\",\"reason\":\"\"}", "设计稿对上了任务");
        SchemeRoundPlanTracker tracker = startTracker(members, intents, true);

        List<ChildOutcome> outcomes = runPlan(members, intents, tracker, true, null);

        assertEquals(2, outcomes.size(), "对齐不新增访次");
        assertEquals(1, mainJudges.get(), "A 交卷后必须真正判定一次");
        MaMainNote note = outcomes.get(0).mainNote();
        assertNotNull(note, "短交接必须落在刚交卷的成员结果上");
        assertEquals("无严重偏离，交给文案润色", note.line(), "短句接收方是依赖他的下一位");
        assertEquals("设计稿对上了任务", note.reasoning(), "判定思考不能丢");
        assertNull(outcomes.get(1).mainNote(), "名单最后一位与串行口径一致不判");
        /*
         * 判定真的请求了模型：系统提示必须带平台前缀再出站。
         * 少了这一步 Agent 创建前的 Guard 会直接拒绝，模型一次都不会被调用，
         * 最后只剩一句「按无严重偏离继续」的降级短句。
         */
        ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
        verify(react, times(1)).evaluate(any(), prompt.capture(), anyString(), any(), any());
        assertTrue(prompt.getValue().startsWith("【平台前缀】"),
                "判定系统提示必须补上平台前缀，不能原样出站");
        assertTrue(prompt.getValue().contains("严重偏离"),
                "补前缀不能改写判定口径与 JSON 契约");
    }

    /**
     * 直播帧序：判定短句必须早于被它带上场的下一位 begin，机械交接没有先跑的机会。
     *
     * <p>锁的是用户手测看到的「先闪一条机械交接、下一位先开跑，短句过一会儿才顶上来」：
     * 在依赖派工里下一位只能在判定结束、成员标记完成之后才派工，因此帧序上
     * 「短句 route」必须排在「下一位 begin」之前；同理判定思考也必须先于下一位 begin。
     */
    @Test
    void alignedNoteFramesPrecedeDependentBegin() throws Exception {
        List<MaPlanMember> members = List.of(
                member("draft", "文稿起草", List.of()),
                member("review", "文案润色", List.of("draft")));
        List<RoutedIntent> intents = List.of(
                intent("draft", 1L, "文稿起草", "写一份初稿"),
                intent("review", 2L, "文案润色", "润色初稿文字"));
        List<String> frames = new java.util.concurrent.CopyOnWriteArrayList<>();
        /*
         * 下一位真正开跑的那一刻，判定短句必须已经在直播帧里：
         * 只比较最终帧序还不够，执行体一开始就把当时的帧序记下来，
         * 锁住「不是先跑再接上短句，而是短句先落地再派工」。
         */
        AtomicInteger noteAtReviewStart = new AtomicInteger(-1);
        stubChildren(id -> {
            if (id == 2L) {
                noteAtReviewStart.set(indexOfFrame(frames, "route|无严重偏离，交给文案润色"));
            }
            return id == 2L ? "审核通过" : "初稿正文";
        });
        stubMain(verdict -> "{\"verdict\":\"NO_DEVIATION\",\"reason\":\"\"}", "设计稿对上了任务");
        SchemeRoundPlanTracker tracker = startTracker(members, intents, true);

        runPlan(members, intents, tracker, true, new RecordingProgress(frames));

        int noteAt = indexOfFrame(frames, "route|无严重偏离，交给文案润色");
        int thinkingAt = indexOfFrame(frames, "reasoning|设计稿对上了任务");
        int nextBeginAt = indexOfFrame(frames, "begin|" + ChildRunner.participantIdOf(0, "", "review"));
        assertTrue(noteAt >= 0, "判定短句必须出现在直播帧里：" + frames);
        assertTrue(thinkingAt >= 0, "判定思考必须出现在直播帧里：" + frames);
        assertTrue(nextBeginAt >= 0, "下一位必须真的上场：" + frames);
        assertTrue(noteAt < nextBeginAt, "短句必须先于下一位 begin：" + frames);
        assertTrue(thinkingAt < nextBeginAt, "判定思考必须先于下一位 begin：" + frames);
        assertTrue(indexOfFrame(frames, "begin|" + ChildRunner.participantIdOf(0, "", "draft")) < noteAt,
                "短句必须在刚交卷成员之后：" + frames);
        assertTrue(noteAtReviewStart.get() >= 0,
                "下一位开始时判定短句必须已经写出，不能先跑再补：" + frames);
    }

    /**
     * 开关关闭：不调判定模型，不多出短句与思考；派工顺序与改前一致。
     */
    @Test
    void disabledNeverCallsMainJudge() throws Exception {
        List<MaPlanMember> members = List.of(
                member("draft", "文稿起草", List.of()),
                member("review", "文案润色", List.of("draft")));
        List<RoutedIntent> intents = List.of(
                intent("draft", 1L, "文稿起草", "写一份初稿"),
                intent("review", 2L, "文案润色", "润色初稿文字"));
        stubChildren(id -> id == 2L ? "审核通过" : "初稿正文");
        SchemeRoundPlanTracker tracker = startTracker(members, intents, false);

        List<ChildOutcome> outcomes = runPlan(members, intents, tracker, true, null);

        assertEquals(2, outcomes.size());
        assertEquals(0, mainJudges.get(), "关闭时不能产生额外模型调用");
        verify(react, never()).evaluate(any(), anyString(), anyString(), any(), any());
        assertTrue(outcomes.stream().allMatch(outcome -> outcome.mainNote() == null),
                "关闭时机械交接没有判定思考");
    }

    /**
     * 严重偏离：只交回刚交卷的这位；在补偏离通过之前，依赖他的成员不上场。
     */
    @Test
    void deviationReworksSameMemberBeforeReleasingDependent() throws Exception {
        List<MaPlanMember> members = List.of(
                member("draft", "文稿起草", List.of()),
                member("review", "文案润色", List.of("draft")));
        List<RoutedIntent> intents = List.of(
                intent("draft", 1L, "文稿起草", "写一份初稿"),
                intent("review", 2L, "文案润色", "润色初稿文字"));
        AtomicInteger draftVisits = new AtomicInteger();
        AtomicInteger reviewVisits = new AtomicInteger();
        stubChildren(id -> {
            if (id == 1L) {
                return draftVisits.incrementAndGet() == 1 ? "写成了另一份东西" : "初稿正文";
            }
            reviewVisits.incrementAndGet();
            return "审核通过";
        });
        stubMain(verdict -> verdict == 1
                ? "{\"verdict\":\"SEVERE_DEVIATION\",\"reason\":\"写成了别的内容\"}"
                : "{\"verdict\":\"NO_DEVIATION\",\"reason\":\"\"}", "这次对上了任务");
        SchemeRoundPlanTracker tracker = startTracker(members, intents, true);

        List<ChildOutcome> outcomes = runPlan(members, intents, tracker, true, null);

        assertEquals(3, outcomes.size(), "原交卷 + 交回补偏离 + 下游成员");
        assertEquals(2, draftVisits.get(), "同一成员只补偏离，不换人");
        assertEquals(1, reviewVisits.get(), "补偏离通过后才释放下游");
        assertEquals(1, tracker.mainCorrectionCount("draft"), "主纠错次数单独计一次");
        assertEquals(0, tracker.reworkCount("review"), "主纠错不占闸门回修次数");
        MaMainNote deviation = outcomes.get(0).mainNote();
        assertNotNull(deviation);
        assertEquals("存在严重偏离，交回文稿起草", deviation.line(), "交回短句落在原交卷下");
        assertEquals("这次对上了任务", outcomes.get(1).mainNote().reasoning(),
                "补偏离后的判定思考挂在再交卷下");
        assertTrue(outcomes.get(1).intent().routeLine().contains("交回文稿起草"),
                "交回访次另起一条机械短标题");
    }

    /**
     * 两路互不依赖：一路的判定还没返回时，另一路照常跑完，不被串成全场串行。
     */
    @Test
    void slowMainJudgeDoesNotBlockIndependentLane() throws Exception {
        List<MaPlanMember> members = List.of(
                member("draft", "文稿起草", List.of()),
                member("design", "玩法设计", List.of()),
                member("review", "文案润色", List.of("draft")));
        List<RoutedIntent> intents = List.of(
                intent("draft", 1L, "文稿起草", "写一份初稿"),
                intent("design", 2L, "玩法设计", "写玩法设计"),
                intent("review", 3L, "文案润色", "润色初稿文字"));
        CountDownLatch judgeStarted = new CountDownLatch(1);
        CountDownLatch releaseJudge = new CountDownLatch(1);
        CountDownLatch designDone = new CountDownLatch(1);
        stubChildren(id -> {
            if (id == 2L) {
                designDone.countDown();
            }
            return id == 3L ? "审核通过" : "成员正文";
        });
        when(react.evaluate(any(), anyString(), anyString(), any(), any())).thenAnswer(inv -> {
            mainJudges.incrementAndGet();
            judgeStarted.countDown();
            await(releaseJudge);
            return "{\"verdict\":\"NO_DEVIATION\",\"reason\":\"\"}";
        });
        SchemeRoundPlanTracker tracker = startTracker(members, intents, true);

        FutureTask<List<ChildOutcome>> run = startPlan(members, intents, tracker, true, null);
        assertTrue(judgeStarted.await(2, TimeUnit.SECONDS), "A 交卷后应进入判定");
        assertTrue(designDone.await(2, TimeUnit.SECONDS), "另一条互不依赖的线路不能被判定卡住");
        releaseJudge.countDown();
        List<ChildOutcome> outcomes = run.get(5, TimeUnit.SECONDS);

        assertEquals(3, outcomes.size());
        assertTrue(mainJudges.get() >= 1, "至少 A 交卷后做过判定");
        List<String> keys = outcomes.stream()
                .map(outcome -> outcome.intent().candidate().route().getRouteKey()).toList();
        assertEquals(List.of("design", "draft", "review"), keys.stream().sorted().toList(),
                "三路结果都在，不缺不重：" + keys);
        /*
         * 回传按发生顺序：判定慢的那一路晚收口，另一路照常先回，顺序可以交错，
         * 但每位成员的下游一定排在自己的根之后。这里不再要求整份列表与计划名单同序——
         * 那正是把同一成员的多次访次拢到一起、让方案主短句离开它发生那一拍的旧口径。
         */
        assertTrue(keys.indexOf("draft") < keys.indexOf("review"), "文案润色排在自己的根之后：" + keys);
    }

    /**
     * 连续交回到顶：停等问用户，携带本轮计划坐标与已交回次数，不把下游放出去。
     */
    @Test
    void exhaustedMainCorrectionPausesWithPlanSnapshot() throws Exception {
        List<MaPlanMember> members = List.of(
                member("draft", "文稿起草", List.of()),
                member("review", "文案润色", List.of("draft")));
        List<RoutedIntent> intents = List.of(
                intent("draft", 1L, "文稿起草", "写一份初稿"),
                intent("review", 2L, "文案润色", "润色初稿文字"));
        AtomicInteger reviewVisits = new AtomicInteger();
        stubChildren(id -> {
            if (id == 2L) {
                reviewVisits.incrementAndGet();
            }
            return "仍然跑题的正文";
        });
        stubMain(verdict -> "{\"verdict\":\"SEVERE_DEVIATION\",\"reason\":\"仍然跑题\"}", "还是不对");
        SchemeRoundPlanTracker tracker = startTracker(members, intents, true);

        MaPauseSignal signal = assertThrows(MaPauseSignal.class,
                () -> runPlan(members, intents, tracker, true, null));
        MaPauseSnapshot state = signal.state();
        assertEquals(2, tracker.mainCorrectionCount("draft"), "默认上限 2 次，到顶就停");
        assertEquals(2, state.getMainReworks().get("draft"), "交回次数随停等快照落库");
        assertTrue(state.isMaMainCorrection(), "停等快照锁定本轮开关");
        assertNotNull(state.getChoice(), "到顶必须给用户可点选择");
        assertTrue(state.getChoice().question().contains("主纠错"), state.getChoice().question());
        assertEquals(0, reviewVisits.get(), "到顶前不得释放下游");
        assertTrue(state.getRemaining().stream().anyMatch(member -> "review".equals(member.getRouteKey())),
                "下游成员仍在剩余队列里，续跑不会漏人");
        /*
         * 续跑会拿这份成员表重建计划帧：dependsOn 必须随停等快照落库，
         * 否则两路计划续跑后会塌成一段主轴，前端按「上一条消息」拼出跨路交接。
         */
        assertTrue(state.getPausedMember().getDependsOn() == null
                        || state.getPausedMember().getDependsOn().isEmpty(),
                "起点成员没有前置，保持空依赖");
        MaPauseMember remainingReview = state.getRemaining().stream()
                .filter(member -> "review".equals(member.getRouteKey()))
                .findFirst().orElseThrow();
        assertEquals(List.of("draft"), remainingReview.getDependsOn(),
                "剩余成员必须带着原计划的直接依赖，续跑才能继续画两路");
    }

    /**
     * 有闸门：检查照常上场并通过；主判定只发生在非闸门成员交卷之后，不给闸门再判一次。
     */
    @Test
    void gateStillRunsAndIsNeverJudgedByMain() throws Exception {
        List<MaPlanMember> members = List.of(
                member("draft", "文稿起草", List.of()),
                new MaPlanMember("review", "游戏体验检查", MaPlanMember.ROLE_GATE, "检查初稿",
                        List.of("draft")));
        List<RoutedIntent> intents = List.of(
                intent("draft", 1L, "文稿起草", "写一份初稿"),
                intent("review", 3L, "游戏体验检查", "按验收标准检查初稿"));
        AtomicInteger checkVisits = new AtomicInteger();
        stubChildren(id -> {
            if (id == 3L) {
                checkVisits.incrementAndGet();
                var capture = com.agenthub.runtime.domain.service.GateResultCaptureHolder.current();
                if (capture != null) {
                    capture.accept(new com.agenthub.runtime.domain.model.MaGateResult(
                            com.agenthub.runtime.domain.model.MaGateResult.PASS, List.of(), "规则都满足"));
                }
                return "验收通过";
            }
            return "初稿正文";
        });
        stubMain(verdict -> "{\"verdict\":\"NO_DEVIATION\",\"reason\":\"\"}", "对上了任务");
        SchemeRoundPlanTracker tracker = startTracker(members, intents, true);

        List<ChildOutcome> outcomes = runPlan(members, intents, tracker, true, null);

        assertEquals(2, outcomes.size(), "起草 + 检查，没有额外主纠错访次");
        assertEquals(1, checkVisits.get(), "检查照常上场");
        assertEquals(1, mainJudges.get(), "只判起草这一次，闸门不再判");
        assertEquals("无严重偏离，交给游戏体验检查", outcomes.get(0).mainNote().line(),
                "短句接收方是随后上场的检查");
        assertNull(outcomes.get(1).mainNote(), "闸门结果由检查自己给，不由主纠错署名");
        assertEquals(0, tracker.mainCorrectionCount("review"), "主纠错不占闸门成员");
        assertEquals(0, tracker.reworkCount("review"), "通过时不产生闸门回修");
    }

    /**
     * 起线程跑本轮计划；主线程用 latch 观察判定与派工时序。
     */
    private FutureTask<List<ChildOutcome>> startPlan(List<MaPlanMember> members, List<RoutedIntent> intents,
                                                     SchemeRoundPlanTracker tracker, boolean leafChoice,
                                                     TrialProgress progress) {
        FutureTask<List<ChildOutcome>> task = new FutureTask<>(() -> {
            MaRoundPlanScope.bind(tracker);
            try {
                return runner.runPlanSteps(parent(), "做一局井字棋", "做一局井字棋", 7L, 51L,
                        System.nanoTime() + TimeUnit.SECONDS.toNanos(20), progress, null, null,
                        intents, members, AgentRuntimeConfig.parse("{}", AgentRunMode.ROUTER.name()),
                        scope(tracker), leafChoice, GateReworkPolicy.of(intents), spec());
            } finally {
                MaRoundPlanScope.clear();
            }
        });
        Thread worker = new Thread(task, "main-correction-plan-test-" + System.nanoTime());
        worker.setDaemon(true);
        worker.start();
        return task;
    }

    private List<ChildOutcome> runPlan(List<MaPlanMember> members, List<RoutedIntent> intents,
                                       SchemeRoundPlanTracker tracker, boolean leafChoice,
                                       TrialProgress progress) throws Exception {
        try {
            return startPlan(members, intents, tracker, leafChoice, progress).get(10, TimeUnit.SECONDS);
        } catch (java.util.concurrent.ExecutionException ex) {
            // 停等在 FutureTask 里会被包一层：测试直接断言原始信号
            if (ex.getCause() instanceof MaPauseSignal pause) {
                throw pause;
            }
            if (ex.getCause() instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw ex;
        }
    }

    /**
     * 成员执行桩：按 Agent id 返回正文，并像真实成员卡一样交一句话结论。
     */
    private void stubChildren(java.util.function.LongFunction<String> body) {
        when(react.execute(any(), anyString(), anyLong(), anyLong(), any())).thenAnswer(inv -> {
            TrialPlan plan = inv.getArgument(0);
            String text = body.apply(plan.getAgentId());
            MemberConclusionCapture capture = MemberConclusionCaptureHolder.current();
            if (capture != null) {
                capture.accept(MemberConclusion.of(text));
            }
            memberVisits.incrementAndGet();
            return turn(text);
        });
    }

    /**
     * 方案主判定桩：收思考、回结构化 JSON。
     *
     * @param verdict 第几次判定 → 模型原文
     * @param thinking 判定思考正文
     */
    private void stubMain(java.util.function.IntFunction<String> verdict, String thinking) {
        when(react.evaluate(any(), anyString(), anyString(), any(), any())).thenAnswer(inv -> {
            int round = mainJudges.incrementAndGet();
            TrialProgress capture = inv.getArgument(4);
            if (capture != null) {
                capture.reasoning(thinking);
            }
            return verdict.apply(round);
        });
    }

    private SchemeRoundPlanTracker startTracker(List<MaPlanMember> members, List<RoutedIntent> intents,
                                                boolean mainCorrection) {
        SchemeRoundPlanTracker tracker = SchemeRoundPlanTracker.startPlanned(
                7L, 0, "", "turn-" + System.nanoTime(), members, SchemePlanRoster.gatesOf(intents), null);
        assertNotNull(tracker);
        tracker.mainCorrection(mainCorrection);
        return tracker;
    }

    private static MaPauseScope scope(SchemeRoundPlanTracker tracker) {
        return MaPauseScope.root(7L, "游戏研发团队", "router_then_sequence", 0, "",
                "做一局井字棋", "做一局井字棋", List.of(), null, "", "", tracker.planId(), 1);
    }

    private static MaRunSpec spec() {
        return new MaRunSpec(7L, "game_team", "游戏研发团队", "ROUTER_THEN_SEQUENCE",
                AgentRuntimeConfig.parse("{}", AgentRunMode.ROUTER.name()), List.of(), null, MAIN_MODEL, false);
    }

    private static MaPlanMember member(String key, String title, List<String> dependsOn) {
        return new MaPlanMember(key, title, MaPlanMember.ROLE_WORK, title, dependsOn);
    }

    private static RoutedIntent intent(String key, long agentId, String name, String description) {
        AgentRoute route = new AgentRoute();
        route.setId(agentId);
        route.setRouteKey(key);
        route.setSortOrder((int) agentId);
        AgentDef agent = new AgentDef();
        agent.setId(agentId);
        agent.setName(name);
        agent.setDescription(description);
        agent.setStatus(AgentStatus.ENABLED);
        agent.setRunMode(AgentRunMode.REACT.name());
        return new RoutedIntent(new Candidate(route, agent), "做一局井字棋", "判定", null);
    }

    private static TrialPlan planFor(AgentDef agent) {
        TrialPlan plan = new TrialPlan();
        plan.setAgentId(agent.getId());
        plan.setAgentName(agent.getName());
        plan.setModelInstanceId(MAIN_MODEL);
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

    /**
     * 在帧序列里找第一条命中的帧。
     *
     * @param frames 帧序列（{@code 类型|正文}）
     * @param frame  要查找的帧
     * @return 下标；没有时 -1
     */
    private static int indexOfFrame(List<String> frames, String frame) {
        for (int i = 0; i < frames.size(); i++) {
            if (frame.equals(frames.get(i))) {
                return i;
            }
        }
        return -1;
    }

    /**
     * 记录帧序的直播出口：只收本测试关心的 begin / route / reasoning / end。
     *
     * <p>用并发集合是因为成员在各自的 Future 线程上推帧、主线程读结果。
     */
    private static final class RecordingProgress implements TrialProgress {

        private final List<String> frames;

        private RecordingProgress(List<String> frames) {
            this.frames = frames;
        }

        @Override
        public void phase(String phase) {
        }

        @Override
        public void route(String summary) {
            frames.add("route|" + summary);
        }

        @Override
        public void reasoning(String delta) {
            frames.add("reasoning|" + delta);
        }

        @Override
        public void reasoningPinned(String delta) {
            reasoning(delta);
        }

        @Override
        public void beginParticipant(com.agenthub.runtime.domain.model.ParticipantView participant) {
            frames.add("begin|" + participant.id());
        }

        @Override
        public void endParticipant(com.agenthub.runtime.domain.model.ParticipantView participant,
                                   String state, String note) {
            frames.add("end|" + participant.id());
        }

        @Override
        public void tool(String name, String arguments, String result, boolean success) {
        }

        @Override
        public void assistant(String delta) {
            frames.add("assistant|" + delta);
        }
    }

    /** 空进度出口：本测试只看判定与派工，不校验页面帧。 */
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
