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
import com.agenthub.runtime.application.router.RouterTexts;
import com.agenthub.runtime.application.router.SchemePlanCoordinator;
import com.agenthub.runtime.domain.model.EffectiveLimits;
import com.agenthub.runtime.domain.model.MaPlanMember;
import com.agenthub.runtime.domain.model.MaRunSpec;
import com.agenthub.runtime.domain.model.MemberConclusion;
import com.agenthub.runtime.domain.model.MemberConclusionCapture;
import com.agenthub.runtime.domain.model.TrialPlan;
import com.agenthub.runtime.domain.model.TrialTurn;
import com.agenthub.runtime.domain.service.MemberConclusionCaptureHolder;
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
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 入口点名「企业综合台」或一句里同时要制度与报告时，分给方案，不截给知识问答。
 *
 * <p>所属域：runtime。模型返回由 mock 固定成「只选知识问答」，用来证明纠偏不靠模型听话。
 * 不连库，不改 preferSchemes。
 */
class EntryRouterDispatchTest {

    private static final long ASSISTANT_ID = 10L;
    private static final long KNOWLEDGE_ID = 30L;
    private static final long POLICY_ID = 41L;
    private static final long REPORT_ID = 42L;
    private static final long SCHEME_ID = 70L;

    private static final String NAMED = "请企业综合台根据公司制度整理知识要点，并起草一份报告";
    private static final String MULTI = "根据公司制度整理知识要点，并起草一份报告";
    private static final String SINGLE = "年假制度是怎么规定的";

    private ReActTrialExecutor react;
    private SchemePlanCoordinator schemePlanCoordinator;
    private RouterTrialExecutor executor;
    private ThreadPoolTaskExecutor pool;

    private final EffectiveLimits limits = new EffectiveLimits(
            60_000L, 6, 10_000L, 1, 20, 10_000L, 20, 3, 4000);

    @BeforeEach
    void setUp() {
        AgentDefRepository agents = mock(AgentDefRepository.class);
        react = mock(ReActTrialExecutor.class);
        RuntimeLimitResolver limitResolver = mock(RuntimeLimitResolver.class);
        TrialBindingLoader loader = mock(TrialBindingLoader.class);
        TrialMemoryCoordinator memory = mock(TrialMemoryCoordinator.class);
        SystemPromptAssembler prompts = mock(SystemPromptAssembler.class);
        schemePlanCoordinator = mock(SchemePlanCoordinator.class);
        pool = new ThreadPoolTaskExecutor();
        pool.setCorePoolSize(2);
        pool.setMaxPoolSize(2);
        pool.setQueueCapacity(8);
        pool.initialize();
        // 入口以外的方案由方案主排人：窄测按真实装配注入规划器桩，缺它内层会明确失败
        executor = new RouterTrialExecutor(mock(AgentRouteRepository.class), agents, loader, react, prompts,
                limitResolver, memory, mock(PlanTrialExecutor.class), new ChildPlanApprovalRegistry(), pool,
                schemePlanCoordinator);

        when(limitResolver.resolve(nullable(AgentDef.class))).thenReturn(limits);
        when(memory.recallDurable(any(), any())).thenReturn(new TrialMemoryCoordinator.Augmented("", List.of()));
        TrialPlan plan = new TrialPlan();
        plan.setLimits(limits);
        plan.setNotices(new ArrayList<>());
        when(loader.loadReact(any(), anyString(), any())).thenReturn(plan);
        when(agents.findById(ASSISTANT_ID)).thenReturn(Optional.of(agent(ASSISTANT_ID, "接待助手", "寒暄与说不清时的追问")));
        when(agents.findById(KNOWLEDGE_ID)).thenReturn(Optional.of(agent(KNOWLEDGE_ID, "知识问答", "回答知识与制度类问题")));
        when(agents.findById(POLICY_ID)).thenReturn(Optional.of(agent(POLICY_ID, "制度知识专家", "检索制度与知识")));
        when(agents.findById(REPORT_ID)).thenReturn(Optional.of(agent(REPORT_ID, "报告撰写专家", "起草正式报告")));
        when(agents.findByIds(any())).thenReturn(List.of(
                agent(POLICY_ID, "制度知识专家", "检索制度与知识"),
                agent(REPORT_ID, "报告撰写专家", "起草正式报告")));
        // 子执行同时交出结论：计划里的普通成员缺结论会停在这一位，窄测没有停等边界
        when(react.execute(any(), anyString(), anyLong(), anyLong(), any())).thenAnswer(invocation -> {
            sealMemberConclusion();
            return turn("子答");
        });
        // 方案主桩：把本轮候选按方案顺序排成一份无依赖计划
        when(schemePlanCoordinator.plan(any(), any(), any(), anyString(), anyString(), anyList(), anyLong(),
                anyLong(), any(), any(), any(), anyInt()))
                .thenAnswer(invocation -> planAll(invocation.getArgument(5), invocation.getArgument(3)));
        when(react.judge(any(), anyString(), anyString(), any())).thenAnswer(invocation -> {
            String prompt = invocation.getArgument(1);
            String user = invocation.getArgument(2);
            if (prompt.contains("制度知识专家")) {
                return "[{\"route_key\":\"policy\",\"sub_query\":\"制度与知识\"},"
                        + "{\"route_key\":\"report\",\"sub_query\":\"起草报告\"}]";
            }
            if ("你好".equals(user)) {
                return "[{\"route_key\":\"reception_assistant\",\"sub_query\":\"你好\"}]";
            }
            return "[{\"route_key\":\"knowledge\",\"sub_query\":\"只留知识问答\"}]";
        });
    }

    @AfterEach
    void tearDown() {
        pool.shutdown();
    }

    /**
     * 点名方案：模型就算只肯返回知识问答，入口摘要也必须是企业综合台。
     *
     * <p>入口这一段（认出点名方案、整句交给它）不变；进入方案后不再判路由，
     * 由内层方案主自己排本轮计划。因此这里锁「入口摘要只认方案」+「内层交给方案主」。
     */
    @Test
    void namedSchemeIsNotStolenByKnowledgeExpert() {
        RouterTrialExecutor.RoutedTurn turn = executor.execute(parent(), entry(), NAMED, NAMED, 7L, 1L, null, null);

        assertTrue(turn.summary().contains("企业综合台"), turn.summary());
        assertFalse(turn.summary().contains("知识问答"), turn.summary());
        // 内层方案由方案主排人：名单来自方案候选，内层这一次不再花判路由
        ArgumentCaptor<MaRunSpec> planned = ArgumentCaptor.forClass(MaRunSpec.class);
        verify(schemePlanCoordinator).plan(any(), planned.capture(), any(), anyString(), anyString(), anyList(),
                anyLong(), anyLong(), any(), any(), any(), anyInt());
        assertEquals(SCHEME_ID, planned.getValue().maId());
        verify(react, never()).judge(any(), any(), anyString(), any());
    }

    /** 没点名，但制度与报告两项都在：同样交给综合台，不留下模型选中的知识问答。 */
    @Test
    void twoDeliverablesGoToSchemeEvenIfModelPicksOneExpert() {
        RouterTrialExecutor.RoutedTurn turn = executor.execute(parent(), entry(), MULTI, MULTI, 7L, 2L, null, null);

        assertTrue(turn.summary().contains("企业综合台"), turn.summary());
        assertFalse(turn.summary().contains("知识问答"), turn.summary());
    }

    /** 只问制度：不塞进综合台，模型选中的知识问答可以留下。 */
    @Test
    void singlePolicyQuestionCanStayWithExpert() {
        RouterTrialExecutor.RoutedTurn turn = executor.execute(parent(), entry(), SINGLE, SINGLE, 7L, 3L, null, null);

        assertTrue(turn.summary().contains("知识问答"), turn.summary());
        assertFalse(turn.summary().contains("企业综合台"), turn.summary());
    }

    /** 闲聊仍走接待助手；入口提示词里写着点名方案的规则，但不因此改派。 */
    @Test
    void greetingStaysWithAssistant() {
        RouterTrialExecutor.RoutedTurn turn = executor.execute(parent(), entry(), "你好", "你好", 7L, 4L, null, null);

        assertTrue(turn.summary().contains("接待助手"), turn.summary());
        String prompt = String.join("\n", captureJudge().prompts);
        assertTrue(prompt.contains("只派给该方案"), prompt);
        assertTrue(prompt.contains("多项交付"), prompt);
    }

    /** 普通方案即使问句带了方案名，也不走入口纠偏。入口以外的方案由方案主排人。 */
    @Test
    void ordinarySchemeDoesNotApplyEntryPreference() {
        MaRunSpec ordinary = new MaRunSpec(8L, "scene", "场景", "ROUTER_PARALLEL",
                runtime("ROUTER_PARALLEL"), List.of(agentRow(KNOWLEDGE_ID, "knowledge", 1)),
                null, 99L, false);

        RouterTrialExecutor.RoutedTurn turn = executor.execute(parent(), ordinary, NAMED, NAMED, 7L, 5L, null, null);

        // 名单由方案主给出：普通方案不再按入口点名纠偏，也不再调判路由
        assertTrue(turn.summary().contains("知识问答"), turn.summary());
        verify(react, never()).judge(any(), any(), anyString(), any());
        verify(schemePlanCoordinator, times(1)).plan(any(), any(), any(), anyString(), anyString(),
                anyList(), anyLong(), anyLong(), any(), any(), any(), anyInt());
    }

    /**
     * 方案主桩：把本轮候选按方案顺序排成一份无依赖计划。
     *
     * @param candidates 本轮候选
     * @param userText   用户原文（作为每位成员的任务）
     * @return 合法计划结果
     */
    private static SchemePlanCoordinator.PlanOutcome planAll(List<Candidate> candidates, String userText) {
        List<MaPlanMember> members = new ArrayList<>();
        for (Candidate candidate : candidates) {
            String key = candidate.route() == null ? "" : candidate.route().getRouteKey();
            members.add(new MaPlanMember(key, RouterTexts.childLabel(candidate.agent()),
                    MaPlanMember.ROLE_WORK, userText, List.of()));
        }
        return new SchemePlanCoordinator.PlanOutcome(members, Map.of(), "{}");
    }

    /** 计划里的普通成员缺结论会停在这一位；窄测没有停等边界，桩里直接交出结论。 */
    private static void sealMemberConclusion() {
        MemberConclusionCapture capture = MemberConclusionCaptureHolder.current();
        if (capture != null) {
            capture.accept(MemberConclusion.of("已按职责处理"));
        }
    }

    private CapturedJudge captureJudge() {
        ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> user = ArgumentCaptor.forClass(String.class);
        verify(react, atLeastOnce()).judge(any(), prompt.capture(), user.capture(), any());
        return new CapturedJudge(prompt.getAllValues(), user.getAllValues());
    }

    private record CapturedJudge(List<String> prompts, List<String> users) {
    }

    private AgentDef parent() {
        AgentDef agent = new AgentDef();
        agent.setName("Router");
        agent.setRunMode(AgentRunMode.ROUTER.name());
        agent.setStatus(AgentStatus.ENABLED);
        return agent;
    }

    private MaRunSpec entry() {
        AgentRuntimeConfig config = runtime(AgentRuntimeConfig.TEMPLATE_ENTRY_ROUTER);
        MaRunSpec scheme = new MaRunSpec(SCHEME_ID, "enterprise", "企业综合台",
                "制度检索；报告起草", "ROUTER_PARALLEL", runtime("ROUTER_PARALLEL"),
                List.of(agentRow(POLICY_ID, "policy", 1), agentRow(REPORT_ID, "report", 2)),
                null, 99L, false, Map.of(), Map.of());
        return new MaRunSpec(1L, "entry", "Router", "对话入口", AgentRuntimeConfig.TEMPLATE_ENTRY_ROUTER,
                config, List.of(
                agentRow(ASSISTANT_ID, "reception_assistant", 1),
                agentRow(KNOWLEDGE_ID, "knowledge", 2),
                schemeRow()),
                null, 99L, true, Map.of(SCHEME_ID, scheme), Map.of());
    }

    private static AgentRuntimeConfig runtime(String template) {
        AgentRuntimeConfig config = AgentRuntimeConfig.parse("{}", AgentRunMode.ROUTER.name());
        config.setMaTemplate(template);
        return config;
    }

    private static MaCandidate agentRow(long agentId, String key, int sortNo) {
        MaCandidate item = new MaCandidate();
        item.setId(agentId + 1000);
        item.setMaId(1L);
        item.setAgentId(agentId);
        item.setRouteKey(key);
        item.setSortNo(sortNo);
        item.setEnabled(1);
        return item;
    }

    private static MaCandidate schemeRow() {
        MaCandidate item = new MaCandidate();
        item.setId(7000L);
        item.setMaId(1L);
        item.setTargetType(MaCandidate.TARGET_MA);
        item.setMaDefId(SCHEME_ID);
        item.setRouteKey("enterprise");
        item.setSortNo(3);
        item.setEnabled(1);
        return item;
    }

    private static AgentDef agent(long id, String name, String description) {
        AgentDef agent = new AgentDef();
        agent.setId(id);
        agent.setName(name);
        agent.setCode(name);
        agent.setDescription(description);
        agent.setRunMode(AgentRunMode.REACT.name());
        agent.setStatus(AgentStatus.ENABLED);
        agent.setAllowOrchestrated(1);
        return agent;
    }

    private static TrialTurn turn(String text) {
        TrialTurn turn = new TrialTurn();
        turn.setAssistantText(text);
        return turn;
    }
}
