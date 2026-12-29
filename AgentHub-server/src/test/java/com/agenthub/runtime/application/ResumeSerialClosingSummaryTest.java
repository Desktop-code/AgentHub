package com.agenthub.runtime.application;

import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.agent.domain.model.AgentRunMode;
import com.agenthub.agent.domain.model.AgentRuntimeConfig;
import com.agenthub.agent.domain.model.AgentStatus;
import com.agenthub.agent.domain.model.MaCandidate;
import com.agenthub.agent.domain.repository.AgentDefRepository;
import com.agenthub.agent.domain.repository.AgentRouteRepository;
import com.agenthub.runtime.application.prompt.SystemPromptAssembler;
import com.agenthub.runtime.application.router.Candidate;
import com.agenthub.runtime.application.router.MaRoundPlanJournal;
import com.agenthub.runtime.application.router.RoundPlanClosing;
import com.agenthub.runtime.application.router.RoutedIntent;
import com.agenthub.runtime.application.router.RouterTexts;
import com.agenthub.runtime.application.router.SchemePlanCoordinator;
import com.agenthub.runtime.application.router.SchemePlanRoster;
import com.agenthub.runtime.domain.model.EffectiveLimits;
import com.agenthub.runtime.domain.model.GateResultCapture;
import com.agenthub.runtime.domain.model.MaGateResult;
import com.agenthub.runtime.domain.model.MaPauseMember;
import com.agenthub.runtime.domain.model.MaPauseSnapshot;
import com.agenthub.runtime.domain.model.MaPlanMember;
import com.agenthub.runtime.domain.model.MaRunSpec;
import com.agenthub.runtime.domain.model.MemberConclusion;
import com.agenthub.runtime.domain.model.MemberConclusionCapture;
import com.agenthub.runtime.domain.model.TrialPlan;
import com.agenthub.runtime.domain.model.TrialTurn;
import com.agenthub.runtime.domain.service.GateResultCaptureHolder;
import com.agenthub.runtime.domain.service.MemberConclusionCaptureHolder;
import com.agenthub.runtime.domain.service.TrialProgress;
import com.agenthub.runtime.domain.service.limit.RuntimeLimitResolver;
import com.agenthub.runtime.infra.agentscope.ReActTrialExecutor;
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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 续跑收口挂模型综述。所属域：runtime。
 *
 * <p>钉住综述开关关闭、综述成功、综述没有挂上三种情况，续跑结果与改之前相同。
 * 不起服务，不出站模型。
 */
class ResumeSerialClosingSummaryTest {

    private AgentDefRepository agents;
    private ReActTrialExecutor react;
    private SchemePlanCoordinator schemePlanCoordinator;
    private ThreadPoolTaskExecutor pool;
    private RouterTrialExecutor executor;

    private final EffectiveLimits limits = new EffectiveLimits(
            60_000L, 6, 10_000L, 1, 20, 10_000L, 20, 3, 4000);

    @BeforeEach
    void setUp() {
        AgentRouteRepository routes = mock(AgentRouteRepository.class);
        agents = mock(AgentDefRepository.class);
        TrialBindingLoader loader = mock(TrialBindingLoader.class);
        react = mock(ReActTrialExecutor.class);
        SystemPromptAssembler prompts = mock(SystemPromptAssembler.class);
        RuntimeLimitResolver limitResolver = mock(RuntimeLimitResolver.class);
        TrialMemoryCoordinator memory = mock(TrialMemoryCoordinator.class);
        PlanTrialExecutor planRunner = mock(PlanTrialExecutor.class);
        schemePlanCoordinator = mock(SchemePlanCoordinator.class);
        pool = new ThreadPoolTaskExecutor();
        pool.setCorePoolSize(2);
        pool.setMaxPoolSize(2);
        pool.setQueueCapacity(8);
        pool.initialize();
        executor = new RouterTrialExecutor(routes, agents, loader, react, prompts, limitResolver, memory,
                planRunner, new ChildPlanApprovalRegistry(), pool, schemePlanCoordinator);

        when(limitResolver.resolve(any())).thenReturn(limits);
        when(prompts.build(any(), any())).thenReturn("");
        when(memory.recallDurable(any(), any())).thenReturn(new TrialMemoryCoordinator.Augmented("", List.of()));
        when(loader.loadReact(any(), anyString(), any())).thenAnswer(inv -> planFor(inv.getArgument(0)));
        when(loader.loadReact(any(), anyString(), any(), anyBoolean())).thenAnswer(inv -> planFor(inv.getArgument(0)));
        when(react.systemPromptWithPrefix(anyString())).thenAnswer(inv -> inv.getArgument(0));
        RoundPlanClosing.beginRequest();
        MaRoundPlanJournal.begin();
    }

    @AfterEach
    void tearDown() {
        MaRoundPlanJournal.drain();
        MaRoundPlanJournal.clear();
        RoundPlanClosing.clearRequest();
        pool.shutdown();
    }

    /** 开关关闭：续跑收口只推平台拼接，不调综述模型。 */
    @Test
    void resumeSwitchOffPushesPlatformClosingWithoutSummary() {
        MaRunSpec spec = roundPlanSpec(false);
        stubGatePass();
        TrialProgress progress = mock(TrialProgress.class);

        executor.resumeSerial(null, spec, pausedPlanState(), "HTML/CSS/JavaScript单页", 7L, 71L, progress);

        verify(react, never()).evaluateRoundSummary(any(), anyString(), anyString(), any());
        List<RoundPlanClosing.Document> docs = RoundPlanClosing.drain();
        assertEquals(1, docs.size());
        assertFalse(docs.get(0).bodyJson().contains("modelSummary"), docs.get(0).bodyJson());
        verify(progress, times(1)).assistant(anyString());
    }

    /** 综述成功：续跑收口挂上综述正文和思考，直播只推最终那一张。 */
    @Test
    void resumeSummarySuccessAttachesSummary() {
        MaRunSpec spec = roundPlanSpec(true);
        stubGatePass();
        when(react.evaluateRoundSummary(any(), anyString(), anyString(), any()))
                .thenReturn(new ReActTrialExecutor.StreamedAnswer(
                        "{\"summary\":\"本轮已完成实现，检查通过。\"}", true, "先看结论，再写综述。"));
        TrialProgress progress = mock(TrialProgress.class);

        executor.resumeSerial(null, spec, pausedPlanState(), "HTML/CSS/JavaScript单页", 7L, 71L, progress);

        verify(react, times(1)).evaluateRoundSummary(any(), anyString(), anyString(), any());
        ArgumentCaptor<String> pushed = ArgumentCaptor.forClass(String.class);
        verify(progress, times(1)).assistant(pushed.capture());
        assertTrue(pushed.getValue().contains("\"modelSummary\":\"本轮已完成实现，检查通过。\""));
        assertTrue(pushed.getValue().contains("\"modelThinking\":\"先看结论，再写综述。\""));
        List<RoundPlanClosing.Document> docs = RoundPlanClosing.drain();
        assertEquals(1, docs.size());
        assertEquals(docs.get(0).bodyJson(), pushed.getValue());
    }

    /** 综述没有挂上：综述失败后才推平台拼接，整轮仍成功收口。 */
    @Test
    void resumeSummaryMissingPublishesPlatformClosing() {
        MaRunSpec spec = roundPlanSpec(true);
        stubGatePass();
        when(react.evaluateRoundSummary(any(), anyString(), anyString(), any()))
                .thenReturn(ReActTrialExecutor.StreamedAnswer.empty());
        TrialProgress progress = mock(TrialProgress.class);

        executor.resumeSerial(null, spec, pausedPlanState(), "HTML/CSS/JavaScript单页", 7L, 71L, progress);

        verify(react, times(1)).evaluateRoundSummary(any(), anyString(), anyString(), any());
        ArgumentCaptor<String> pushed = ArgumentCaptor.forClass(String.class);
        verify(progress, times(1)).assistant(pushed.capture());
        assertFalse(pushed.getValue().contains("modelSummary"), pushed.getValue());
        List<RoundPlanClosing.Document> docs = RoundPlanClosing.drain();
        assertEquals(1, docs.size());
        assertFalse(docs.get(0).bodyJson().contains("modelSummary"), docs.get(0).bodyJson());
        assertEquals(docs.get(0).bodyJson(), pushed.getValue());
    }

    /** 造一份带 Agent 身份的子计划。 */
    private TrialPlan planFor(AgentDef agent) {
        TrialPlan plan = new TrialPlan();
        plan.setAgentId(agent.getId());
        plan.setAgentName(agent.getName());
        plan.setLimits(limits);
        plan.setNotices(new ArrayList<>());
        return plan;
    }

    /** 检查通过，点评写出结论，续跑才能成功收口。 */
    private void stubGatePass() {
        when(react.execute(any(), anyString(), anyLong(), anyLong(), any())).thenAnswer(inv -> {
            TrialPlan plan = inv.getArgument(0);
            if (Long.valueOf(62L).equals(plan.getAgentId())) {
                GateResultCapture capture = GateResultCaptureHolder.current();
                if (capture != null) {
                    capture.accept(new MaGateResult(MaGateResult.PASS, List.of(), "验收通过"));
                }
                return turn("验收通过：各项要求均满足");
            }
            MemberConclusionCapture capture = MemberConclusionCaptureHolder.current();
            if (capture != null) {
                capture.accept(MemberConclusion.of("点评完成"));
            }
            return turn("点评完成");
        });
    }

    /**
     * @param summaryOn 是否打开模型综述
     * @return 带判路由模型的方案执行来源
     */
    private MaRunSpec roundPlanSpec(boolean summaryOn) {
        AgentDef implement = agent(61L, "游戏实现");
        AgentDef check = agent(62L, "体验检查");
        AgentDef review = agent(63L, "游戏点评");
        when(agents.findById(61L)).thenReturn(Optional.of(implement));
        when(agents.findById(62L)).thenReturn(Optional.of(check));
        when(agents.findById(63L)).thenReturn(Optional.of(review));
        List<MaCandidate> rows = List.of(
                specCandidate(61L, "game_implement", 10),
                specCandidate(62L, "game_experience_check", 20),
                specCandidate(63L, "play_review", 30));
        String json = "{\"maTemplate\":\"ROUTER_THEN_SEQUENCE\",\"multiIntentEnabled\":true,"
                + "\"maxRouteChildren\":5,\"maRoundPlanEnabled\":true,\"maModelSummaryEnabled\":"
                + summaryOn + "}";
        return new MaRunSpec(7L, "ma_game_team", "游戏研发团队", "从实现到点评",
                AgentRuntimeConfig.TEMPLATE_ROUTER_THEN_SEQUENCE,
                AgentRuntimeConfig.parse(json, AgentRunMode.ROUTER.name()), rows, null, 9L, false);
    }

    /** @return 第 1 步已完成、第 2 步停等、第 3 步未跑的快照 */
    private MaPauseSnapshot pausedPlanState() {
        MaPauseSnapshot state = new MaPauseSnapshot();
        state.setSessionId(71L);
        state.setMaDefId(7L);
        state.setSchemeName("游戏研发团队");
        state.setTemplate(AgentRuntimeConfig.TEMPLATE_ROUTER_THEN_SEQUENCE);
        state.setDepth(0);
        state.setUserText("做一个猜数字小游戏");
        state.setModelUser("做一个猜数字小游戏");
        state.setMaPlanId("ma-7-0-root-61");
        state.setMaPlanVersion(1);

        MaPauseMember done = new MaPauseMember();
        done.setRouteKey("game_implement");
        done.setParticipantName("游戏实现");
        done.setSubQuery("实现游戏");
        done.setAnswer("可玩版本");
        // fromPause 把没有回合的已完成成员当成失败，收口就不会出；这里补上结构化结论
        TrialTurn doneTurn = turn("可玩版本");
        doneTurn.setMemberConclusion("可玩版本");
        done.setTurn(doneTurn);
        state.getDone().add(done);

        MaPauseMember paused = new MaPauseMember();
        paused.setRouteKey("game_experience_check");
        paused.setParticipantName("体验检查");
        paused.setSubQuery("检查体验");
        state.setPausedMember(paused);

        MaPauseMember remaining = new MaPauseMember();
        remaining.setRouteKey("play_review");
        remaining.setParticipantName("游戏点评");
        remaining.setSubQuery("点评游戏");
        state.getRemaining().add(remaining);
        return state;
    }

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

    private AgentDef agent(Long id, String name) {
        AgentDef agent = new AgentDef();
        agent.setId(id);
        agent.setName(name);
        agent.setCode(name);
        agent.setRunMode(AgentRunMode.REACT.name());
        agent.setStatus(AgentStatus.ENABLED);
        return agent;
    }

    private TrialTurn turn(String text) {
        TrialTurn turn = new TrialTurn();
        turn.setAssistantText(text);
        return turn;
    }
}
