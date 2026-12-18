package com.agenthub.runtime.application;

import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.agent.domain.model.AgentRunMode;
import com.agenthub.agent.domain.model.AgentRuntimeConfig;
import com.agenthub.agent.domain.model.AgentStatus;
import com.agenthub.agent.domain.model.MaCandidate;
import com.agenthub.agent.domain.repository.AgentDefRepository;
import com.agenthub.agent.domain.repository.AgentRouteRepository;
import com.agenthub.runtime.application.prompt.SystemPromptAssembler;
import com.agenthub.runtime.application.router.MaNestedContext;
import com.agenthub.runtime.application.router.RoutedTurn;
import com.agenthub.runtime.application.router.SchemePlanCoordinator;
import com.agenthub.runtime.domain.model.EffectiveLimits;
import com.agenthub.runtime.domain.model.MaRunSpec;
import com.agenthub.runtime.domain.model.TrialPlan;
import com.agenthub.runtime.domain.model.TrialTurn;
import com.agenthub.runtime.domain.service.limit.RuntimeLimitResolver;
import com.agenthub.runtime.infra.agentscope.ReActTrialExecutor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 刀4：意图说明单源 + 内置判路由指令。所属域：runtime。
 *
 * <p>只验证提示词组装与判路由结果映射，不起 Spring、不连库、不出站模型：
 * <ol>
 *   <li>提示词里的职责简介只来自 Agent 简介，不再读 ma_candidate.intent_desc；</li>
 *   <li>默认接待的提示词带内置【可用专家】/【调度规则】，兜底目标明确是接待助手；</li>
 *   <li>寒暄命中接待助手，业务描述命中对应专家（模型返回由 mock 给出，只验链路）；</li>
 *   <li>非默认接待方案不出现「接待助手」字样，避免误导其它编排。</li>
 * </ol>
 */
class ReceptionRoutingPromptTest {

    private static final long ASSISTANT_ID = 10L;
    private static final long ORDER_ID = 20L;

    private TrialBindingLoader loader;
    private AgentDefRepository agents;
    private ReActTrialExecutor react;
    private SystemPromptAssembler prompts;
    private RuntimeLimitResolver limitResolver;
    private TrialMemoryCoordinator memory;
    private PlanTrialExecutor planRunner;
    private SchemePlanCoordinator schemePlanCoordinator;
    private ThreadPoolTaskExecutor pool;
    private RouterTrialExecutor executor;

    private final EffectiveLimits limits = new EffectiveLimits(
            60_000L, 6, 10_000L, 1, 20, 10_000L, 20, 3, 4000);

    @BeforeEach
    void setUp() {
        AgentRouteRepository routes = mock(AgentRouteRepository.class);
        agents = mock(AgentDefRepository.class);
        loader = mock(TrialBindingLoader.class);
        react = mock(ReActTrialExecutor.class);
        prompts = mock(SystemPromptAssembler.class);
        limitResolver = mock(RuntimeLimitResolver.class);
        memory = mock(TrialMemoryCoordinator.class);
        planRunner = mock(PlanTrialExecutor.class);
        schemePlanCoordinator = mock(SchemePlanCoordinator.class);
        pool = new ThreadPoolTaskExecutor();
        pool.setCorePoolSize(2);
        pool.setMaxPoolSize(2);
        pool.setQueueCapacity(8);
        pool.initialize();
        // 入口以外的方案由方案主排人：本类只测入口提示词，注入规划器桩避免非入口用例落到「未装配」
        executor = new RouterTrialExecutor(routes, agents, loader, react, prompts, limitResolver, memory,
                planRunner, new ChildPlanApprovalRegistry(), pool, schemePlanCoordinator);

        when(limitResolver.resolve(any())).thenReturn(limits);
        when(prompts.build(any(), any())).thenReturn("");
        when(memory.recallDurable(any(), any())).thenReturn(new TrialMemoryCoordinator.Augmented("", List.of()));
        TrialPlan plan = new TrialPlan();
        plan.setLimits(limits);
        plan.setNotices(new ArrayList<>());
        when(loader.loadReact(any(), anyString(), any())).thenReturn(plan);
        when(loader.findRouterModel(anyLong())).thenReturn(Optional.empty());
        when(agents.findById(ASSISTANT_ID)).thenReturn(Optional.of(child(ASSISTANT_ID, "接待助手", "reception_assistant",
                "平台默认接待助手：寒暄、能力介绍，说不清先追问一句")));
        when(agents.findById(ORDER_ID)).thenReturn(Optional.of(child(ORDER_ID, "订单助手", "order",
                "查询订单、物流与退款进度")));
        when(react.execute(any(), anyString(), anyLong(), anyLong(), any())).thenReturn(turn("子答"));
    }

    @AfterEach
    void tearDown() {
        pool.shutdown();
    }

    /** 提示词里只出现 Agent 简介，不出现候选列里那份 intent_desc。 */
    @Test
    void judgePromptReadsAgentDescriptionInsteadOfCandidateIntentDesc() {
        when(react.judge(any(), any(), anyString(), any()))
                .thenReturn("[{\"route_key\":\"order\",\"sub_query\":\"查订单\"}]");

        executor.execute(parent(), receptionSpec(), "查一下我的订单", "查一下我的订单", 7L, 1L, null, null);

        String prompt = captureJudgePrompt();
        assertTrue(prompt.contains("查询订单、物流与退款进度"), prompt);
        // 候选行里写的是「意图order」，一旦它出现在提示词里就说明还在读 intent_desc
        assertFalse(prompt.contains("意图order"), prompt);
        assertFalse(prompt.contains("意图reception_assistant"), prompt);
    }

    /**
     * 内置结构：网关指令 + 可用专家 + 调度规则，且兜底点名「聊天机器人」。
     *
     * <p>文案已从「接待助手」收敛为「聊天机器人」（它只负责寒暄与无人能接时的闲聊）；
     * 这里钉住「键（聊天机器人「Agent 名」）」的完整形状，防止以后又改回规划选人的口吻。
     */
    @Test
    void receptionPromptHasBuiltInGatewayStructure() {
        when(react.judge(any(), any(), anyString(), any()))
                .thenReturn("[{\"route_key\":\"order\",\"sub_query\":\"查订单\"}]");

        executor.execute(parent(), receptionSpec(), "查一下我的订单", "查一下我的订单", 7L, 2L, null, null);

        String prompt = captureJudgePrompt();
        assertTrue(prompt.contains("调度网关"), prompt);
        assertTrue(prompt.contains("【可用专家】"), prompt);
        assertTrue(prompt.contains("【调度规则】"), prompt);
        // 只输出候选内的键 + 兜底派给聊天机器人
        assertTrue(prompt.contains("只能取自上面的【可用专家】"), prompt);
        assertTrue(prompt.contains("reception_assistant（聊天机器人「接待助手」）"), prompt);
        assertTrue(prompt.contains("不得指向名单外的 Agent、另一个 Router"), prompt);
    }

    /** 寒暄派给接待助手；业务描述派给对应专家（模型返回由 mock 给出）。 */
    @Test
    void greetingGoesToAssistantAndBusinessGoesToExpert() {
        when(react.judge(any(), any(), anyString(), any()))
                .thenReturn("[{\"route_key\":\"reception_assistant\",\"sub_query\":\"你好\"}]");
        RoutedTurn greeting = executor.execute(parent(), receptionSpec(),
                "你好", "你好", 7L, 3L, null, null);
        assertEquals(ASSISTANT_ID, greeting.sticky().agentId());

        when(react.judge(any(), any(), anyString(), any()))
                .thenReturn("[{\"route_key\":\"order\",\"sub_query\":\"我的包裹到哪了\"}]");
        RoutedTurn business = executor.execute(parent(), receptionSpec(),
                "我的包裹到哪了", "我的包裹到哪了", 7L, 4L, null, null);
        assertEquals(ORDER_ID, business.sticky().agentId());
        assertTrue(business.turn().getAssistantText().contains("子答"));
    }

    /**
     * 入口以外的方案不出现接待口径：判路由兜底文案按「首位候选」表述。
     *
     * <p>这条锁的是判路由兜底文案，本次口径变化没有改它。当前功能里：
     * <ul>
     *   <li>根层非入口方案一律由方案主排计划，不再调判路由，所以这条文案在根层不会出现；</li>
     *   <li>入口行在库里一定是平台默认接待（默认位只能落在入口行上，入口行也不允许取消默认），
     *       因此不能用「入口模板 + 非默认接待」来构造这条口径；</li>
     *   <li>判路由仍在「入口以外的方案处于不可直接排计划的层级」时调用（嵌套一层且外层派了多位），
     *       这里按这个真实层级进入，断言与改前逐字一致。</li>
     * </ul>
     */
    @Test
    void nonReceptionSchemeDoesNotMentionReceptionAssistant() {
        when(react.judge(any(), any(), anyString(), any()))
                .thenReturn("[{\"route_key\":\"order\",\"sub_query\":\"查订单\"}]");

        // 嵌套一层：外层这一层派了多位，内层不进计划层，仍按判路由选人
        MaNestedContext.enter("entry");
        try {
            executor.execute(parent(), ordinarySpec(), "这个怎么处理", "这个怎么处理", 7L, 5L, null, null);
        } finally {
            MaNestedContext.exit();
        }

        String prompt = captureJudgePrompt();
        // 兜底文案按「首位候选」表述，而不是「接待助手」
        assertTrue(prompt.contains("，首位候选）"), prompt);
        assertFalse(prompt.contains("（接待助手）"), prompt);
    }

    private String captureJudgePrompt() {
        ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
        verify(react).judge(any(), prompt.capture(), anyString(), any());
        return prompt.getValue();
    }

    /** 虚拟根的只读壳：与 TrialRunAppService 合成的形状一致（id 为空）。 */
    private AgentDef parent() {
        AgentDef agent = new AgentDef();
        agent.setName("默认接待");
        agent.setRunMode(AgentRunMode.ROUTER.name());
        agent.setStatus(AgentStatus.ENABLED);
        return agent;
    }

    private AgentDef child(Long id, String name, String code, String description) {
        AgentDef agent = new AgentDef();
        agent.setId(id);
        agent.setName(name);
        agent.setCode(code);
        agent.setDescription(description);
        agent.setRunMode(AgentRunMode.REACT.name());
        agent.setStatus(AgentStatus.ENABLED);
        agent.setAllowOrchestrated(1);
        return agent;
    }

    /** 默认接待方案：入口行 + 第一条候选是接待助手，与库里的入口行一致。 */
    private MaRunSpec receptionSpec() {
        return spec(true);
    }

    /**
     * 普通方案（入口以外的场景方案）：模板是意图路由分发，不是平台默认接待。
     *
     * <p>根层这类方案由方案主排计划、不调判路由；本条用例把它放在嵌套一层（外层派了多位）的真实层级上，
     * 那里仍按判路由选人，兜底文案才可能出现。
     */
    private MaRunSpec ordinarySpec() {
        AgentRuntimeConfig runtime = AgentRuntimeConfig.parse("{}", AgentRunMode.ROUTER.name());
        runtime.setMaTemplate(AgentRuntimeConfig.TEMPLATE_ROUTER_PARALLEL);
        return new MaRunSpec(8L, "scene", "场景方案", "场景说明", AgentRuntimeConfig.TEMPLATE_ROUTER_PARALLEL,
                runtime, candidates(), null, 99L, false);
    }

    private MaRunSpec spec(boolean receptionDefault) {
        AgentRuntimeConfig runtime = AgentRuntimeConfig.parse("{}", AgentRunMode.ROUTER.name());
        runtime.setMaTemplate(AgentRuntimeConfig.TEMPLATE_ENTRY_ROUTER);
        return new MaRunSpec(5L, "reception_default", "默认接待", AgentRuntimeConfig.TEMPLATE_ENTRY_ROUTER,
                runtime, candidates(), null, 99L, receptionDefault);
    }

    /** 两条候选：接待助手在首位，订单助手第二，顺序与库里默认接待一致。 */
    private List<MaCandidate> candidates() {
        return List.of(
                candidate(ASSISTANT_ID, "reception_assistant", 1),
                candidate(ORDER_ID, "order", 2));
    }

    private MaCandidate candidate(Long agentId, String key, int sortNo) {
        MaCandidate item = new MaCandidate();
        item.setId(agentId + 1000);
        item.setMaId(5L);
        item.setAgentId(agentId);
        item.setRouteKey(key);
        // 故意与 Agent 简介不同：提示词里出现它说明还在读旧列
        item.setIntentDesc("意图" + key);
        item.setSortNo(sortNo);
        item.setEnabled(1);
        return item;
    }

    private TrialTurn turn(String text) {
        TrialTurn turn = new TrialTurn();
        turn.setAssistantText(text);
        return turn;
    }
}
