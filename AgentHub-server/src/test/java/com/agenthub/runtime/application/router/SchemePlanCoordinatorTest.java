package com.agenthub.runtime.application.router;

import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.agent.domain.model.AgentRoute;
import com.agenthub.runtime.domain.model.MaPlanMember;
import com.agenthub.runtime.domain.model.MaRunSpec;
import com.agenthub.runtime.domain.service.TrialFailure;
import com.agenthub.runtime.infra.agentscope.ReActTrialExecutor;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 方案主本轮计划生成与有界改写的窄测。所属域：runtime（方案主规划）。
 *
 * <p>模型调用全部用桩：合法计划一次通过、漏掉已配置检查时第一次就补上、其它非法计划带上一次输出和原因重写、超过硬顶明确失败；
 * 任何失败分支都不得退回代码组名单 {@code SchemePlanRoster.compose}。
 */
class SchemePlanCoordinatorTest {

    private final ReActTrialExecutor react = mock(ReActTrialExecutor.class);
    private final SchemePlanPromptFactory prompts = mock(SchemePlanPromptFactory.class);
    private final SchemeSessionFacts facts = mock(SchemeSessionFacts.class);
    private final SchemePlanSkillProvider skills = mock(SchemePlanSkillProvider.class);
    private final SchemePlanCoordinator coordinator = new SchemePlanCoordinator(react, prompts,
            new SchemePlanValidator(), facts, skills);

    /**
     * 合法计划一次通过：调用一次方案主模型，返回成员与闸门交回目标。
     */
    @Test
    void returnsValidPlanOnFirstAttempt() {
        stubPrompts();
        when(skills.requireText()).thenReturn("协调规划正文");
        when(facts.collect(9L)).thenReturn(List.of());
        when(react.plan(any(), anyString(), anyString(), any(), any())).thenReturn("""
                {"members":[
                  {"key":"impl","task":"实现游戏"},
                  {"key":"check","task":"验收交付","dependsOn":["impl"]}
                ]}
                """);

        SchemePlanCoordinator.PlanOutcome outcome = coordinator.plan(null, spec(), null, "做个井字棋",
                "上下文", candidates(), 7L, 9L, null, 44L, null, 5);

        assertEquals(List.of("impl", "check"), outcome.members().stream().map(MaPlanMember::key).toList());
        assertEquals("impl", outcome.gateTargets().get("check"));
        ArgumentCaptor<String> payloads = ArgumentCaptor.forClass(String.class);
        verify(react, times(1)).plan(any(), anyString(), payloads.capture(), any(), any());
        // 第一次生成只用原来的完整输入，不带上一次输出
        assertEquals("用户输入", payloads.getValue());
        assertFalse(payloads.getValue().contains("上一次的计划"), payloads.getValue());
    }

    /**
     * 第一次计划漏掉已配置检查时，平台补进交付之后，不再为这件事重写整份计划。
     */
    @Test
    void firstPlanKeepsConfiguredGateWithoutRewrite() {
        stubPrompts();
        when(skills.requireText()).thenReturn("协调规划正文");
        when(facts.collect(9L)).thenReturn(List.of());
        when(react.plan(any(), anyString(), anyString(), any(), any())).thenReturn(
                "{\"members\":[{\"key\":\"impl\",\"task\":\"实现游戏\"}]}");

        SchemePlanCoordinator.PlanOutcome outcome = coordinator.plan(null, spec(), null, "做个井字棋",
                "上下文", candidates(), 7L, 9L, null, 44L, null, 5);

        assertEquals(List.of("impl", "check"), outcome.members().stream().map(MaPlanMember::key).toList());
        assertEquals("impl", outcome.gateTargets().get("check"));
        verify(react, times(1)).plan(any(), anyString(), anyString(), any(), any());
    }

    /**
     * 第一版不合法时把上一次计划和失败原因一起交回模型重写；第二版合法即收下。漏掉已配置检查不再走这条重写。
     */
    @Test
    void retriesWithPreviousPlanAndValidationErrors() {
        stubPrompts();
        when(skills.requireText()).thenReturn("协调规划正文");
        when(facts.collect(9L)).thenReturn(List.of("已答复询问：实现语言？ → HTML/CSS/JavaScript 单页"));
        String firstInvalid = "{\"members\":[{\"key\":\"ghost\",\"task\":\"平台外任务\"}]}";
        when(react.plan(any(), anyString(), anyString(), any(), any()))
                .thenReturn(firstInvalid)
                .thenReturn("{\"members\":["
                        + "{\"key\":\"impl\",\"task\":\"实现游戏\"},"
                        + "{\"key\":\"check\",\"task\":\"验收交付\",\"dependsOn\":[\"impl\"]}]}");

        SchemePlanCoordinator.PlanOutcome outcome = coordinator.plan(null, spec(), null, "做个井字棋",
                "上下文", candidates(), 7L, 9L, null, 44L, null, 5);

        assertEquals(List.of("impl", "check"), outcome.members().stream().map(MaPlanMember::key).toList());
        assertEquals("impl", outcome.gateTargets().get("check"));
        ArgumentCaptor<String> payloads = ArgumentCaptor.forClass(String.class);
        verify(react, times(2)).plan(any(), anyString(), payloads.capture(), any(), any());
        assertEquals("用户输入", payloads.getAllValues().get(0));
        String rewrite = payloads.getAllValues().get(1);
        assertTrue(rewrite.startsWith("用户输入"), rewrite);
        assertTrue(rewrite.contains("上一次计划不合法"), rewrite);
        assertTrue(rewrite.contains("上一次的计划"), rewrite);
        assertTrue(rewrite.contains(firstInvalid), rewrite);
        assertTrue(rewrite.contains("不在本轮启用候选内"), rewrite);
        assertTrue(rewrite.contains("在上一次计划的基础上修正"), rewrite);
        // 事实进入规划输入，已选语言不再只埋在长对话里
        verify(prompts).userPayload(eq("做个井字棋"), eq("上下文"),
                eq(List.of("已答复询问：实现语言？ → HTML/CSS/JavaScript 单页")));
    }

    /**
     * 连续重写时带上最近一次输出，不把更早那一版再交回去。
     */
    @Test
    void rewriteCarriesLatestPreviousOutput() {
        stubPrompts();
        when(skills.requireText()).thenReturn("协调规划正文");
        when(facts.collect(9L)).thenReturn(List.of());
        String firstInvalid = "{\"members\":[{\"key\":\"ghost\",\"task\":\"第一次平台外任务\"}]}";
        String secondInvalid = "{\"members\":[{\"key\":\"ghost\",\"task\":\"第二次平台外任务\"}]}";
        when(react.plan(any(), anyString(), anyString(), any(), any()))
                .thenReturn(firstInvalid)
                .thenReturn(secondInvalid)
                .thenReturn("{\"members\":["
                        + "{\"key\":\"impl\",\"task\":\"实现游戏\"},"
                        + "{\"key\":\"check\",\"task\":\"验收交付\",\"dependsOn\":[\"impl\"]}]}");

        SchemePlanCoordinator.PlanOutcome outcome = coordinator.plan(null, spec(), null, "做个井字棋",
                "上下文", candidates(), 7L, 9L, null, 44L, null, 5);

        assertEquals(List.of("impl", "check"), outcome.members().stream().map(MaPlanMember::key).toList());
        ArgumentCaptor<String> payloads = ArgumentCaptor.forClass(String.class);
        verify(react, times(3)).plan(any(), anyString(), payloads.capture(), any(), any());
        String secondRewrite = payloads.getAllValues().get(2);
        assertTrue(secondRewrite.contains(secondInvalid), secondRewrite);
        assertFalse(secondRewrite.contains(firstInvalid), secondRewrite);
        assertTrue(secondRewrite.contains("不在本轮启用候选内"), secondRewrite);
    }

    /**
     * 上一次没有拿到输出时，重写仍能进行，只带错误原因。
     */
    @Test
    void rewriteWithoutPreviousOutputStillRetries() {
        stubPrompts();
        when(skills.requireText()).thenReturn("协调规划正文");
        when(facts.collect(9L)).thenReturn(List.of());
        when(react.plan(any(), anyString(), anyString(), any(), any()))
                .thenReturn("   ")
                .thenReturn("{\"members\":["
                        + "{\"key\":\"impl\",\"task\":\"实现游戏\"},"
                        + "{\"key\":\"check\",\"task\":\"验收交付\",\"dependsOn\":[\"impl\"]}]}");

        SchemePlanCoordinator.PlanOutcome outcome = coordinator.plan(null, spec(), null, "做个井字棋",
                "上下文", candidates(), 7L, 9L, null, 44L, null, 5);

        assertEquals(List.of("impl", "check"), outcome.members().stream().map(MaPlanMember::key).toList());
        ArgumentCaptor<String> payloads = ArgumentCaptor.forClass(String.class);
        verify(react, times(2)).plan(any(), anyString(), payloads.capture(), any(), any());
        String rewrite = payloads.getAllValues().get(1);
        assertTrue(rewrite.contains("上一次计划不合法"), rewrite);
        assertTrue(rewrite.contains("请整份重写"), rewrite);
        assertFalse(rewrite.contains("上一次的计划"), rewrite);
        assertTrue(rewrite.contains("只输出完整 JSON"), rewrite);
    }

    /**
     * 连续三次仍不合法：本轮明确失败并带原因，绝不回退代码组名单。
     */
    @Test
    void failsAfterRevisionCapWithoutRosterFallback() {
        stubPrompts();
        when(skills.requireText()).thenReturn("协调规划正文");
        when(facts.collect(9L)).thenReturn(List.of());
        when(react.plan(any(), anyString(), anyString(), any(), any()))
                .thenReturn("{\"members\":[{\"key\":\"ghost\",\"task\":\"平台外任务\"}]}");

        TrialFailure failure = assertThrows(TrialFailure.class,
                () -> coordinator.plan(null, spec(), null, "做个井字棋", "上下文", candidates(),
                        7L, 9L, null, 44L, null, 5));

        assertTrue(failure.getMessage().contains("连续 3 次"), failure.getMessage());
        assertTrue(failure.getMessage().contains("未退回代码组名单"), failure.getMessage());
        verify(react, times(SchemePlanCoordinator.MAX_REVISIONS + 1))
                .plan(any(), anyString(), anyString(), any(), any());
    }

    /**
     * 缺少协调规划 Skill 时明确失败，不用代码内置兜底文案。
     */
    @Test
    void failsWhenCoordinatorSkillMissing() {
        when(skills.requireText()).thenThrow(new TrialFailure("缺少 Skill"));

        TrialFailure failure = assertThrows(TrialFailure.class,
                () -> coordinator.plan(null, spec(), null, "做个井字棋", "上下文", candidates(),
                        7L, 9L, null, 44L, null, 5));

        assertEquals("缺少 Skill", failure.getMessage());
        verify(react, never()).plan(any(), anyString(), anyString(), any(), any());
    }

    /**
     * 方案主模型未配置时不调用模型，也不静默用代码组名单开跑。
     */
    @Test
    void failsWhenPlannerModelMissing() {
        TrialFailure failure = assertThrows(TrialFailure.class,
                () -> coordinator.plan(null, spec(), null, "做个井字棋", "上下文", candidates(),
                        7L, 9L, null, null, null, 5));

        assertTrue(failure.getMessage().contains("方案主没有可用的规划模型"), failure.getMessage());
        verify(skills, never()).requireText();
        verify(react, never()).plan(any(), anyString(), anyString(), any(), any());
    }

    /**
     * 没有方案来源的旧 Agent 不应拿到本轮计划规划调用。
     */
    @Test
    void rejectsRunWithoutSchemeSource() {
        TrialFailure failure = assertThrows(TrialFailure.class,
                () -> coordinator.plan(null, null, null, "你好", "你好", candidates(),
                        7L, 9L, null, 44L, null, 5));

        assertTrue(failure.getMessage().contains("没有方案来源"), failure.getMessage());
    }

    /**
     * 规划提示装配用桩，避免本类依赖真实平台提示词模板。
     */
    private void stubPrompts() {
        when(prompts.systemPrompt(any(), any(), anyList(), anyString(), anyInt())).thenReturn("系统提示");
        when(prompts.userPayload(anyString(), any(), anyList())).thenReturn("用户输入");
    }

    /**
     * @return 业务方案执行来源
     */
    private static MaRunSpec spec() {
        return new MaRunSpec(1L, "ma_game", "游戏研发", "做小游戏", "ROUTER_THEN_SEQUENCE",
                null, List.of(), null, 44L, false);
    }

    /**
     * @return 本轮候选：实现 + 显式闸门
     */
    private static List<Candidate> candidates() {
        return List.of(candidate("impl", 10, "游戏实现", "写完整可运行程序", null),
                candidate("check", 20, "质量守门人", "验收交付", Boolean.TRUE));
    }

    /**
     * 造候选。
     *
     * @param routeKey    路由键
     * @param sortOrder   排序
     * @param name        展示名
     * @param description 职责简介
     * @param gate        显式闸门标记
     * @return 候选
     */
    private static Candidate candidate(String routeKey, int sortOrder, String name, String description,
                                       Boolean gate) {
        AgentRoute route = new AgentRoute();
        route.setId((long) sortOrder);
        route.setRouteKey(routeKey);
        route.setSortOrder(sortOrder);
        AgentDef agent = new AgentDef();
        agent.setId((long) sortOrder + 100);
        agent.setName(name);
        agent.setDescription(description);
        return new Candidate(route, agent, null, null, gate);
    }
}
