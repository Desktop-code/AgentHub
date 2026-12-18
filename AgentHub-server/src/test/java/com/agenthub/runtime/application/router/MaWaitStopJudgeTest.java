package com.agenthub.runtime.application.router;

import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.runtime.application.RouterTrialExecutor;
import com.agenthub.runtime.domain.model.EffectiveLimits;
import com.agenthub.runtime.domain.model.MaRunSpec;
import com.agenthub.runtime.domain.model.MeterScope;
import com.agenthub.runtime.domain.service.TrialFailure;
import com.agenthub.runtime.infra.agentscope.ReActTrialExecutor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 等待卡「停 / 答」模型兜底判定的接线与降级口径。所属域：runtime 的 application（MA 专用）。
 *
 * <p>锁定两件事：
 * <ul>
 *   <li><b>装配</b>：模型一律从容器里的 {@link RouterTrialExecutor} 解析，本类不依赖
 *       没有 Bean 的聚合器（否则启动就报找不到 Bean）；</li>
 *   <li><b>降级</b>：没有可用模型、出站失败 / 超时都按「继续」处理，绝不误杀正常答复。</li>
 * </ul>
 */
class MaWaitStopJudgeTest {

    private RouterTrialExecutor router;
    private ReActTrialExecutor react;
    private MaWaitStopJudge judge;

    @BeforeEach
    void setUp() {
        router = mock(RouterTrialExecutor.class);
        react = mock(ReActTrialExecutor.class);
        judge = new MaWaitStopJudge(router, react);
    }

    /**
     * 装配守卫：构造器依赖必须都是容器组件。
     *
     * <p>上一版把聚合器（{@code RouterTrialExecutor} 构造器内 new 的协作者，没有 Bean）
     * 当依赖注入，单测因 mock 全绿、启动却报 {@code No qualifying bean}。这里直接按
     * 「参数类型必须有 Spring 组件注解」锁住，避免同类问题再进主干。
     */
    @Test
    void constructorDependsOnlyOnContainerComponents() {
        var ctor = MaWaitStopJudge.class.getDeclaredConstructors()[0];
        for (Class<?> type : ctor.getParameterTypes()) {
            assertNotNull(type.getAnnotation(org.springframework.stereotype.Component.class),
                    "等待卡判定的依赖必须是容器组件，否则启动会找不到 Bean：" + type.getName());
        }
    }

    /** 方案没绑定可用模型：直接按继续，不发出站。 */
    @Test
    void missingModelContinuesWithoutOutboundCall() {
        when(router.resolveRouterModel(nullable(AgentDef.class), nullable(MaRunSpec.class)))
                .thenReturn(Optional.empty());

        assertFalse(judge.shouldStop(null, null, 7L, 51L, "要不要加音效？", List.of("加音效", "不要音效"), "嗯"));
        verify(react, never()).evaluateWaitStop(any(MeterScope.class), anyString(), anyString(),
                any(EffectiveLimits.class));
    }

    /** 模型判停：结束本轮。模型来源必须是容器里的执行器，不是子 Agent 的模型。 */
    @Test
    void modelDecidesStop() {
        when(router.resolveRouterModel(nullable(AgentDef.class), nullable(MaRunSpec.class)))
                .thenReturn(Optional.of(3L));
        when(react.evaluateWaitStop(any(MeterScope.class), anyString(), anyString(), any(EffectiveLimits.class)))
                .thenReturn("{\"decision\":\"STOP\"}");

        assertTrue(judge.shouldStop(null, null, 7L, 51L, "要不要加音效？", List.of("加音效"), "不做了吧"));
    }

    /** 模型判继续：按答复继续。 */
    @Test
    void modelDecidesContinue() {
        when(router.resolveRouterModel(nullable(AgentDef.class), nullable(MaRunSpec.class)))
                .thenReturn(Optional.of(3L));
        when(react.evaluateWaitStop(any(MeterScope.class), anyString(), anyString(), any(EffectiveLimits.class)))
                .thenReturn("{\"decision\":\"ANSWER\"}");

        assertFalse(judge.shouldStop(null, null, 7L, 51L, "要不要加音效？", List.of("加音效"), "随便"));
    }

    /** 出站超时 / 失败：按继续处理，不把用户的答复卡死。 */
    @Test
    void outboundFailureContinues() {
        when(router.resolveRouterModel(nullable(AgentDef.class), nullable(MaRunSpec.class)))
                .thenReturn(Optional.of(3L));
        when(react.evaluateWaitStop(any(MeterScope.class), anyString(), anyString(), any(EffectiveLimits.class)))
                .thenThrow(new TrialFailure("等待卡回复判定超时"));
        assertFalse(judge.shouldStop(null, null, 7L, 51L, "要不要加音效？", List.of("加音效"), "嗯"));

        // 非业务异常同样降级成继续
        when(react.evaluateWaitStop(any(MeterScope.class), anyString(), anyString(), any(EffectiveLimits.class)))
                .thenThrow(new IllegalStateException("boom"));
        assertFalse(judge.shouldStop(null, null, 7L, 51L, "要不要加音效？", List.of("加音效"), "嗯"));
    }

    /** 内容到达判定必须带上平台前缀，否则守卫会把裸提示直接拦下。 */
    @Test
    void answerReadyCallCarriesPlatformPrefix() {
        when(router.resolveRouterModel(nullable(AgentDef.class), nullable(MaRunSpec.class)))
                .thenReturn(Optional.of(3L));
        when(react.systemPromptWithPrefix(anyString()))
                .thenAnswer(invocation -> "【平台前缀】\n" + invocation.getArgument(0));
        when(react.evaluateAnswerReady(any(MeterScope.class), anyString(), anyString(), any(EffectiveLimits.class)))
                .thenReturn("{\"decision\":\"NEXT_MESSAGE\"}");

        assertTrue(judge.awaitsNextMessage(null, null, 7L, 51L, "材料怎么给我？",
                List.of("下一条再给", "现在就定"), "下一条再给"));

        verify(react).systemPromptWithPrefix(argThat(body -> body.contains("NEXT_MESSAGE") && body.contains("CONTENT")));
        verify(react).evaluateAnswerReady(any(MeterScope.class), startsWith("【平台前缀】"),
                anyString(), any(EffectiveLimits.class));
    }

    /** 模型明确说内容已经在这次选择里：可以继续，不等下一条。 */
    @Test
    void answerReadyContentDoesNotWait() {
        when(router.resolveRouterModel(nullable(AgentDef.class), nullable(MaRunSpec.class)))
                .thenReturn(Optional.of(3L));
        when(react.systemPromptWithPrefix(anyString())).thenAnswer(invocation -> invocation.getArgument(0));
        when(react.evaluateAnswerReady(any(MeterScope.class), anyString(), anyString(), any(EffectiveLimits.class)))
                .thenReturn("{\"decision\":\"CONTENT\"}");

        assertFalse(judge.awaitsNextMessage(null, null, 7L, 51L, "用哪种做法？",
                List.of("方案甲", "方案乙"), "方案甲"));
    }

    /** 只选定交付方式不是等用户下一条，也不是内容已经在这次选择里。 */
    @Test
    void answerReadyRoundDoesNotWaitForTheUserToPaste() {
        when(router.resolveRouterModel(nullable(AgentDef.class), nullable(MaRunSpec.class)))
                .thenReturn(Optional.of(3L));
        when(react.systemPromptWithPrefix(anyString())).thenAnswer(invocation -> invocation.getArgument(0));
        when(react.evaluateAnswerReady(any(MeterScope.class), anyString(), anyString(), any(EffectiveLimits.class)))
                .thenReturn("{\"decision\":\"ROUND\"}");

        assertEquals(MaWaitStopTexts.AnswerArrival.ROUND,
                judge.arrival(null, null, 7L, 51L, "材料怎么给我？", List.of("贴进正文"), "贴进正文"));
        assertFalse(judge.awaitsNextMessage(null, null, 7L, 51L, "材料怎么给我？",
                List.of("贴进正文"), "贴进正文"));
    }

    /** 没绑定模型、出站失败、输出不成契约：都按内容未到等待，不能当成已经带来内容。 */
    @Test
    void answerReadyFailureWaitsInsteadOfAssumingContentArrived() {
        when(router.resolveRouterModel(nullable(AgentDef.class), nullable(MaRunSpec.class)))
                .thenReturn(Optional.empty());
        assertTrue(judge.awaitsNextMessage(null, null, 7L, 51L, "材料怎么给我？", List.of("稍后给"), "稍后给"));
        verify(react, never()).evaluateAnswerReady(any(MeterScope.class), anyString(), anyString(),
                any(EffectiveLimits.class));

        when(router.resolveRouterModel(nullable(AgentDef.class), nullable(MaRunSpec.class)))
                .thenReturn(Optional.of(3L));
        when(react.systemPromptWithPrefix(anyString())).thenAnswer(invocation -> invocation.getArgument(0));
        when(react.evaluateAnswerReady(any(MeterScope.class), anyString(), anyString(), any(EffectiveLimits.class)))
                .thenThrow(new TrialFailure("系统提示词未带平台前缀"));
        assertTrue(judge.awaitsNextMessage(null, null, 7L, 51L, "材料怎么给我？", List.of("稍后给"), "稍后给"));

        when(react.evaluateAnswerReady(any(MeterScope.class), anyString(), anyString(), any(EffectiveLimits.class)))
                .thenReturn("看情况吧");
        assertTrue(judge.awaitsNextMessage(null, null, 7L, 51L, "材料怎么给我？", List.of("稍后给"), "稍后给"));
    }

    /** 空回复不判定、不发出站。 */
    @Test
    void blankReplySkipsJudging() {
        assertFalse(judge.shouldStop(null, null, 7L, 51L, "", List.of(), "  "));
        verify(router, never()).resolveRouterModel(nullable(AgentDef.class), nullable(MaRunSpec.class));
        verify(react, never()).evaluateWaitStop(any(MeterScope.class), anyString(), anyString(),
                any(EffectiveLimits.class));
    }
}
