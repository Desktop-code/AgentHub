package com.agenthub.runtime.application;

import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.agent.domain.model.AgentRunMode;
import com.agenthub.agent.domain.model.AgentRuntimeConfig;
import com.agenthub.agent.domain.model.AgentStatus;
import com.agenthub.agent.domain.model.MaCandidate;
import com.agenthub.agent.domain.repository.AgentDefRepository;
import com.agenthub.agent.domain.repository.AgentRouteRepository;
import com.agenthub.runtime.application.prompt.SystemPromptAssembler;
import com.agenthub.runtime.application.router.MaPauseSignal;
import com.agenthub.runtime.application.router.MaRoundPlanJournal;
import com.agenthub.runtime.application.router.SchemePlanCoordinator;
import com.agenthub.runtime.domain.model.AgentChoice;
import com.agenthub.runtime.domain.model.EffectiveLimits;
import com.agenthub.runtime.domain.model.MaPauseSnapshot;
import com.agenthub.runtime.domain.model.MaPlanMember;
import com.agenthub.runtime.domain.model.MaRunSpec;
import com.agenthub.runtime.domain.model.MemberConclusion;
import com.agenthub.runtime.domain.model.MemberConclusionCapture;
import com.agenthub.runtime.domain.model.PlanView;
import com.agenthub.runtime.domain.model.TrialPlan;
import com.agenthub.runtime.domain.model.TrialTurn;
import com.agenthub.runtime.domain.service.ChoiceCaptureHolder;
import com.agenthub.runtime.domain.service.LeafChoiceHolder;
import com.agenthub.runtime.domain.service.MaPauseJson;
import com.agenthub.runtime.domain.service.MemberConclusionCaptureHolder;
import com.agenthub.runtime.domain.service.PlanJson;
import com.agenthub.runtime.domain.service.TrialProgress;
import com.agenthub.runtime.domain.service.limit.RuntimeLimitResolver;
import com.agenthub.runtime.infra.agentscope.ReActTrialExecutor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 计划帧必须带上已锁定计划的成员依赖。所属域：runtime 测试。
 *
 * <p>不连库、不打模型。钉住：首跑、续跑、停等恢复发出的同一份计划，
 * 成员 {@code dependsOn} 与锁定计划一致；本来没有依赖的成员保持空列表。
 */
class PlanFrameDependsOnTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private AgentRouteRepository routes;
    private AgentDefRepository agents;
    private TrialBindingLoader loader;
    private ReActTrialExecutor react;
    private SystemPromptAssembler prompts;
    private RuntimeLimitResolver limitResolver;
    private TrialMemoryCoordinator memory;
    private PlanTrialExecutor planRunner;
    private ChildPlanApprovalRegistry childApprovals;
    private ThreadPoolTaskExecutor pool;
    private SchemePlanCoordinator schemePlanCoordinator;
    private RouterTrialExecutor executor;
    private final MaPauseJson pauseJson = new MaPauseJson(JSON);

    private final EffectiveLimits limits = new EffectiveLimits(
            60_000L, 6, 10_000L, 1, 20, 10_000L, 20, 3, 4000);

    @BeforeEach
    void setUp() {
        routes = mock(AgentRouteRepository.class);
        agents = mock(AgentDefRepository.class);
        loader = mock(TrialBindingLoader.class);
        react = mock(ReActTrialExecutor.class);
        prompts = mock(SystemPromptAssembler.class);
        limitResolver = mock(RuntimeLimitResolver.class);
        memory = mock(TrialMemoryCoordinator.class);
        planRunner = mock(PlanTrialExecutor.class);
        childApprovals = new ChildPlanApprovalRegistry();
        schemePlanCoordinator = mock(SchemePlanCoordinator.class);
        pool = new ThreadPoolTaskExecutor();
        pool.setCorePoolSize(2);
        pool.setMaxPoolSize(2);
        pool.setQueueCapacity(8);
        pool.initialize();
        executor = new RouterTrialExecutor(routes, agents, loader, react, prompts, limitResolver, memory,
                planRunner, childApprovals, pool, schemePlanCoordinator);

        when(limitResolver.resolve(any())).thenReturn(limits);
        when(prompts.build(any(), any())).thenReturn("");
        when(memory.recallDurable(any(), any())).thenReturn(new TrialMemoryCoordinator.Augmented("", List.of()));
        when(loader.loadReact(any(), anyString(), any())).thenAnswer(inv -> planFor(inv.getArgument(0)));
        when(loader.loadReact(any(), anyString(), any(), anyBoolean())).thenAnswer(inv -> planFor(inv.getArgument(0)));
        when(schemePlanCoordinator.plan(any(), any(), any(), anyString(), anyString(), anyList(), anyLong(),
                anyLong(), any(), any(), any(), anyInt())).thenReturn(askThenImplementPlan());
    }

    @AfterEach
    void tearDown() {
        pool.shutdown();
        LeafChoiceHolder.clear();
        ChoiceCaptureHolder.clear();
        MaRoundPlanJournal.clear();
    }

    /**
     * 首跑发出的计划帧必须带上锁定计划已经确定的依赖；无依赖成员保持空列表。
     */
    @Test
    void firstRunPlanFramesCarryLockedDependsOn() throws Exception {
        MaRunSpec spec = askSpec();
        stubAskPause();
        TrialProgress progress = mock(TrialProgress.class);
        ChoiceCaptureHolder.begin();
        LeafChoiceHolder.set(true);
        MaRoundPlanJournal.begin();
        List<PlanProgressRecorder.Frame> persisted;
        try {
            assertThrows(MaPauseSignal.class,
                    () -> executor.execute(null, spec, "做一局井字棋", "做一局井字棋", 7L, 80L, progress));
        } finally {
            persisted = MaRoundPlanJournal.drain();
            MaRoundPlanJournal.clear();
            LeafChoiceHolder.clear();
            ChoiceCaptureHolder.clear();
        }

        ArgumentCaptor<PlanView> plans = ArgumentCaptor.forClass(PlanView.class);
        verify(progress, atLeastOnce()).plan(plans.capture());
        assertLockedDependsOn(plans.getAllValues(), "首跑");
        assertPersistedDependsOn(persisted, "首跑落库");
        assertEquals(List.of("game_ask_language", "game_implement"),
                plans.getAllValues().get(0).maPlan().members().stream().map(MaPlanMember::key).toList(),
                "首跑名单和顺序与锁定计划相同");
    }

    /**
     * 停等后续跑重放的计划帧必须继续带同一份计划的依赖，不能缺这个字段。
     *
     * <p>快照先按落库 JSON 读写一轮，模拟停等恢复后再续跑。
     */
    @Test
    void resumePlanFramesCarryLockedDependsOn() throws Exception {
        MaRunSpec spec = askSpec();
        stubAskPause();
        TrialProgress firstProgress = mock(TrialProgress.class);
        ChoiceCaptureHolder.begin();
        LeafChoiceHolder.set(true);
        MaRoundPlanJournal.begin();
        MaPauseSnapshot state;
        try {
            MaPauseSignal pause = assertThrows(MaPauseSignal.class,
                    () -> executor.execute(null, spec, "做一局井字棋", "做一局井字棋", 7L, 81L, firstProgress));
            state = pause.state();
        } finally {
            MaRoundPlanJournal.drain();
            MaRoundPlanJournal.clear();
            LeafChoiceHolder.clear();
            ChoiceCaptureHolder.clear();
        }

        assertEquals(List.of(), state.getPausedMember().getDependsOn(),
                "询问成员本来没有依赖，快照保持空列表");
        assertEquals(List.of("game_ask_language"), state.getRemaining().get(0).getDependsOn(),
                "剩余成员必须带着锁定计划的直接依赖");
        // 模拟等待行落库再读回：续跑拿到的仍是同一份依赖，不靠内存对象碰巧还在
        state.setPausedMember(pauseJson.readMember(pauseJson.writeMember(state.getPausedMember())));
        state.setRemaining(pauseJson.readMembers(pauseJson.writeMembers(state.getRemaining())));
        if (state.getDone() != null && !state.getDone().isEmpty()) {
            state.setDone(pauseJson.readMembers(pauseJson.writeMembers(state.getDone())));
        }

        when(react.execute(any(), anyString(), anyLong(), anyLong(), any())).thenAnswer(inv -> {
            MemberConclusionCapture capture = MemberConclusionCaptureHolder.current();
            if (capture != null) {
                capture.accept(MemberConclusion.of("已写出可运行的页面"));
            }
            return turn("已按你选的 HTML/CSS/JavaScript 单页写出可玩版本");
        });
        TrialProgress resumed = mock(TrialProgress.class);
        ChoiceCaptureHolder.begin();
        LeafChoiceHolder.set(true);
        MaRoundPlanJournal.begin();
        List<PlanProgressRecorder.Frame> persisted;
        try {
            executor.resumeSerial(null, spec, state, "HTML/CSS/JavaScript 单页", 7L, 82L, resumed);
        } finally {
            persisted = MaRoundPlanJournal.drain();
            MaRoundPlanJournal.clear();
            LeafChoiceHolder.clear();
            ChoiceCaptureHolder.clear();
        }

        ArgumentCaptor<PlanView> plans = ArgumentCaptor.forClass(PlanView.class);
        verify(resumed, atLeastOnce()).plan(plans.capture());
        assertLockedDependsOn(plans.getAllValues(), "续跑");
        assertPersistedDependsOn(persisted, "续跑落库");
        assertEquals(List.of("game_ask_language", "game_implement"),
                plans.getAllValues().get(0).maPlan().members().stream().map(MaPlanMember::key).toList(),
                "续跑名单和顺序与锁定计划相同");
    }

    /**
     * 锁定计划：询问无依赖，实现依赖询问。
     *
     * @return 方案主规划结果
     */
    private static SchemePlanCoordinator.PlanOutcome askThenImplementPlan() {
        return new SchemePlanCoordinator.PlanOutcome(List.of(
                new MaPlanMember("game_ask_language", "询问实现语言", MaPlanMember.ROLE_WORK,
                        "先问实现语言", List.of(), true),
                new MaPlanMember("game_implement", "游戏实现", MaPlanMember.ROLE_WORK,
                        "按确认的语言写代码", List.of("game_ask_language"))),
                Map.of(), "{}");
    }

    /**
     * 询问者只出问句并挂选项，逼出停等。
     */
    private void stubAskPause() {
        AgentChoice choice = AgentChoice.of("这局井字棋你想用哪种语言实现？",
                List.of(new AgentChoice.Option("html", "HTML/CSS/JavaScript 单页"),
                        new AgentChoice.Option("py", "Python 桌面版")));
        when(react.execute(any(), anyString(), anyLong(), anyLong(), any())).thenAnswer(inv -> {
            var capture = ChoiceCaptureHolder.current();
            if (capture != null) {
                capture.accept(choice);
            }
            return turn("这局井字棋你想用哪种语言实现？");
        });
    }

    /**
     * 每一帧只要带了成员表，依赖就必须与锁定计划一致。
     *
     * @param views 计划帧
     * @param scene 场景名，失败时写进断言
     */
    private static void assertLockedDependsOn(List<PlanView> views, String scene) {
        assertFalse(views.isEmpty(), scene + " 必须发出计划帧");
        for (PlanView view : views) {
            if (view.maPlan() == null || view.maPlan().members().isEmpty()) {
                continue;
            }
            MaPlanMember ask = memberOf(view, "game_ask_language");
            MaPlanMember implement = memberOf(view, "game_implement");
            assertEquals(List.of(), ask.dependsOn(), scene + " 无依赖成员必须保持空列表：" + view);
            assertEquals(List.of("game_ask_language"), implement.dependsOn(),
                    scene + " 实现成员必须带上锁定计划的 dependsOn：" + view);
        }
    }

    /**
     * 落库 JSON 同样必须带上依赖字段；空依赖写成空列表，不能省略。
     *
     * @param frames 落库旁路帧
     * @param scene  场景名
     */
    private static void assertPersistedDependsOn(List<PlanProgressRecorder.Frame> frames, String scene)
            throws Exception {
        boolean sawMembers = false;
        for (PlanProgressRecorder.Frame frame : frames) {
            if (frame.content() == null || !frame.content().contains("\"members\"")) {
                continue;
            }
            JsonNode root = JSON.readTree(frame.content());
            JsonNode members = root.path("members");
            if (!members.isArray() || members.isEmpty()) {
                continue;
            }
            sawMembers = true;
            JsonNode ask = jsonMember(members, "game_ask_language");
            JsonNode implement = jsonMember(members, "game_implement");
            assertTrue(ask.path("dependsOn").isArray(),
                    scene + " 无依赖成员也要写出 dependsOn 空列表：" + frame.content());
            assertEquals(0, ask.path("dependsOn").size(), scene + " 无依赖成员不得被补成别的依赖");
            assertTrue(implement.has("dependsOn"),
                    scene + " 有依赖成员不得缺 dependsOn 字段：" + frame.content());
            assertEquals(1, implement.path("dependsOn").size());
            assertEquals("game_ask_language", implement.path("dependsOn").get(0).asText());
            PlanView parsed = PlanJson.parsePlan(frame.content()).orElseThrow();
            assertEquals(List.of("game_ask_language"),
                    parsed.maPlan().members().stream()
                            .filter(member -> "game_implement".equals(member.key()))
                            .findFirst().orElseThrow().dependsOn());
        }
        assertTrue(sawMembers, scene + " 必须落下带成员表的计划帧");
    }

    /**
     * @param view 计划帧
     * @param key  成员路由键
     * @return 命中成员
     */
    private static MaPlanMember memberOf(PlanView view, String key) {
        return view.maPlan().members().stream()
                .filter(member -> key.equals(member.key()))
                .findFirst()
                .orElseThrow();
    }

    /**
     * @param members 成员数组
     * @param key     成员 key
     * @return 命中节点；不存在时返回空对象，让断言直接失败
     */
    private static JsonNode jsonMember(JsonNode members, String key) {
        for (JsonNode member : members) {
            if (key.equals(member.path("key").asText())) {
                return member;
            }
        }
        return JSON.createObjectNode();
    }

    /**
     * @param agent 子 Agent
     * @return 装配结果
     */
    private TrialPlan planFor(AgentDef agent) {
        TrialPlan plan = new TrialPlan();
        plan.setAgentId(agent.getId());
        plan.setAgentName(agent.getName());
        plan.setLimits(limits);
        plan.setNotices(new ArrayList<>());
        return plan;
    }

    /**
     * @return 只含询问 + 实现的业务方案
     */
    private MaRunSpec askSpec() {
        AgentDef ask = agent(71L, "询问实现语言", "只负责询问用户想用哪种语言，不写代码");
        AgentDef implement = agent(72L, "游戏实现", "按确认的语言写代码，输出完整可运行程序");
        when(agents.findById(71L)).thenReturn(Optional.of(ask));
        when(agents.findById(72L)).thenReturn(Optional.of(implement));
        List<MaCandidate> rows = List.of(
                specCandidate(71L, "game_ask_language", 10),
                specCandidate(72L, "game_implement", 20));
        String json = "{\"maTemplate\":\"ROUTER_THEN_SEQUENCE\",\"multiIntentEnabled\":true,"
                + "\"maxRouteChildren\":5,\"maRoundPlanEnabled\":true}";
        return new MaRunSpec(7L, "ma_game_team", "游戏研发团队", "从实现到点评",
                AgentRuntimeConfig.TEMPLATE_ROUTER_THEN_SEQUENCE,
                AgentRuntimeConfig.parse(json, AgentRunMode.ROUTER.name()), rows, null, 9L, false);
    }

    /**
     * @param agentId  成员主键
     * @param routeKey 路由键
     * @param sortNo   方案顺序
     * @return 启用候选
     */
    private MaCandidate specCandidate(Long agentId, String routeKey, int sortNo) {
        MaCandidate row = new MaCandidate();
        row.setId(agentId + 5000);
        row.setMaId(1L);
        row.setAgentId(agentId);
        row.setTargetType(MaCandidate.TARGET_AGENT);
        row.setRouteKey(routeKey);
        row.setSortNo(sortNo);
        row.setEnabled(AgentStatus.ENABLED);
        return row;
    }

    /**
     * @param id          主键
     * @param name        展示名
     * @param description 简介
     * @return 启用中的 REACT 成员
     */
    private AgentDef agent(Long id, String name, String description) {
        AgentDef agent = new AgentDef();
        agent.setId(id);
        agent.setName(name);
        agent.setCode(name);
        agent.setRunMode(AgentRunMode.REACT.name());
        agent.setStatus(AgentStatus.ENABLED);
        agent.setDescription(description);
        return agent;
    }

    /**
     * @param text 成文结论
     * @return 子执行回合
     */
    private TrialTurn turn(String text) {
        TrialTurn turn = new TrialTurn();
        turn.setAssistantText(text);
        return turn;
    }
}
