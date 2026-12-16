package com.agenthub.runtime.application;

import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.agent.domain.model.AgentRoute;
import com.agenthub.agent.domain.model.AgentRunMode;
import com.agenthub.agent.domain.model.AgentRuntimeConfig;
import com.agenthub.agent.domain.model.AgentStatus;
import com.agenthub.agent.domain.model.MaCandidate;
import com.agenthub.agent.domain.repository.AgentDefRepository;
import com.agenthub.agent.domain.repository.AgentRouteRepository;
import com.agenthub.runtime.application.prompt.SystemPromptAssembler;
import com.agenthub.runtime.application.router.ChildOutcome;
import com.agenthub.runtime.application.router.MaPauseSignal;
import com.agenthub.runtime.application.router.MaRoundPlanJournal;
import com.agenthub.runtime.application.router.Candidate;
import com.agenthub.runtime.application.router.RoutedIntent;
import com.agenthub.runtime.application.router.SchemePlanCoordinator;
import com.agenthub.runtime.application.router.SchemePlanRoster;
import com.agenthub.runtime.application.router.RouterTexts;
import com.agenthub.runtime.domain.model.AgentChoice;
import com.agenthub.runtime.domain.model.EffectiveLimits;
import com.agenthub.runtime.domain.model.EventType;
import com.agenthub.runtime.domain.model.GateResultCapture;
import com.agenthub.runtime.domain.model.MaGateResult;
import com.agenthub.runtime.domain.model.MemberConclusion;
import com.agenthub.runtime.domain.model.MemberConclusionCapture;
import com.agenthub.runtime.domain.model.MaPauseMember;
import com.agenthub.runtime.domain.model.MaPauseSnapshot;
import com.agenthub.runtime.domain.model.MaDynamicAddPending;
import com.agenthub.runtime.domain.model.MaPlanCursor;
import com.agenthub.runtime.domain.model.MaPlanGate;
import com.agenthub.runtime.domain.model.MaPlanMember;
import com.agenthub.runtime.domain.model.MaRunSpec;
import com.agenthub.runtime.domain.model.ParticipantView;
import com.agenthub.runtime.domain.model.PlanState;
import com.agenthub.runtime.domain.model.PlanView;
import com.agenthub.runtime.domain.model.StepState;
import com.agenthub.runtime.domain.model.StepView;
import com.agenthub.runtime.domain.model.TrialPlan;
import com.agenthub.runtime.domain.model.TrialTurn;
import com.agenthub.runtime.domain.service.ChoiceCaptureHolder;
import com.agenthub.runtime.domain.service.GateResultCaptureHolder;
import com.agenthub.runtime.domain.service.MemberConclusionCaptureHolder;
import com.agenthub.runtime.domain.service.LeafChoiceHolder;
import com.agenthub.runtime.domain.service.PlanJson;
import com.agenthub.runtime.domain.service.limit.RuntimeLimitResolver;
import com.agenthub.runtime.domain.service.TrialFailure;
import com.agenthub.runtime.domain.service.TrialProgress;
import com.agenthub.runtime.infra.agentscope.ReActTrialExecutor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 路由后串行（ROUTER_THEN_SEQUENCE）真执行窄测。所属域：runtime。
 *
 * <p>只 mock 外部协作者（库、装配、ReAct、记忆、限制），跑真实分支：
 * JUDGE 契约不变 / 执行顺序＝判定数组序 / 前置摘要硬顶复用 / 超上限跳过 /
 * 判路由失败即整次 FAIL / 部分失败继续 / 与并行模板的回归对照。
 * 不起 Spring，不连库，不出站模型。
 */
class RouterThenSequenceRouterTrialExecutorTest {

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
        // 方案主规划：缺省把本轮候选按方案顺序排成一份无依赖计划，单测不依赖真实模型
        when(schemePlanCoordinator.plan(any(), any(), any(), anyString(), anyString(), anyList(), anyLong(),
                anyLong(), any(), any(), any(), anyInt())).thenAnswer(inv -> planAll(inv.getArgument(5),
                inv.getArgument(3)));
        // 与真实装配对齐：每个子 Agent 一份计划，带自己的 agentId（闸门结论要用它认人）
        when(loader.loadReact(any(), anyString(), any())).thenAnswer(inv -> planFor(inv.getArgument(0)));
        // 可停等串行链会走四参重载（带选项说明）；不桩它会装配出 null，子执行被压成失败段
        when(loader.loadReact(any(), anyString(), any(), anyBoolean())).thenAnswer(inv -> planFor(inv.getArgument(0)));
    }

    /**
     * 造一份带 Agent 身份的子计划。
     *
     * @param agent 子 Agent 定义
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
     * 方案主桩：把本轮候选按方案顺序排成无依赖计划，闸门按成员角色生成回修声明。
     *
     * <p>单测不依赖真实模型；具体排列由各用例的候选顺序决定。
     *
     * @param candidates 本轮候选
     * @param userText   用户原文（作为每位成员的任务）
     * @return 合法计划结果
     */
    private static SchemePlanCoordinator.PlanOutcome planAll(List<Candidate> candidates, String userText) {
        List<MaPlanMember> members = new ArrayList<>();
        List<RoutedIntent> planIntents = new ArrayList<>();
        for (Candidate candidate : candidates) {
            String key = candidate.route() == null ? "" : candidate.route().getRouteKey();
            members.add(new MaPlanMember(key, RouterTexts.childLabel(candidate.agent()),
                    SchemePlanRoster.isGate(candidate) ? MaPlanMember.ROLE_GATE : MaPlanMember.ROLE_WORK,
                    userText, List.of()));
            planIntents.add(new RoutedIntent(candidate, userText, "", null));
        }
        Map<String, String> targets = new java.util.LinkedHashMap<>();
        for (com.agenthub.runtime.domain.model.MaPlanGate gate : SchemePlanRoster.gatesOf(planIntents)) {
            targets.put(gate.gateKey(), gate.reworkToKey());
        }
        return new SchemePlanCoordinator.PlanOutcome(members, targets, "{}");
    }

    /**
     * 方案主桩（闸门依赖版）：在 {@link #planAll} 基础上给闸门补上「等待它交回的交付者」。
     *
     * <p>真实方案里检查等交付完成后才上场；无依赖计划会让屏障先跑，回修时交付者才第一次上场。
     * 这里只为测「同一成员第二次上场」的用例补依赖，不改名单、不改闸门声明。
     *
     * @param candidates 本轮候选
     * @param userText   用户原文（作为每位成员的任务）
     * @return 闸门排在交付者之后的合法计划结果
     */
    private static SchemePlanCoordinator.PlanOutcome planGateAfterDeliverer(List<Candidate> candidates,
                                                                            String userText) {
        SchemePlanCoordinator.PlanOutcome base = planAll(candidates, userText);
        List<MaPlanMember> members = new ArrayList<>(base.members().size());
        for (MaPlanMember member : base.members()) {
            String deliverer = base.gateTargets().get(member.key());
            members.add(deliverer == null || deliverer.isBlank() ? member
                    : new MaPlanMember(member.key(), member.title(), member.role(), member.task(),
                    List.of(deliverer), member.barrier()));
        }
        return new SchemePlanCoordinator.PlanOutcome(members, base.gateTargets(), base.raw());
    }

    /**
     * 方案主桩（指定名单版）：按给定 route_key 顺序排一份无依赖计划。
     *
     * <p>用于锁「名单由方案主决定」的用例：平台只按计划派工，不再按问句名称推算条数。
     *
     * @param keys     本轮计划成员 route_key（顺序即执行顺序）
     * @param userText 用户原文（作为每位成员的任务）
     * @return 合法计划结果
     */
    private static SchemePlanCoordinator.PlanOutcome plannedOutcome(List<String> keys, String userText) {
        List<MaPlanMember> members = new ArrayList<>(keys.size());
        for (String key : keys) {
            members.add(new MaPlanMember(key, key, MaPlanMember.ROLE_WORK, userText, List.of()));
        }
        return new SchemePlanCoordinator.PlanOutcome(members, Map.of(), "{}");
    }

    /**
     * 方案主桩（串行链版）：每位依赖前一位，锁「按计划顺序交接前置结论」。
     *
     * @param keys     本轮计划成员 route_key（顺序即执行顺序）
     * @param userText 用户原文（作为每位成员的任务）
     * @return 合法计划结果
     */
    private static SchemePlanCoordinator.PlanOutcome plannedChain(List<String> keys, String userText) {
        List<MaPlanMember> members = new ArrayList<>(keys.size());
        String previous = null;
        for (String key : keys) {
            members.add(new MaPlanMember(key, key, MaPlanMember.ROLE_WORK, userText,
                    previous == null ? List.of() : List.of(previous)));
            previous = key;
        }
        return new SchemePlanCoordinator.PlanOutcome(members, Map.of(), "{}");
    }

    @AfterEach
    void tearDown() {
        pool.shutdown();
    }

    /**
     * 模型先选出人，再按执行顺序接力。sort_order 相同时按 route_key，不跟判定数组把 b 排到 a 前面。
     * 后一步吃「本步子问 + 前置成文结论」。
     */
    @Test
    void executionOrderDrivesSerialHandoffNotJudgeArray() {
        AgentDef parent = parent("{\"maTemplate\":\"ROUTER_THEN_SEQUENCE\",\"answerMode\":\"CONCAT\","
                + "\"multiIntentEnabled\":true,\"maxRouteChildren\":3}");
        givenChildren(parent, "a", "b");
        when(loader.findRouterModel(1L)).thenReturn(Optional.of(9L));
        // 两条执行顺序相同；判路由把 b 放在数组前面。接力必须仍是 a → b
        when(react.judge(any(), anyString(), anyString(), any())).thenReturn(
                "[{\"route_key\":\"b\",\"sub_query\":\"子问B\"},{\"route_key\":\"a\",\"sub_query\":\"子问A\"}]");
        when(react.execute(any(), anyString(), anyLong(), anyLong(), any())).thenReturn(
                turn("第一步答案"), turn("第二步答案"));

        RouterTrialExecutor.RoutedTurn routed = executor.execute(parent, "用户原问", 7L, 41L);

        // 判路由必调且只调一次：本模板不允许「跳过 JUDGE」
        verify(react, times(1)).judge(any(), any(), any(), any());
        ArgumentCaptor<String> texts = ArgumentCaptor.forClass(String.class);
        verify(react, times(2)).execute(any(), texts.capture(), anyLong(), anyLong(), any());

        // 第一步＝子问A（执行顺序）；第二步＝子问B + 前置结论（含第一步终答）
        assertEquals("子问A", texts.getAllValues().get(0));
        String second = texts.getAllValues().get(1);
        assertTrue(second.contains("子问B"), second);
        assertTrue(second.contains("【前置专家结论】"), second);
        assertTrue(second.contains("第一步答案"), second);
        // 本步问题基座是判路由切好的子问，不是整段合问
        assertTrue(second.contains("本轮问题：\n子问B"), second);
        assertTrue(!second.contains("本轮问题：\n用户原问"), second);

        // 终答按执行顺序拼接：先 a 后 b
        String answer = routed.turn().getAssistantText();
        assertTrue(answer.indexOf("第一步答案") < answer.indexOf("第二步答案"), answer);
        assertEquals(2, routed.segments().size());
    }

    /**
     * 显式 ISOLATED 也不能切断串行交接：第二步仍能看到第一步的成文结论。
     */
    @Test
    void explicitIsolatedStillHandsOffPreviousConclusion() {
        AgentDef parent = parent("{\"maTemplate\":\"ROUTER_THEN_SEQUENCE\",\"answerMode\":\"CONCAT\","
                + "\"maContextPolicy\":\"ISOLATED\",\"multiIntentEnabled\":true}");
        givenChildren(parent, "a", "b");
        when(loader.findRouterModel(1L)).thenReturn(Optional.of(9L));
        when(react.judge(any(), anyString(), anyString(), any())).thenReturn(
                "[{\"route_key\":\"a\",\"sub_query\":\"子问A\"},{\"route_key\":\"b\",\"sub_query\":\"子问B\"}]");
        when(react.execute(any(), anyString(), anyLong(), anyLong(), any())).thenReturn(
                turn("甲的结论"), turn("乙"));

        executor.execute(parent, "用户原问", 7L, 42L);

        ArgumentCaptor<String> texts = ArgumentCaptor.forClass(String.class);
        verify(react, times(2)).execute(any(), texts.capture(), anyLong(), anyLong(), any());
        assertEquals("子问A", texts.getAllValues().get(0));
        String second = texts.getAllValues().get(1);
        assertTrue(second.contains("子问B"), second);
        assertTrue(second.contains("【前置专家结论】"), second);
        assertTrue(second.contains("甲的结论"), second);
        // 交接的是成文结论，不带 route_key
        assertTrue(!second.contains("route_key"), second);
    }

    /**
     * 判定条数 > maxRouteChildren：只跑判定序前 N，其余标「已跳过」并进终答。
     */
    @Test
    void excessJudgedStepsAreSkippedByQuota() {
        AgentDef parent = parent("{\"maTemplate\":\"ROUTER_THEN_SEQUENCE\",\"answerMode\":\"CONCAT\","
                + "\"multiIntentEnabled\":true,\"maxRouteChildren\":2}");
        givenChildren(parent, "a", "b", "c");
        when(loader.findRouterModel(1L)).thenReturn(Optional.of(9L));
        // 模型忽略「最多 2 项」的约束，回了 3 项：第 3 项必须标已跳过，不能静默消失
        when(react.judge(any(), anyString(), anyString(), any())).thenReturn(
                "[{\"route_key\":\"a\",\"sub_query\":\"子问A\"},"
                        + "{\"route_key\":\"b\",\"sub_query\":\"子问B\"},"
                        + "{\"route_key\":\"c\",\"sub_query\":\"子问C\"}]");
        when(react.execute(any(), anyString(), anyLong(), anyLong(), any())).thenReturn(
                turn("甲"), turn("乙"));

        RouterTrialExecutor.RoutedTurn routed = executor.execute(parent, "用户原问", 7L, 43L);

        verify(react, times(2)).execute(any(), anyString(), anyLong(), anyLong(), any());
        assertTrue(routed.turn().getAssistantText().contains("（已跳过）"),
                routed.turn().getAssistantText());
        assertEquals(3, routed.segments().size());
    }

    /**
     * 部分失败：失败步脱敏占位，后续步仍继续（与固定串行同纪律）。
     */
    @Test
    void partialFailureContinuesToNextStep() {
        AgentDef parent = parent("{\"maTemplate\":\"ROUTER_THEN_SEQUENCE\",\"answerMode\":\"CONCAT\","
                + "\"multiIntentEnabled\":true}");
        givenChildren(parent, "a", "b");
        when(loader.findRouterModel(1L)).thenReturn(Optional.of(9L));
        when(react.judge(any(), anyString(), anyString(), any())).thenReturn(
                "[{\"route_key\":\"a\",\"sub_query\":\"子问A\"},{\"route_key\":\"b\",\"sub_query\":\"子问B\"}]");
        when(react.execute(any(), anyString(), anyLong(), anyLong(), any()))
                .thenThrow(new RuntimeException("模型炸了"))
                .thenReturn(turn("第二步答案"));

        RouterTrialExecutor.RoutedTurn routed = executor.execute(parent, "用户原问", 7L, 44L);

        ArgumentCaptor<String> texts = ArgumentCaptor.forClass(String.class);
        verify(react, times(2)).execute(any(), texts.capture(), anyLong(), anyLong(), any());
        // 失败步的异常原文不进下一步，只给中文占位
        String second = texts.getAllValues().get(1);
        assertTrue(second.contains("（该步未完成）"), second);
        assertTrue(!second.contains("模型炸了"), second);

        String answer = routed.turn().getAssistantText();
        assertTrue(answer.contains("（执行失败）"), answer);
        assertTrue(answer.contains("第二步答案"), answer);
    }

    /**
     * 判路由失败：整次 FAIL，绝不拿第一条候选兜底。
     */
    @Test
    void judgeEmptyFailsInsteadOfFallingBack() {
        AgentDef parent = parent("{\"maTemplate\":\"ROUTER_THEN_SEQUENCE\",\"multiIntentEnabled\":true}");
        givenChildren(parent, "a", "b");
        when(loader.findRouterModel(1L)).thenReturn(Optional.of(9L));
        when(react.judge(any(), anyString(), anyString(), any())).thenReturn("[]");

        TrialFailure failure = assertThrows(TrialFailure.class,
                () -> executor.execute(parent, "用户原问", 7L, 45L));
        assertTrue(failure.getMessage().contains("判路由失败"), failure.getMessage());
        // 没有可用判定就不该有任何子被拉起来跑
        verify(react, never()).execute(any(), anyString(), anyLong(), anyLong(), any());
    }

    /**
     * 父 Agent 没绑路由模型：判路由无从谈起，整次 FAIL 并给可操作中文。
     */
    @Test
    void missingRouterModelFailsInChinese() {
        AgentDef parent = parent("{\"maTemplate\":\"ROUTER_THEN_SEQUENCE\"}");
        givenChildren(parent, "a");
        when(loader.findRouterModel(1L)).thenReturn(Optional.empty());

        TrialFailure failure = assertThrows(TrialFailure.class,
                () -> executor.execute(parent, "用户原问", 7L, 46L));
        assertTrue(failure.getMessage().contains("未绑定"), failure.getMessage());
        assertTrue(failure.getMessage().contains("判路由"), failure.getMessage());
    }

    /**
     * 零可用候选：本模板没有「无判路由兜底」，必须中文 FAIL。
     */
    @Test
    void zeroCandidatesFailsInChinese() {
        AgentDef parent = parent("{\"maTemplate\":\"ROUTER_THEN_SEQUENCE\"}");
        when(routes.listByParentId(1L)).thenReturn(List.of());

        TrialFailure failure = assertThrows(TrialFailure.class,
                () -> executor.execute(parent, "用户原问", 7L, 47L));
        assertTrue(failure.getMessage().contains("路由后串行没有可用的子 Agent"), failure.getMessage());
    }

    /**
     * 回归：ROUTER_PARALLEL 仍按各自子问并行派发，不会被串行摘要污染。
     */
    @Test
    void routerParallelRegressionKeepsIsolatedSubQueries() {
        AgentDef parent = parent("{\"maTemplate\":\"ROUTER_PARALLEL\",\"multiIntentEnabled\":true,"
                + "\"answerMode\":\"CONCAT\"}");
        givenChildren(parent, "a", "b");
        when(loader.findRouterModel(1L)).thenReturn(Optional.of(9L));
        when(react.judge(any(), anyString(), anyString(), any())).thenReturn(
                "[{\"route_key\":\"a\",\"sub_query\":\"子问A\"},{\"route_key\":\"b\",\"sub_query\":\"子问B\"}]");
        when(react.execute(any(), anyString(), anyLong(), anyLong(), any())).thenReturn(
                turn("甲"), turn("乙"));

        executor.execute(parent, "用户原问", 7L, 48L);

        ArgumentCaptor<String> texts = ArgumentCaptor.forClass(String.class);
        verify(react, times(2)).execute(any(), texts.capture(), anyLong(), anyLong(), any());
        // 并行路径的子只吃自己的 sub_query（并发消费顺序不定，这里按集合比对），
        // 且绝不出现串行摘要区——证明新模板没有把 ROUTER_PARALLEL 改坏
        List<String> sent = new ArrayList<>(texts.getAllValues());
        sent.sort(String::compareTo);
        assertEquals(List.of("子问A", "子问B"), sent);
        assertTrue(texts.getAllValues().stream().noneMatch(text -> text.contains("【前置专家结论】")));
    }

    /**
     * 回归：FIXED_SEQUENCE 仍跳过判路由（模板分支没有被新增模板带偏）。
     */
    @Test
    void fixedSequenceRegressionStillSkipsJudge() {
        AgentDef parent = parent("{\"maTemplate\":\"FIXED_SEQUENCE\",\"answerMode\":\"CONCAT\"}");
        givenChildren(parent, "a");
        when(react.execute(any(), anyString(), anyLong(), anyLong(), any())).thenReturn(turn("答"));

        executor.execute(parent, "用户原问", 7L, 49L);

        verify(react, never()).judge(any(), any(), any(), any());
        verify(loader, never()).findRouterModel(any());
    }

    /**
     * 入口以外的方案由方案主排人：名单里有两位，就派两位，且不再问判路由模型。
     *
     * <p>旧口径是「问句打中谁就派谁」的规则覆盖；现在名单由方案主给出，平台只按计划派工。
     * 这条锁住：判路由模型一次都不调，第二位拿到的是本步子问 + 前置结论。
     */
    @Test
    void plannedMembersDispatchBothPolicyAndWriterWithoutJudge() {
        AgentDef parent = null;
        MaRunSpec spec = coveringSpec("ROUTER_THEN_SEQUENCE");
        String question = "请综合台根据公司制度整理知识要点，并起草一份报告";
        // 方案主给出的名单：制度检索 → 报告撰写；平台不再按名称决定条数
        when(schemePlanCoordinator.plan(any(), any(), any(), anyString(), anyString(), anyList(), anyLong(),
                anyLong(), any(), any(), any(), anyInt()))
                .thenReturn(plannedChain(List.of("MA_KB_Policy", "MA_Report_Writer"), question));
        stubGatePass(-1L, "制度要点", "报告正文");

        executor.execute(parent, spec, question, question, 7L, 51L, null);

        // 名单两位就派两位，顺序按计划：制度知识专家在报告撰写专家之前
        ArgumentCaptor<String> texts = ArgumentCaptor.forClass(String.class);
        verify(react, times(2)).execute(any(), texts.capture(), anyLong(), anyLong(), any());
        verify(react, never()).judge(any(), any(), any(), any());
        assertTrue(texts.getAllValues().get(0).contains("公司制度"), texts.getAllValues().get(0));
        // 第二位拿到的是同一条整句 + 前置结论
        String second = texts.getAllValues().get(1);
        assertTrue(second.contains("公司制度"), second);
        assertTrue(second.contains("【前置专家结论】"), second);
    }

    /**
     * 方案主只排了一位时也只派这一位，不把候选池里的其它成员带上，也不再问模型。
     */
    @Test
    void plannedMemberDispatchSingleWithoutJudge() {
        AgentDef parent = null;
        MaRunSpec spec = coveringSpec("ROUTER_THEN_SEQUENCE");
        String question = "查询下退款制度";
        when(schemePlanCoordinator.plan(any(), any(), any(), anyString(), anyString(), anyList(), anyLong(),
                anyLong(), any(), any(), any(), anyInt()))
                .thenReturn(plannedOutcome(List.of("MA_KB_Policy"), question));
        stubGatePass(-1L, "答");

        executor.execute(parent, spec, question, question, 7L, 52L, null);

        // 只剩制度知识专家一位：报告撰写专家、退款客服专家都不该被带上
        ArgumentCaptor<TrialPlan> plans = ArgumentCaptor.forClass(TrialPlan.class);
        verify(react, times(1)).execute(plans.capture(), anyString(), anyLong(), anyLong(), any());
        assertEquals("制度知识专家", plans.getValue().getAgentName());
        verify(react, never()).judge(any(), any(), any(), any());
    }

    /**
     * 一位都没被规则打中也不影响排人：入口以外一律由方案主写名单，不再回落判路由模型。
     */
    @Test
    void uncoveredQuestionStillPlannedBySchemeMain() {
        AgentDef parent = null;
        MaRunSpec spec = coveringSpec("ROUTER_THEN_SEQUENCE");
        String question = "你好";
        when(schemePlanCoordinator.plan(any(), any(), any(), anyString(), anyString(), anyList(), anyLong(),
                anyLong(), any(), any(), any(), anyInt()))
                .thenReturn(plannedOutcome(List.of("MA_Report_Writer"), question));
        stubGatePass(-1L, "答");

        executor.execute(parent, spec, question, question, 7L, 53L, null);

        verify(react, never()).judge(any(), any(), any(), any());
        verify(react, times(1)).execute(any(), anyString(), anyLong(), anyLong(), any());
    }

    /**
     * 候选里的目标方案外壳不会被平台按名称带上名单：名单只认方案主写进来的成员。
     */
    @Test
    void delegatedTargetNeverJoinsRosterByName() {
        AgentDef parent = null;
        MaRunSpec spec = coveringSpec("ROUTER_THEN_SEQUENCE");
        String question = "查询下退款制度";
        // 目标方案外壳即使名字里带「退款」，也不该成为名单成员
        AgentDef shell = new AgentDef();
        shell.setName("退款制度查询方案");
        shell.setCode("refund_scheme");
        shell.setStatus(AgentStatus.ENABLED);
        MaRunSpec target = new MaRunSpec(99L, "refund_scheme", "退款制度查询方案", "说明",
                AgentRuntimeConfig.TEMPLATE_ROUTER_PARALLEL,
                AgentRuntimeConfig.parse("{}", AgentRunMode.ROUTER.name()), List.of(), null, null, false);
        MaCandidate maRow = new MaCandidate();
        maRow.setId(9999L);
        maRow.setMaId(spec.maId());
        maRow.setTargetType(MaCandidate.TARGET_MA);
        maRow.setMaDefId(99L);
        maRow.setRouteKey("refund_scheme");
        maRow.setEnabled(AgentStatus.ENABLED);
        List<MaCandidate> rows = new ArrayList<>(spec.candidates());
        rows.add(maRow);
        MaRunSpec withTarget = new MaRunSpec(spec.maId(), spec.code(), spec.name(), spec.description(),
                spec.template(), spec.runtime(), rows, null, spec.judgeModelInstanceId(), false,
                java.util.Map.of(99L, target), java.util.Map.of());
        when(schemePlanCoordinator.plan(any(), any(), any(), anyString(), anyString(), anyList(), anyLong(),
                anyLong(), any(), any(), any(), anyInt()))
                .thenReturn(plannedOutcome(List.of("MA_KB_Policy"), question));
        stubGatePass(-1L, "答");

        executor.execute(parent, withTarget, question, question, 7L, 54L, null);

        // 只有制度知识专家被派出：目标方案没有被带进名单
        ArgumentCaptor<TrialPlan> plans = ArgumentCaptor.forClass(TrialPlan.class);
        verify(react, times(1)).execute(plans.capture(), anyString(), anyLong(), anyLong(), any());
        assertEquals("制度知识专家", plans.getValue().getAgentName());
        verify(react, never()).judge(any(), any(), any(), any());
    }

    /**
     * 业务方案开启本轮计划：名单定稿后先落 EXECUTING 计划卡，再按顺序派工；
     * 成员只能是候选 route_key，刷新回读能拿到光标与轮次，且绝不出现 PENDING。
     */
    @Test
    void businessSchemeWritesRoundPlanBeforeDispatch() {
        MaRunSpec spec = roundPlanSpec(true, false);
        when(react.judge(any(), any(), anyString(), any())).thenReturn(
                "[{\"route_key\":\"game_implement\",\"sub_query\":\"实现游戏\"},"
                        + "{\"route_key\":\"play_review\",\"sub_query\":\"点评游戏\"}]");
        stubGatePass(62L, "可玩版本", "点评完成");
        TrialProgress progress = mock(TrialProgress.class);
        MaRoundPlanJournal.begin();
        List<com.agenthub.runtime.application.PlanProgressRecorder.Frame> persisted;
        try {
            executor.execute(null, spec, "做一个猜数字小游戏", "做一个猜数字小游戏", 7L, 61L, progress);
        } finally {
            persisted = MaRoundPlanJournal.drain();
            MaRoundPlanJournal.clear();
        }
        // 落库旁路必须收到计划与步骤帧，否则刷新后计划卡就没了
        assertTrue(persisted.stream().anyMatch(frame -> frame.type() == EventType.PLAN));
        assertTrue(persisted.stream().anyMatch(frame -> frame.type() == EventType.STEP));

        ArgumentCaptor<PlanView> plans = ArgumentCaptor.forClass(PlanView.class);
        verify(progress, atLeastOnce()).plan(plans.capture());
        PlanView first = plans.getAllValues().get(0);
        assertNotNull(first.maPlan(), "业务方案必须带本轮计划模型");
        assertEquals(PlanState.EXECUTING, first.state());
        // 配置了检查角色：交付者之后的检查即使没被路由命中，也要按方案顺序进名单
        assertEquals(List.of("game_implement", "game_experience_check", "play_review"),
                first.maPlan().members().stream().map(member -> member.key()).toList());
        assertEquals(MaPlanMember.ROLE_GATE, first.maPlan().members().get(1).role());
        // 成员来自候选 route_key，不从平台任意拉人
        assertTrue(spec.candidates().stream()
                .anyMatch(row -> "game_implement".equals(row.getRouteKey())));
        // 方案计划绝不以「待批准」起手，状态推进沿用同一个 planId（前端原位更新一张卡）
        assertTrue(plans.getAllValues().stream().noneMatch(plan -> plan.state() == PlanState.PENDING));
        assertEquals(1, plans.getAllValues().stream().map(PlanView::planId).distinct().count());

        PlanView last = plans.getAllValues().get(plans.getAllValues().size() - 1);
        assertEquals(PlanState.DONE, last.state());
        assertEquals(MaPlanCursor.STATE_DONE, last.maPlan().cursor().state());
        assertEquals(3, last.maPlan().cursor().stepIndex());
        // 落库正文回读 = 刷新后还能看到第几步 / 第几轮
        PlanView reread = PlanJson.parsePlan(PlanJson.planPayload(last)).orElseThrow();
        assertEquals(3, reread.maPlan().cursor().stepIndex());
        assertEquals(1, reread.maPlan().cursor().round());

        ArgumentCaptor<StepView> steps = ArgumentCaptor.forClass(StepView.class);
        verify(progress, atLeastOnce()).step(steps.capture());
        List<StepView> rows = steps.getAllValues();
        // 同一步的 RUNNING / DONE 共用同一派工身份；轮次从 1 开始
        StepView running = rows.stream()
                .filter(row -> row.seq() == 1 && row.state() == StepState.RUNNING).findFirst().orElseThrow();
        StepView done = rows.stream()
                .filter(row -> row.seq() == 1 && row.state() == StepState.DONE).findFirst().orElseThrow();
        assertEquals(running.dispatchId(), done.dispatchId());
        assertEquals(first.maPlan().planId() + "#1@1", done.dispatchId());
        assertEquals("game_implement", done.memberKey());
        assertEquals(1, done.round());
        assertEquals("game_implement", first.maPlan().cursor().currentKey());
    }

    /**
     * 方案主规划阶段的思考要随方案段落库：直播时在方案块，刷新 / 停等续跑时仍在，
     * 不能只闪一下就丢。
     */
    @Test
    void planReasoningIsKeptForSchemeThinking() {
        MaRunSpec spec = roundPlanSpec(true, false);
        when(schemePlanCoordinator.plan(any(), any(), any(), anyString(), anyString(), anyList(), anyLong(),
                anyLong(), any(), any(), any(), anyInt())).thenAnswer(inv -> {
            TrialProgress sink = inv.getArgument(10);
            sink.phase("reasoning");
            sink.reasoning("先看候选：先问实现语言，再设计，再实现");
            return planAll(inv.getArgument(5), inv.getArgument(3));
        });
        stubGatePass(62L, "可玩版本", "点评完成");
        // 直播用 mock 接一格，证明思考既进了本轮暂存、也照常流给页面
        TrialProgress progress = mock(TrialProgress.class);

        RouterTrialExecutor.RoutedTurn routed;
        MaRoundPlanJournal.begin();
        try {
            routed = executor.execute(null, spec, "做个五子棋", "做个五子棋", 7L, 62L, progress);
        } finally {
            MaRoundPlanJournal.clear();
        }

        // 嵌套方案会把它当成分流推理写在自己的段落里；直接开跑时它就是入口方案的思考
        assertEquals("先看候选：先问实现语言，再设计，再实现", routed.judgeReasoning());
        verify(progress).reasoning("先看候选：先问实现语言，再设计，再实现");
    }

    /**
     * 方案主给出候选之外的 key 时不得拉人进计划：执行器在落计划卡前明确失败。
     */
    @Test
    void planMemberMustComeFromCandidateRouteKeys() {
        MaRunSpec spec = roundPlanSpec(true, false);
        when(schemePlanCoordinator.plan(any(), any(), any(), anyString(), anyString(), anyList(), anyLong(),
                anyLong(), any(), any(), any(), anyInt())).thenReturn(
                new SchemePlanCoordinator.PlanOutcome(
                        List.of(new MaPlanMember("ghost_agent", "平台外的人", MaPlanMember.ROLE_WORK,
                                "平台外任务", List.of())), Map.of(), "{}"));
        TrialProgress progress = mock(TrialProgress.class);

        TrialFailure failure = assertThrows(TrialFailure.class,
                () -> executor.execute(null, spec, "你好", "你好", 7L, 60L, progress));

        assertTrue(failure.getMessage().contains("不在启用候选"), failure.getMessage());
        verify(progress, never()).plan(any());
        verify(progress, never()).step(any());
        verify(react, never()).execute(any(), anyString(), anyLong(), anyLong(), any());
    }

    /**
     * 方案主给出的无依赖成员应同时开跑；依赖两位前置的成员必须等齐后再派。
     *
     * <p>并行不是「假排成 1→2→3」：这里用并发计数证明甲、乙确实同时在跑，
     * 再用计划卡与步骤事件证明丙在两位都完成前没有进入 RUNNING。
     */
    @Test
    void independentPlanStepsRunTogetherAndDependentStepWaits() throws Exception {
        MaRunSpec spec = parallelPlanSpec();
        when(schemePlanCoordinator.plan(any(), any(), any(), anyString(), anyString(), anyList(), anyLong(),
                anyLong(), any(), any(), any(), anyInt())).thenReturn(
                new SchemePlanCoordinator.PlanOutcome(List.of(
                        new MaPlanMember("a", "素材甲", MaPlanMember.ROLE_WORK, "整理素材", List.of()),
                        new MaPlanMember("b", "素材乙", MaPlanMember.ROLE_WORK, "整理图片", List.of()),
                        new MaPlanMember("c", "成品拼接", MaPlanMember.ROLE_WORK, "拼接成品",
                                List.of("a", "b"))), Map.of(), "{}"));
        CountDownLatch bothEntered = new CountDownLatch(2);
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maxActive = new AtomicInteger();
        List<String> finished = Collections.synchronizedList(new ArrayList<>());
        when(react.execute(any(), anyString(), anyLong(), anyLong(), any())).thenAnswer(inv -> {
            TrialPlan plan = inv.getArgument(0);
            String name = plan == null ? "" : plan.getAgentName();
            if ("素材甲".equals(name) || "素材乙".equals(name)) {
                int now = active.incrementAndGet();
                maxActive.accumulateAndGet(now, Math::max);
                bothEntered.countDown();
                // 等另一位也进入；串行执行时这里会超时，最终由 maxActive 断言暴露
                bothEntered.await(2, TimeUnit.SECONDS);
                active.decrementAndGet();
            }
            MemberConclusionCapture capture = MemberConclusionCaptureHolder.current();
            if (capture != null) {
                capture.accept(MemberConclusion.of(name + "完成"));
            }
            finished.add(name);
            return turn(name + "完成");
        });
        TrialProgress progress = mock(TrialProgress.class);
        MaRoundPlanJournal.begin();
        try {
            executor.execute(null, spec, "做一套素材", "做一套素材", 7L, 90L, progress);
        } finally {
            MaRoundPlanJournal.drain();
            MaRoundPlanJournal.clear();
        }

        assertEquals(2, maxActive.get(), "无依赖的两位成员应并行开跑");
        assertEquals("成品拼接", finished.get(finished.size() - 1), "依赖两位前置的成员必须最后跑");

        ArgumentCaptor<StepView> steps = ArgumentCaptor.forClass(StepView.class);
        verify(progress, atLeastOnce()).step(steps.capture());
        List<StepView> rows = steps.getAllValues();
        int aRunning = firstIndexOf(rows, "a", StepState.RUNNING);
        int bRunning = firstIndexOf(rows, "b", StepState.RUNNING);
        int cRunning = firstIndexOf(rows, "c", StepState.RUNNING);
        int lastABDone = Math.max(lastIndexOf(rows, "a", StepState.DONE),
                lastIndexOf(rows, "b", StepState.DONE));
        assertTrue(aRunning >= 0 && bRunning >= 0 && cRunning >= 0, rows.toString());
        assertTrue(cRunning > aRunning && cRunning > bRunning, "丙不得在前置开跑前进入 RUNNING");
        assertTrue(cRunning > lastABDone, "丙必须等甲、乙都完成后再派");

        ArgumentCaptor<PlanView> plans = ArgumentCaptor.forClass(PlanView.class);
        verify(progress, atLeastOnce()).plan(plans.capture());
        assertEquals(1, plans.getAllValues().stream().map(PlanView::planId).distinct().count());
        assertTrue(plans.getAllValues().stream().noneMatch(view -> view.state() == PlanState.PENDING));
        assertEquals(PlanState.DONE, plans.getAllValues().get(plans.getAllValues().size() - 1).state());
    }

    /**
     * @param rows      步骤事件
     * @param memberKey 成员 key
     * @param state     目标状态
     * @return 第一次出现的下标；没有时 -1
     */
    private static int firstIndexOf(List<StepView> rows, String memberKey, StepState state) {
        for (int i = 0; i < rows.size(); i++) {
            StepView row = rows.get(i);
            if (memberKey.equals(row.memberKey()) && row.state() == state) {
                return i;
            }
        }
        return -1;
    }

    /**
     * @param rows      步骤事件
     * @param memberKey 成员 key
     * @param state     目标状态
     * @return 最后一次出现的下标；没有时 -1
     */
    private static int lastIndexOf(List<StepView> rows, String memberKey, StepState state) {
        for (int i = rows.size() - 1; i >= 0; i--) {
            StepView row = rows.get(i);
            if (memberKey.equals(row.memberKey()) && row.state() == state) {
                return i;
            }
        }
        return -1;
    }

    /**
     * 造一个三位普通成员的方案：甲、乙无依赖，丙依赖两者。
     *
     * @return 方案执行来源
     */
    private MaRunSpec parallelPlanSpec() {
        AgentDef a = agent(81L, "素材甲", AgentRunMode.REACT.name(), AgentStatus.ENABLED, null);
        a.setDescription("整理素材");
        AgentDef b = agent(82L, "素材乙", AgentRunMode.REACT.name(), AgentStatus.ENABLED, null);
        b.setDescription("整理图片");
        AgentDef c = agent(83L, "成品拼接", AgentRunMode.REACT.name(), AgentStatus.ENABLED, null);
        c.setDescription("拼接成品");
        when(agents.findById(81L)).thenReturn(Optional.of(a));
        when(agents.findById(82L)).thenReturn(Optional.of(b));
        when(agents.findById(83L)).thenReturn(Optional.of(c));
        List<MaCandidate> rows = List.of(
                specCandidate(81L, "a", 10),
                specCandidate(82L, "b", 20),
                specCandidate(83L, "c", 30));
        String json = "{\"maTemplate\":\"ROUTER_THEN_SEQUENCE\",\"multiIntentEnabled\":true,"
                + "\"maxRouteChildren\":5,\"maRoundPlanEnabled\":true}";
        return new MaRunSpec(7L, "ma_parallel_team", "并行素材团队", "先并行整理再拼接",
                AgentRuntimeConfig.TEMPLATE_ROUTER_THEN_SEQUENCE,
                AgentRuntimeConfig.parse(json, AgentRunMode.ROUTER.name()), rows, null, 9L, false);
    }

    /**
     * 旧方案没开「生成本轮计划」也照样排计划：分发跟着计划走，不再回落判路由组名单。
     */
    @Test
    void legacySchemeWithoutToggleStillPlans() {
        MaRunSpec spec = roundPlanSpec(false, false);
        stubGatePass(62L, "可玩版本", "点评完成");
        TrialProgress progress = mock(TrialProgress.class);

        executor.execute(null, spec, "做一个游戏", "做一个游戏", 7L, 62L, progress);

        // 名单由方案主给出：不再调判路由，计划 / 步骤事件照常推送
        verify(react, never()).judge(any(), any(), any(), any());
        verify(react, atLeastOnce()).execute(any(), anyString(), anyLong(), anyLong(), any());
        verify(progress, atLeastOnce()).plan(any());
        verify(progress, atLeastOnce()).step(any());
    }

    /**
     * 智能网关即使误开开关也不生成计划：入口只识别与分发。
     */
    @Test
    void receptionGatewayNeverGeneratesRoundPlan() {
        MaRunSpec spec = roundPlanSpec(true, true);
        when(react.judge(any(), any(), anyString(), any())).thenReturn(
                "[{\"route_key\":\"game_implement\",\"sub_query\":\"实现游戏\"}]");
        when(react.execute(any(), anyString(), anyLong(), anyLong(), any())).thenReturn(turn("可玩版本"));
        TrialProgress progress = mock(TrialProgress.class);

        executor.execute(null, spec, "做一个游戏", "做一个游戏", 7L, 63L, progress);

        verify(progress, never()).plan(any());
        verify(progress, never()).step(any());
        // 入口的分发本身不变：成员照派，只是不生成计划卡
        verify(react, atLeastOnce()).execute(any(), anyString(), anyLong(), anyLong(), any());
    }

    /**
     * 停等续跑沿用已落库计划：不再判路由、已完成步骤不重派、名单不中途变长。
     *
     * <p>复现现网：第一位专家停等，用户回复后旧路径又跑了一次判路由，名单从 2 人变成 3 人。
     * 这里故意让判路由模型返回计划外的人；只要它被调用，断言立刻失败。
     */
    @Test
    void resumeFromPersistedPlanKeepsLockedMembersWithoutRerouting() {
        MaRunSpec spec = roundPlanSpec(true, false);
        // 判路由若被重新调用，会拉进计划外的 game_experience_check
        when(react.judge(any(), any(), anyString(), any())).thenReturn(
                "[{\"route_key\":\"game_experience_check\",\"sub_query\":\"计划外的人\"}]");
        stubGatePass(62L, "点评完成");

        TrialProgress progress = mock(TrialProgress.class);
        MaPauseSnapshot state = pausedPlanState();
        List<com.agenthub.runtime.application.PlanProgressRecorder.Frame> persisted;
        MaRoundPlanJournal.begin();
        try {
            executor.resumeSerial(null, spec, state, "HTML/CSS/JavaScript单页", 7L, 71L, progress);
        } finally {
            persisted = MaRoundPlanJournal.drain();
            MaRoundPlanJournal.clear();
        }

        // 续跑只跑「被回复成员 + 剩余成员」，已完成成员不重派
        verify(react, never()).judge(any(), any(), any(), any());
        ArgumentCaptor<String> texts = ArgumentCaptor.forClass(String.class);
        verify(react, times(2)).execute(any(), texts.capture(), anyLong(), anyLong(), any());
        assertTrue(texts.getAllValues().get(0).contains("【用户已经回复】"), texts.getAllValues().get(0));
        assertTrue(texts.getAllValues().get(0).contains("HTML/CSS/JavaScript单页"), texts.getAllValues().get(0));

        // 计划仍用原 planId，成员锁定为「已完成 + 待续跑」，不因重新选人而变长
        ArgumentCaptor<PlanView> plans = ArgumentCaptor.forClass(PlanView.class);
        verify(progress, atLeastOnce()).plan(plans.capture());
        List<PlanView> views = plans.getAllValues();
        assertEquals(1, views.stream().map(PlanView::planId).distinct().count());
        assertEquals(state.getMaPlanId(), views.get(0).planId());
        assertEquals(List.of("game_implement", "game_experience_check", "play_review"),
                views.get(0).maPlan().members().stream().map(member -> member.key()).toList());
        assertTrue(views.stream().noneMatch(view -> view.state() == PlanState.PENDING));
        assertEquals(PlanState.DONE, views.get(views.size() - 1).state());

        // 已完成的第 1 步不再派工：STEP 从等待中的第 2 步接着编号
        ArgumentCaptor<StepView> steps = ArgumentCaptor.forClass(StepView.class);
        verify(progress, atLeastOnce()).step(steps.capture());
        List<StepView> rows = steps.getAllValues();
        assertTrue(rows.stream().noneMatch(row -> row.seq() == 1), "已完成步骤不得重派");
        assertEquals(List.of(2, 3), rows.stream().map(StepView::seq).distinct().sorted().toList());
        assertTrue(persisted.stream().anyMatch(frame -> frame.type() == EventType.PLAN));
    }

    /**
     * 动态加人确认后，续跑队列必须保留新人的 null 步骤来源。
     *
     * <p>复现会话 898：确认卡已回执、计划升到第 2 版、新人进了名单，续跑却在
     * {@code List.copyOf(nextSources)} 处抛空指针——新人的步骤来源按设计就是 null
     * （它没有停等来源，按普通步上场）。崩掉之后新人既没有成员卡，也没有后续方案交接。
     * 这里锁住：续跑不再崩；按模型给出的新计划顺序续跑，已交卷成员不重跑；新人真正上场。
     */
    @Test
    void confirmedDynamicAddKeepsNewMemberWithNullSourceAndResumes() {
        MaRunSpec spec = roundPlanDynamicAddSpec();
        TrialProgress progress = mock(TrialProgress.class);
        MaPauseSnapshot state = pausedPlanStateWithDynamicAdd();
        stubGatePass(62L, "文稿正文", "点评正文");
        MaRoundPlanJournal.begin();
        List<ChildOutcome> outcomes;
        try {
            outcomes = executor.resumeSerial(null, spec, state,
                    "补上「文稿起草」并继续", 7L, 91L, progress);
        } finally {
            MaRoundPlanJournal.drain();
            MaRoundPlanJournal.clear();
        }

        // 按模型给出的新计划顺序续跑：检查 → 点评 → 新人；已交卷的实现不重跑，也不在拷贝 null 时崩
        assertEquals(3, outcomes.size(), "检查、点评、新人依次上场");
        assertEquals("game_experience_check", outcomes.get(0).intent().candidate().route().getRouteKey(),
                "新计划里排在已交卷实现后面的检查先续跑");
        ArgumentCaptor<TrialPlan> plans = ArgumentCaptor.forClass(TrialPlan.class);
        verify(react, times(3)).execute(plans.capture(), anyString(), anyLong(), anyLong(), any());
        assertEquals(List.of(62L, 63L, 64L),
                plans.getAllValues().stream().map(TrialPlan::getAgentId).toList(),
                "按新计划顺序上场，已交卷的实现成员不重跑");

        // 新人必须有自己的成员卡：确认回执之后的正文由它自己开出
        ArgumentCaptor<ParticipantView> participants = ArgumentCaptor.forClass(ParticipantView.class);
        verify(progress, atLeastOnce()).beginParticipant(participants.capture());
        assertTrue(participants.getAllValues().stream()
                        .anyMatch(participant -> participant != null && "文稿起草".equals(participant.name())),
                "确认回执后必须出现文稿起草成员卡：" + participants.getAllValues());

        // 同一 planId 升到第 2 版才加上新人（确认前不补人，版本也不提前升）
        ArgumentCaptor<PlanView> views = ArgumentCaptor.forClass(PlanView.class);
        verify(progress, atLeastOnce()).plan(views.capture());
        List<PlanView> planViews = views.getAllValues();
        assertEquals(1, state.getMaPlanVersion(), "快照仍是确认前落库的第 1 版");
        assertTrue(planViews.stream().allMatch(view -> state.getMaPlanId().equals(view.planId())),
                "升版不换 planId：" + planViews);
        assertTrue(planViews.stream().allMatch(view -> view.maPlan().version() == 2),
                "续跑里只出现确认后的第 2 版：" + planViews);
        PlanView last = planViews.get(planViews.size() - 1);
        assertEquals(List.of("game_implement", "game_experience_check", "play_review", "document_writer"),
                last.maPlan().members().stream().map(MaPlanMember::key).toList());
    }

    /**
     * 旧停等（没有计划 id）照旧续跑：名单同样不变，也不补造计划卡。
     */
    /**
     * 缺结论停等后「让检查重新检查」：续跑按 CHECK_RETRY 给检查换一条新路由行，
     * 这次正文写出「通过：」时直接结算并继续到点评，不再停在缺结论。
     */
    @Test
    void resumeCheckRetryWritesNewRouteLineAndSettlesTextualPass() {
        MaRunSpec spec = roundPlanSpec(true, false);
        TrialProgress progress = mock(TrialProgress.class);
        MaPauseSnapshot state = pausedPlanState();
        state.getPausedMember().setStepKind(MaPauseMember.STEP_CHECK_RETRY);
        when(react.execute(any(), anyString(), anyLong(), anyLong(), any())).thenAnswer(inv -> {
            TrialPlan plan = inv.getArgument(0);
            if (Long.valueOf(62L).equals(plan.getAgentId())) {
                // 不调闸门工具：只写正文结论，走文本兜底
                return turn("通过：落子声音已接入，交互正常。");
            }
            MemberConclusionCapture capture = MemberConclusionCaptureHolder.current();
            if (capture != null) {
                capture.accept(MemberConclusion.of("点评完成"));
            }
            return turn("点评完成");
        });
        MaRoundPlanJournal.begin();
        List<ChildOutcome> outcomes;
        try {
            outcomes = executor.resumeSerial(null, spec, state, "让检查重新检查", 7L, 90L, progress);
        } finally {
            MaRoundPlanJournal.drain();
            MaRoundPlanJournal.clear();
        }

        assertEquals(2, outcomes.size(), "重检通过后继续到点评，没有再次停等");
        assertEquals("重新检查 · 体验检查", outcomes.get(0).intent().routeLine(),
                "重检必须换新机械路由行，前端才会另起一张卡");
        assertEquals("通过：落子声音已接入，交互正常。",
                outcomes.get(0).turn().getMemberConclusion());
        assertEquals("点评完成", outcomes.get(1).turn().getMemberConclusion());
        verify(progress, atLeastOnce()).route("重新检查 · 体验检查");
    }

    @Test
    void resumeLegacyPauseWithoutPlanStillKeepsMembers() {
        MaRunSpec spec = roundPlanSpec(true, false);
        when(react.execute(any(), anyString(), anyLong(), anyLong(), any())).thenReturn(
                turn("实现完成"), turn("点评完成"));
        TrialProgress progress = mock(TrialProgress.class);
        MaPauseSnapshot state = pausedPlanState();
        state.setMaPlanId(null);

        executor.resumeSerial(null, spec, state, "继续", 7L, 72L, progress);

        verify(react, never()).judge(any(), any(), any(), any());
        verify(react, times(2)).execute(any(), anyString(), anyLong(), anyLong(), any());
        // 无 planId 不恢复计划：不推计划 / 步骤事件，不凭空补一张卡
        verify(progress, never()).plan(any());
        verify(progress, never()).step(any());
    }

    /**
     * 复现并锁定「选项卡选完没有后文」：判路由只点了「询问实现语言」时，
     * 第一版计划必须按方案候选写出真正交付的「游戏实现」（询问在前）；
     * 询问停等后用户点选项，续跑由计划里的下一位接手，同一 planId 原位推进，
     * 不再判路由、不重跑询问者。
     */
    @Test
    void askerOnlyHitPlansAskBeforeImplementAndResumeHandsOff() {
        MaRunSpec spec = roundPlanAskSpec();
        when(react.judge(any(), any(), anyString(), any(), any())).thenReturn(
                "[{\"route_key\":\"game_ask_language\",\"sub_query\":\"先问实现语言\"}]");
        AgentChoice choice = AgentChoice.of("这局井字棋你想用哪种语言实现？",
                List.of(new AgentChoice.Option("html", "HTML/CSS/JavaScript 单页"),
                        new AgentChoice.Option("py", "Python 桌面版")));
        // 询问者只出问句并挂选项：模型若把实现写掉，计划里的实现步骤就永远轮不到
        when(react.execute(any(), anyString(), anyLong(), anyLong(), any())).thenAnswer(inv -> {
            var capture = ChoiceCaptureHolder.current();
            if (capture != null) {
                capture.accept(choice);
            }
            return turn("这局井字棋你想用哪种语言实现？");
        });
        TrialProgress progress = mock(TrialProgress.class);
        ChoiceCaptureHolder.begin();
        LeafChoiceHolder.set(true);
        MaRoundPlanJournal.begin();
        MaPauseSnapshot state;
        try {
            MaPauseSignal pause = assertThrows(MaPauseSignal.class,
                    () -> executor.execute(null, spec, "做一局井字棋", "做一局井字棋", 7L, 80L, progress));
            state = pause.state();
        } finally {
            MaRoundPlanJournal.drain();
            MaRoundPlanJournal.clear();
            LeafChoiceHolder.clear();
            ChoiceCaptureHolder.clear();
        }

        // 第一版计划：判路由只点了询问，也要补齐真正交付的实现，且开跑即 EXECUTING（不是待批准）
        ArgumentCaptor<PlanView> firstPlans = ArgumentCaptor.forClass(PlanView.class);
        verify(progress, atLeastOnce()).plan(firstPlans.capture());
        PlanView first = firstPlans.getAllValues().get(0);
        assertEquals(PlanState.EXECUTING, first.state());
        assertEquals(List.of("game_ask_language", "game_implement"),
                first.maPlan().members().stream().map(member -> member.key()).toList());
        assertNotNull(first.maPlan().planId());
        assertEquals(first.maPlan().planId(), state.getMaPlanId());
        // 停等时计划保持执行中、光标停在询问者：实现仍在计划里等续跑
        assertEquals(1, first.maPlan().cursor().stepIndex());
        assertEquals(MaPlanCursor.STATE_EXECUTING, first.maPlan().cursor().state());
        assertEquals("game_ask_language", state.getPausedMember().getRouteKey());
        assertEquals(1, state.getRemaining().size());
        assertEquals("game_implement", state.getRemaining().get(0).getRouteKey());
        // 第一轮只跑了询问者：实现留给用户答复之后，不在提问前抢跑
        verify(react, times(1)).execute(any(), anyString(), anyLong(), anyLong(), any());

        when(react.execute(any(), anyString(), anyLong(), anyLong(), any())).thenAnswer(inv -> {
            sealMemberConclusion();
            return turn("已按你选的 HTML/CSS/JavaScript 单页写出可玩版本");
        });
        TrialProgress resumed = mock(TrialProgress.class);
        ChoiceCaptureHolder.begin();
        LeafChoiceHolder.set(true);
        MaRoundPlanJournal.begin();
        List<ChildOutcome> outcomes;
        try {
            outcomes = executor.resumeSerial(null, spec, state,
                    "HTML/CSS/JavaScript 单页", 7L, 81L, resumed);
        } finally {
            MaRoundPlanJournal.drain();
            MaRoundPlanJournal.clear();
            LeafChoiceHolder.clear();
            ChoiceCaptureHolder.clear();
        }

        // 续跑不重新判路由、不重跑询问者：只派计划里的下一位
        verify(react, never()).judge(any(), any(), any(), any());
        assertEquals(1, outcomes.size());
        assertNotNull(outcomes.get(0).turn());
        ArgumentCaptor<String> texts = ArgumentCaptor.forClass(String.class);
        verify(react, times(2)).execute(any(), texts.capture(), anyLong(), anyLong(), any());
        String handoff = texts.getAllValues().get(1);
        assertTrue(handoff.contains("上一环节只负责确认"), handoff);
        assertTrue(handoff.contains("HTML/CSS/JavaScript 单页"), handoff);

        // 同一 planId 原位更新：第 1 步收成已答复，第 2 步 RUNNING → DONE，最后计划 DONE
        ArgumentCaptor<PlanView> plans = ArgumentCaptor.forClass(PlanView.class);
        verify(resumed, atLeastOnce()).plan(plans.capture());
        List<PlanView> views = plans.getAllValues();
        assertEquals(1, views.stream().map(PlanView::planId).distinct().count());
        assertEquals(state.getMaPlanId(), views.get(0).planId());
        assertTrue(views.stream().noneMatch(view -> view.state() == PlanState.PENDING));
        assertEquals(2, views.get(views.size() - 1).maPlan().members().size(), "名单不得中途变长");
        assertEquals(PlanState.DONE, views.get(views.size() - 1).state());
        assertEquals(2, views.get(views.size() - 1).maPlan().cursor().stepIndex());

        ArgumentCaptor<StepView> steps = ArgumentCaptor.forClass(StepView.class);
        verify(resumed, atLeastOnce()).step(steps.capture());
        List<StepView> rows = steps.getAllValues();
        assertTrue(rows.stream().anyMatch(row -> row.seq() == 1 && row.state() == StepState.DONE
                        && "game_ask_language".equals(row.memberKey())),
                "询问者卡在续跑时必须原位收成已答复，不能一直 RUNNING：" + rows);
        assertTrue(rows.stream().anyMatch(row -> row.seq() == 2 && row.state() == StepState.RUNNING
                        && "game_implement".equals(row.memberKey())), rows.toString());
        assertTrue(rows.stream().anyMatch(row -> row.seq() == 2 && row.state() == StepState.DONE),
                rows.toString());
    }

    /**
     * 这一刀的核心：判路由看起来直接点了「游戏实现」，第一版计划仍要询问在先。
     *
     * <p>询问先上场并调现有选项工具停等；选完由计划里的实现者接手写后文。
     * 不再第二次判路由 / 派发，同一 planId 原位推进，名单不变长。
     */
    @Test
    void implementOnlyHitStillPlansAskFirstAndHandsOff() {
        MaRunSpec spec = roundPlanAskSpec();
        when(react.judge(any(), any(), anyString(), any(), any())).thenReturn(
                "[{\"route_key\":\"game_implement\",\"sub_query\":\"实现游戏\"}]");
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
        TrialProgress progress = mock(TrialProgress.class);
        ChoiceCaptureHolder.begin();
        LeafChoiceHolder.set(true);
        MaRoundPlanJournal.begin();
        MaPauseSnapshot state;
        try {
            MaPauseSignal pause = assertThrows(MaPauseSignal.class,
                    () -> executor.execute(null, spec, "做一局井字棋", "做一局井字棋", 7L, 82L, progress));
            state = pause.state();
        } finally {
            MaRoundPlanJournal.drain();
            MaRoundPlanJournal.clear();
            LeafChoiceHolder.clear();
            ChoiceCaptureHolder.clear();
        }

        // 判路由只点了实现，计划仍写成 [询问, 实现]，开跑即 EXECUTING（不是待批准）
        ArgumentCaptor<PlanView> firstPlans = ArgumentCaptor.forClass(PlanView.class);
        verify(progress, atLeastOnce()).plan(firstPlans.capture());
        PlanView first = firstPlans.getAllValues().get(0);
        assertEquals(PlanState.EXECUTING, first.state());
        assertEquals(List.of("game_ask_language", "game_implement"),
                first.maPlan().members().stream().map(member -> member.key()).toList());
        // 询问先上场并停等；实现留给用户答复之后，不在提问前抢跑
        assertEquals("game_ask_language", state.getPausedMember().getRouteKey());
        assertEquals(1, state.getRemaining().size());
        assertEquals("game_implement", state.getRemaining().get(0).getRouteKey());
        verify(react, times(1)).execute(any(), anyString(), anyLong(), anyLong(), any());

        // 选项续跑：不判路由、不重跑询问者，由实现者写出后文
        when(react.execute(any(), anyString(), anyLong(), anyLong(), any())).thenAnswer(inv -> {
            sealMemberConclusion();
            return turn("已按你选的 HTML/CSS/JavaScript 单页写出可玩版本");
        });
        TrialProgress resumed = mock(TrialProgress.class);
        ChoiceCaptureHolder.begin();
        LeafChoiceHolder.set(true);
        MaRoundPlanJournal.begin();
        List<ChildOutcome> outcomes;
        try {
            outcomes = executor.resumeSerial(null, spec, state,
                    "HTML/CSS/JavaScript 单页", 7L, 83L, resumed);
        } finally {
            MaRoundPlanJournal.drain();
            MaRoundPlanJournal.clear();
            LeafChoiceHolder.clear();
            ChoiceCaptureHolder.clear();
        }

        verify(react, never()).judge(any(), any(), any(), any());
        assertEquals(1, outcomes.size());
        assertNotNull(outcomes.get(0).turn());
        ArgumentCaptor<String> texts = ArgumentCaptor.forClass(String.class);
        verify(react, times(2)).execute(any(), texts.capture(), anyLong(), anyLong(), any());
        String handoff = texts.getAllValues().get(1);
        assertTrue(handoff.contains("上一环节只负责确认"), handoff);
        assertTrue(handoff.contains("HTML/CSS/JavaScript 单页"), handoff);

        // 同一 planId 原位更新；名单仍是 2 位，不做第二次派发
        ArgumentCaptor<PlanView> plans = ArgumentCaptor.forClass(PlanView.class);
        verify(resumed, atLeastOnce()).plan(plans.capture());
        List<PlanView> views = plans.getAllValues();
        assertEquals(1, views.stream().map(PlanView::planId).distinct().count());
        assertEquals(state.getMaPlanId(), views.get(0).planId());
        assertEquals(2, views.get(views.size() - 1).maPlan().members().size(), "名单不得中途变长");
        assertEquals(PlanState.DONE, views.get(views.size() - 1).state());
    }

    /**
     * 这一刀的核心：实现写完不等于本轮结束，方案里配置的检查必须被继续派工并开口。
     *
     * <p>判路由只点「游戏实现」；第一版计划仍应是「询问 → 实现 → 检查」。
     * 询问停等后续跑，实现者先上场；实现完成后必须继续派到检查，而不是在交付者处收工。
     */
    @Test
    void delivererCompletionDispatchesConfiguredCheckGate() {
        MaRunSpec spec = roundPlanGateSpec();
        when(react.judge(any(), any(), anyString(), any(), any())).thenReturn(
                "[{\"route_key\":\"game_implement\",\"sub_query\":\"实现游戏\"}]");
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
        TrialProgress progress = mock(TrialProgress.class);
        ChoiceCaptureHolder.begin();
        LeafChoiceHolder.set(true);
        MaRoundPlanJournal.begin();
        MaPauseSnapshot state;
        try {
            MaPauseSignal pause = assertThrows(MaPauseSignal.class,
                    () -> executor.execute(null, spec,
                            "做一局井字棋；要有 3×3 棋盘、双方轮流、已下棋格不能再点、能分出胜负或平局、有再来一局",
                            "做一局井字棋；要有 3×3 棋盘、双方轮流、已下棋格不能再点、能分出胜负或平局、有再来一局",
                            7L, 84L, progress));
            state = pause.state();
        } finally {
            MaRoundPlanJournal.drain();
            MaRoundPlanJournal.clear();
            LeafChoiceHolder.clear();
            ChoiceCaptureHolder.clear();
        }

        // 第一版计划：交付者之后必须有检查，且角色标成闸门；停等时后两位都在 remaining
        ArgumentCaptor<PlanView> plans = ArgumentCaptor.forClass(PlanView.class);
        verify(progress, atLeastOnce()).plan(plans.capture());
        PlanView first = plans.getAllValues().get(0);
        assertEquals(List.of("game_ask_language", "game_implement", "game_experience_check"),
                first.maPlan().members().stream().map(MaPlanMember::key).toList());
        assertEquals(MaPlanMember.ROLE_GATE, first.maPlan().members().get(2).role());
        assertEquals(List.of("game_implement", "game_experience_check"),
                state.getRemaining().stream().map(MaPauseMember::getRouteKey).toList());

        // 续跑：实现先写，检查后开口；检查看到前置实现结论与完整验收要求
        stubGatePass(73L, "可玩版本已写入 tic-tac-toe.html");
        TrialProgress resumed = mock(TrialProgress.class);
        ChoiceCaptureHolder.begin();
        LeafChoiceHolder.set(true);
        MaRoundPlanJournal.begin();
        List<ChildOutcome> outcomes;
        try {
            outcomes = executor.resumeSerial(null, spec, state,
                    "HTML/CSS/JavaScript 单页", 7L, 85L, resumed);
        } finally {
            MaRoundPlanJournal.drain();
            MaRoundPlanJournal.clear();
            LeafChoiceHolder.clear();
            ChoiceCaptureHolder.clear();
        }

        // 不在交付者处收工：实现 + 检查各跑一次，检查自己产出验收结论
        assertEquals(2, outcomes.size());
        assertEquals("game_implement", outcomes.get(0).intent().candidate().route().getRouteKey());
        assertEquals("game_experience_check", outcomes.get(1).intent().candidate().route().getRouteKey());
        assertNotNull(outcomes.get(1).turn());
        assertTrue(outcomes.get(1).turn().getAssistantText().contains("验收通过"));
        ArgumentCaptor<String> texts = ArgumentCaptor.forClass(String.class);
        verify(react, times(3)).execute(any(), texts.capture(), anyLong(), anyLong(), any());
        String checkInput = texts.getAllValues().get(2);
        assertTrue(checkInput.contains("【前置专家结论】"), checkInput);
        assertTrue(checkInput.contains("可玩版本"), checkInput);
        assertTrue(checkInput.contains("3×3 棋盘"), checkInput);

        // 同一 planId 原位推进到第 3 步，计划卡把检查收成完成
        ArgumentCaptor<PlanView> resumedPlans = ArgumentCaptor.forClass(PlanView.class);
        verify(resumed, atLeastOnce()).plan(resumedPlans.capture());
        List<PlanView> views = resumedPlans.getAllValues();
        assertEquals(1, views.stream().map(PlanView::planId).distinct().count());
        assertEquals(state.getMaPlanId(), views.get(0).planId());
        assertEquals(3, views.get(views.size() - 1).maPlan().cursor().stepIndex());
        assertEquals(PlanState.DONE, views.get(views.size() - 1).state());
        assertEquals(MaPlanMember.ROLE_GATE,
                views.get(views.size() - 1).maPlan().members().get(2).role());

        ArgumentCaptor<StepView> steps = ArgumentCaptor.forClass(StepView.class);
        verify(resumed, atLeastOnce()).step(steps.capture());
        List<StepView> rows = steps.getAllValues();
        assertTrue(rows.stream().anyMatch(row -> row.seq() == 3 && row.state() == StepState.RUNNING
                && "game_experience_check".equals(row.memberKey())), rows.toString());
        assertTrue(rows.stream().anyMatch(row -> row.seq() == 3 && row.state() == StepState.DONE
                && "game_experience_check".equals(row.memberKey())), rows.toString());
    }

    /**
     * 闸门回修到顶必须当场把选项推进直播。
     *
     * <p>回归点：直播里的 choice 帧此前只来自成员叶子（{@code ReActTrialExecutor.settleChoice}），
     * 闸门停等走的是 {@code ChildRunner.publishChoice}，只写采集槽不推帧。运行中看不到选项卡，
     * 只能等落库后的收尾合并补插——锚点落在更早的同名检查卡后面，看起来「选项卡事后插到上面」。
     */
    @Test
    void gateExhaustedPublishesWaitingChoiceToLive() {
        MaRunSpec spec = roundPlanGateSpec();
        when(react.judge(any(), any(), anyString(), any())).thenReturn(
                "[{\"route_key\":\"game_implement\",\"sub_query\":\"实现游戏\"}]");
        // 检查每次都 FAIL 且带未满足条件：回修到顶后停等，平台生成到顶选项
        when(react.execute(any(), anyString(), anyLong(), anyLong(), any())).thenAnswer(inv -> {
            TrialPlan plan = inv.getArgument(0);
            if (Long.valueOf(73L).equals(plan.getAgentId())) {
                GateResultCapture capture = GateResultCaptureHolder.current();
                if (capture != null) {
                    capture.accept(new MaGateResult(MaGateResult.FAIL, List.of("没有 3×3 棋盘"), "未通过检查"));
                }
                return turn("未通过：没有 3×3 棋盘");
            }
            sealMemberConclusion();
            return turn("可玩版本");
        });
        TrialProgress progress = mock(TrialProgress.class);
        ChoiceCaptureHolder.begin();
        LeafChoiceHolder.set(true);
        MaRoundPlanJournal.begin();
        try {
            assertThrows(MaPauseSignal.class,
                    () -> executor.execute(null, spec, "做一局井字棋", "做一局井字棋", 7L, 86L, progress));
        } finally {
            MaRoundPlanJournal.drain();
            MaRoundPlanJournal.clear();
            LeafChoiceHolder.clear();
            ChoiceCaptureHolder.clear();
        }

        // 停等那一刻就必须推帧，且必须标成「等待用户」：否则卡片点不动、下一句也不会当回复
        ArgumentCaptor<AgentChoice> choices = ArgumentCaptor.forClass(AgentChoice.class);
        verify(progress, atLeastOnce()).choice(choices.capture());
        assertTrue(choices.getAllValues().stream().anyMatch(AgentChoice::waiting),
                "闸门到顶停等选项必须带 waiting 进直播：" + choices.getAllValues());
    }

    /**
     * 回修第二次上场：直播必须补上这一版的整段结论。
     *
     * <p>回归点：正文出口按参与者 id 记「这一位已经流过字」。同一位成员回修时 id 不变，
     * 上一访次流过增量、这一访次没走流式（非流式模型 / 只产出工具步）时，
     * 收尾的整段结论被当成重影吞掉——直播里这张卡只剩卡头，刷新回放却有正文。
     * 这里锁住：换访次就重新判定，第二版结论照常推进直播。
     */
    @Test
    void reworkVisitStillDeliversConclusionWhenPreviousVisitStreamed() {
        MaRunSpec spec = roundPlanGateSpec();
        /*
         * 真实方案里检查等交付者完成才上场。无依赖计划会让闸门屏障先跑，回修时交付者才第一次上场，
         * 测不到「同一成员第二次上场」的直播去重；这里只给闸门补 dependsOn，名单与其它成员不变。
         */
        when(schemePlanCoordinator.plan(any(), any(), any(), anyString(), anyString(), anyList(), anyLong(),
                anyLong(), any(), any(), any(), anyInt()))
                .thenAnswer(inv -> planGateAfterDeliverer(inv.getArgument(5), inv.getArgument(3)));
        when(react.judge(any(), any(), anyString(), any())).thenReturn(
                "[{\"route_key\":\"game_implement\",\"sub_query\":\"实现游戏\"}]");
        AtomicInteger implementRuns = new AtomicInteger();
        AtomicInteger checkRuns = new AtomicInteger();
        when(react.execute(any(), anyString(), anyLong(), anyLong(), any())).thenAnswer(inv -> {
            TrialPlan plan = inv.getArgument(0);
            TrialProgress child = inv.getArgument(4);
            if (Long.valueOf(73L).equals(plan.getAgentId())) {
                GateResultCapture capture = GateResultCaptureHolder.current();
                // 第一次判不通过（缺口能靠回修补上），第二次通过
                boolean first = checkRuns.incrementAndGet() == 1;
                if (capture != null) {
                    capture.accept(first
                            ? new MaGateResult(MaGateResult.FAIL, List.of("缺终局重开路径"), "未通过检查")
                            : new MaGateResult(MaGateResult.PASS, List.of(), "验收通过"));
                }
                return turn(first ? "未通过：缺终局重开路径" : "验收通过");
            }
            if (Long.valueOf(71L).equals(plan.getAgentId())) {
                sealMemberConclusion();
                return turn("用中文");
            }
            // 实现成员两次上场：第一版按增量流式，返工这一版只有整段结论
            boolean first = implementRuns.incrementAndGet() == 1;
            if (first) {
                child.assistant("第一版可运行程序");
            }
            sealMemberConclusion();
            return turn(first ? "第一版可运行程序" : "补齐终局重开后的可运行程序");
        });
        TrialProgress progress = mock(TrialProgress.class);
        ChoiceCaptureHolder.begin();
        LeafChoiceHolder.set(true);
        MaRoundPlanJournal.begin();
        try {
            executor.execute(null, spec, "做一局井字棋", "做一局井字棋", 7L, 87L, progress);
        } finally {
            MaRoundPlanJournal.drain();
            MaRoundPlanJournal.clear();
            LeafChoiceHolder.clear();
            ChoiceCaptureHolder.clear();
        }

        ArgumentCaptor<String> bodies = ArgumentCaptor.forClass(String.class);
        verify(progress, atLeastOnce()).assistant(bodies.capture());
        assertTrue(bodies.getAllValues().stream().anyMatch(text -> text.contains("补齐终局重开后的可运行程序")),
                "回修那一版的结论必须进直播，不能只剩卡头：" + bodies.getAllValues());
    }

    /**
     * 桩：闸门成员写一份 PASS 结构化结论，其余成员按调用顺序返回给定正文。
     *
     * <p>闸门结论本来由 ReAct 内的 {@code agenthub_gate_result} 工具写进采集槽；
     * 这里直接在桩里写同一份槽，等价于「检查真的调用了平台工具」，不用正文冒充通过。
     *
     * @param gateAgentId 闸门 Agent id
     * @param answers     非闸门成员正文（按调用顺序；不够时用「完成」兜底）
     */
    private void stubGatePass(long gateAgentId, String... answers) {
        java.util.concurrent.atomic.AtomicInteger at = new java.util.concurrent.atomic.AtomicInteger();
        when(react.execute(any(), anyString(), anyLong(), anyLong(), any())).thenAnswer(inv -> {
            TrialPlan plan = inv.getArgument(0);
            if (Long.valueOf(gateAgentId).equals(plan.getAgentId())) {
                GateResultCapture capture = GateResultCaptureHolder.current();
                if (capture != null) {
                    capture.accept(new MaGateResult(MaGateResult.PASS, List.of(), "验收通过"));
                }
                return turn("验收通过：各项要求均满足");
            }
            sealMemberConclusion();
            int index = at.getAndIncrement();
            return turn(index < answers.length ? answers[index] : "完成");
        });
    }

    /**
     * 设计 / 实现的桩补上结论字段。采集槽没开时（询问、检查、点评、单 Agent）不动。
     */
    private static void sealMemberConclusion() {
        MemberConclusionCapture capture = MemberConclusionCaptureHolder.current();
        if (capture != null) {
            capture.accept(MemberConclusion.of("已写出可运行的页面"));
        }
    }

    /**
     * 造一个含「询问 + 交付 + 检查」闸门的业务方案：判路由没点检查时也要带上。
     *
     * @return 方案执行来源
     */
    private MaRunSpec roundPlanGateSpec() {
        AgentDef ask = agent(71L, "询问实现语言", AgentRunMode.REACT.name(), AgentStatus.ENABLED, null);
        ask.setDescription("只负责询问用户想用哪种语言，不写代码");
        AgentDef implement = agent(72L, "游戏实现", AgentRunMode.REACT.name(), AgentStatus.ENABLED, null);
        implement.setDescription("按确认的语言写代码，输出完整可运行程序");
        AgentDef check = agent(73L, "游戏体验检查", AgentRunMode.REACT.name(), AgentStatus.ENABLED, null);
        check.setDescription("按验收标准检查实现，输出验收意见");
        when(agents.findById(71L)).thenReturn(Optional.of(ask));
        when(agents.findById(72L)).thenReturn(Optional.of(implement));
        when(agents.findById(73L)).thenReturn(Optional.of(check));
        List<MaCandidate> rows = List.of(
                specCandidate(71L, "game_ask_language", 10),
                specCandidate(72L, "game_implement", 20),
                specCandidate(73L, "game_experience_check", 30));
        String json = "{\"maTemplate\":\"ROUTER_THEN_SEQUENCE\",\"multiIntentEnabled\":true,"
                + "\"maxRouteChildren\":5,\"maRoundPlanEnabled\":true}";
        return new MaRunSpec(7L, "ma_game_team", "游戏研发团队", "从实现到验收",
                AgentRuntimeConfig.TEMPLATE_ROUTER_THEN_SEQUENCE,
                AgentRuntimeConfig.parse(json, AgentRunMode.ROUTER.name()), rows, null, 9L, false);
    }

    /**
     * 造一个开了「本轮计划 + 动态加人」的游戏研发方案，多留一位可补进名单的候选。
     *
     * <p>三位原成员与 {@link #roundPlanSpec} 对齐；第四位「文稿起草」只有在确认补人后
     * 才允许上场，用来复现「确认之后新人来源为空」的续跑路径。
     *
     * @return 方案执行来源
     */
    private MaRunSpec roundPlanDynamicAddSpec() {
        AgentDef implement = agent(61L, "游戏实现", AgentRunMode.REACT.name(), AgentStatus.ENABLED, null);
        AgentDef check = agent(62L, "体验检查", AgentRunMode.REACT.name(), AgentStatus.ENABLED, null);
        AgentDef review = agent(63L, "游戏点评", AgentRunMode.REACT.name(), AgentStatus.ENABLED, null);
        AgentDef writer = agent(64L, "文稿起草", AgentRunMode.REACT.name(), AgentStatus.ENABLED, null);
        writer.setDescription("把前面成员的结论整理成可交付文稿");
        when(agents.findById(61L)).thenReturn(Optional.of(implement));
        when(agents.findById(62L)).thenReturn(Optional.of(check));
        when(agents.findById(63L)).thenReturn(Optional.of(review));
        when(agents.findById(64L)).thenReturn(Optional.of(writer));
        List<MaCandidate> rows = List.of(
                specCandidate(61L, "game_implement", 10),
                specCandidate(62L, "game_experience_check", 20),
                specCandidate(63L, "play_review", 30),
                specCandidate(64L, "document_writer", 40));
        String json = "{\"maTemplate\":\"ROUTER_THEN_SEQUENCE\",\"multiIntentEnabled\":true,"
                + "\"maxRouteChildren\":5,\"maRoundPlanEnabled\":true,\"maDynamicAdd\":true}";
        return new MaRunSpec(7L, "ma_game_team", "游戏研发团队", "从实现到点评",
                AgentRuntimeConfig.TEMPLATE_ROUTER_THEN_SEQUENCE,
                AgentRuntimeConfig.parse(json, AgentRunMode.ROUTER.name()), rows, null, 9L, false);
    }

    /**
     * 造一份「确认补人后待续跑」的快照：原计划三人，挂起提议把「文稿起草」追加到第 4 位。
     *
     * <p>新人只出现在挂起提议的新版本名单里，确认前原计划仍是三人；续跑落地后
     * 同一 planId 升到第 2 版，新人排在队尾，因而它的步骤来源为空。
     *
     * @return 带挂起提议的等待态
     */
    private MaPauseSnapshot pausedPlanStateWithDynamicAdd() {
        MaPauseSnapshot state = pausedPlanState();
        state.setMaDynamicAddPending(new MaDynamicAddPending(
                // 与 MaDynamicAddTexts.TRIGGER_GATE_EXHAUSTED 同码：闸门回修到顶触发补人
                "GATE_REWORK_EXHAUSTED", 2,
                List.of(new MaPlanMember("game_implement", "游戏实现", MaPlanMember.ROLE_WORK,
                                "实现游戏", List.of()),
                        new MaPlanMember("game_experience_check", "体验检查", MaPlanMember.ROLE_GATE,
                                "检查体验", List.of()),
                        new MaPlanMember("play_review", "游戏点评", MaPlanMember.ROLE_WORK,
                                "点评游戏", List.of()),
                        new MaPlanMember("document_writer", "文稿起草", MaPlanMember.ROLE_WORK,
                                "整理成文稿", List.of())),
                List.of(new MaPlanGate("game_experience_check", "game_implement", 1,
                        MaPlanGate.ON_EXHAUST_STOP)),
                List.of("document_writer"),
                state.getChoice()));
        return state;
    }

    /**
     * 造一个只含「询问实现语言 + 游戏实现」两位候选的业务方案。
     *
     * @return 方案执行来源
     */
    private MaRunSpec roundPlanAskSpec() {
        AgentDef ask = agent(71L, "询问实现语言", AgentRunMode.REACT.name(), AgentStatus.ENABLED, null);
        // 简介是计划补齐的唯一标记真源：询问者声明「只负责确认、不写代码」，实现者声明「写代码」
        ask.setDescription("只负责询问用户想用哪种语言，不写代码");
        AgentDef implement = agent(72L, "游戏实现", AgentRunMode.REACT.name(), AgentStatus.ENABLED, null);
        implement.setDescription("按确认的语言写代码，输出完整可运行程序");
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
     * 造一条「第 1 步已完成、第 2 步停等、第 3 步未跑」的停等快照。
     *
     * @return 带已落库 planId / version 的等待态
     */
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

    /**
     * 造一个开了 / 关了本轮计划的游戏研发方案：三位候选，判路由只选两位。
     *
     * @param roundPlanEnabled 是否开启本轮计划
     * @param receptionDefault 是否把该方案当智能网关
     * @return 方案执行来源
     */
    private MaRunSpec roundPlanSpec(boolean roundPlanEnabled, boolean receptionDefault) {
        AgentDef implement = agent(61L, "游戏实现", AgentRunMode.REACT.name(), AgentStatus.ENABLED, null);
        AgentDef check = agent(62L, "体验检查", AgentRunMode.REACT.name(), AgentStatus.ENABLED, null);
        AgentDef review = agent(63L, "游戏点评", AgentRunMode.REACT.name(), AgentStatus.ENABLED, null);
        when(agents.findById(61L)).thenReturn(Optional.of(implement));
        when(agents.findById(62L)).thenReturn(Optional.of(check));
        when(agents.findById(63L)).thenReturn(Optional.of(review));
        List<MaCandidate> rows = List.of(
                specCandidate(61L, "game_implement", 10),
                specCandidate(62L, "game_experience_check", 20),
                specCandidate(63L, "play_review", 30));
        String json = "{\"maTemplate\":\"ROUTER_THEN_SEQUENCE\",\"multiIntentEnabled\":true,"
                + "\"maxRouteChildren\":5,\"maRoundPlanEnabled\":" + roundPlanEnabled + "}";
        return new MaRunSpec(7L, "ma_game_team", "游戏研发团队", "从实现到点评",
                AgentRuntimeConfig.TEMPLATE_ROUTER_THEN_SEQUENCE,
                AgentRuntimeConfig.parse(json, AgentRunMode.ROUTER.name()), rows, null, 9L,
                receptionDefault);
    }

    /**
     * 造一个可跑「综合台」口径的方案：三位真成员。
     *
     * <p>成员的名称与简介取现网 agent_def 原文，覆盖判定才有意义。
     *
     * @param template 模板码
     * @return 方案执行来源
     */
    private MaRunSpec coveringSpec(String template) {
        AgentDef policy = agent(34L, "制度知识专家", AgentRunMode.REACT.name(), AgentStatus.ENABLED, null);
        policy.setDescription("制度与流程检索问答");
        AgentDef writer = agent(35L, "报告撰写专家", AgentRunMode.REACT.name(), AgentStatus.ENABLED, null);
        writer.setDescription("整理材料为结构化报告并可落盘");
        AgentDef refund = agent(33L, "退款客服专家", AgentRunMode.REACT.name(), AgentStatus.ENABLED, null);
        refund.setDescription("退款售后政策问答与处理建议");
        when(agents.findById(34L)).thenReturn(Optional.of(policy));
        when(agents.findById(35L)).thenReturn(Optional.of(writer));
        when(agents.findById(33L)).thenReturn(Optional.of(refund));

        List<MaCandidate> rows = List.of(
                specCandidate(33L, "MA_CS_Refund", 10),
                specCandidate(34L, "MA_KB_Policy", 30),
                specCandidate(35L, "MA_Report_Writer", 40));
        return new MaRunSpec(1L, "ma_from_agent_001", "综合台", "场景分流", template,
                AgentRuntimeConfig.parse("{\"maTemplate\":\"" + template + "\",\"multiIntentEnabled\":true,"
                                + "\"maxRouteChildren\":5}", AgentRunMode.ROUTER.name()),
                rows, null, 9L, false);
    }

    /**
     * 方案候选行。
     *
     * @param agentId  成员主键
     * @param routeKey 路由键
     * @param sortNo   方案里的执行顺序
     * @return 启用中的单兵候选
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

    /** 造父 Agent（ROUTER + 指定 runtime_config）。 */
    private AgentDef parent(String runtimeJson) {
        return agent(1L, "父路由器", AgentRunMode.ROUTER.name(), AgentStatus.ENABLED, runtimeJson);
    }

    /** 造父 + N 个启用的 REACT 子，并挂好 route_key=a/b/c…。 */
    private void givenChildren(AgentDef parent, String... keys) {
        List<AgentRoute> rows = new ArrayList<>();
        for (int i = 0; i < keys.length; i++) {
            long childId = 10L + i;
            rows.add(route(keys[i], childId));
            when(agents.findById(childId)).thenReturn(Optional.of(
                    agent(childId, "子" + keys[i].toUpperCase(), AgentRunMode.REACT.name(), AgentStatus.ENABLED, null)));
        }
        when(routes.listByParentId(parent.getId())).thenReturn(rows);
    }

    private AgentRoute route(String key, Long childId) {
        AgentRoute route = new AgentRoute();
        route.setId(childId + 100);
        route.setParentAgentId(1L);
        route.setChildAgentId(childId);
        route.setRouteKey(key);
        route.setIntent("意图" + key);
        route.setSortOrder(10);
        route.setStatus(AgentStatus.ENABLED);
        return route;
    }

    private AgentDef agent(Long id, String name, String runMode, int status, String runtimeJson) {
        AgentDef agent = new AgentDef();
        agent.setId(id);
        agent.setName(name);
        agent.setCode(name);
        agent.setRunMode(runMode);
        agent.setStatus(status);
        agent.setRuntimeConfigJson(runtimeJson);
        return agent;
    }

    private TrialTurn turn(String text) {
        TrialTurn turn = new TrialTurn();
        turn.setAssistantText(text);
        return turn;
    }
}
