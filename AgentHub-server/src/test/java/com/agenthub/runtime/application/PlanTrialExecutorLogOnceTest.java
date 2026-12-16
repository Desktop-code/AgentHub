package com.agenthub.runtime.application;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.agent.domain.model.AgentRunMode;
import com.agenthub.runtime.application.prompt.PlanPromptFactory;
import com.agenthub.runtime.domain.model.EffectiveLimits;
import com.agenthub.runtime.domain.model.TrialPlan;
import com.agenthub.runtime.domain.service.limit.LimitHitReasons;
import com.agenthub.runtime.domain.service.limit.RuntimeLimitResolver;
import com.agenthub.runtime.domain.service.TrialFailure;
import com.agenthub.runtime.infra.agentscope.ReActTrialExecutor;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 上层失败日志只留一行摘要。所属域：runtime。
 *
 * <p>本仓的约定是：完整堆栈只在失败起源（ReAct 出站 / 成员执行）打一次；
 * 规划、计划执行、串行链等上层 catch 只写 planId / step / agentId、异常类型与
 * {@link com.agenthub.runtime.domain.service.CauseDigest} 摘要，不再把同一个异常当
 * Throwable 传给 SLF4J。否则一次墙钟超时会在控制台印出四五份看起来不同的栈。
 *
 * <p>同时锁定失败语义不变：上层仍把原异常原样向上抛，落库 / 推页面不受日志收敛影响。
 */
class PlanTrialExecutorLogOnceTest {

    /**
     * 规划出站失败：上层日志只有一条 WARN、不带 Throwable，但异常仍原样上抛。
     */
    @Test
    void planFailureLogsOneLineWithoutThrowableAndKeepsPropagation() {
        TrialBindingLoader loader = mock(TrialBindingLoader.class);
        ReActTrialExecutor react = mock(ReActTrialExecutor.class);
        PlanPromptFactory prompts = mock(PlanPromptFactory.class);
        RuntimeLimitResolver limitResolver = mock(RuntimeLimitResolver.class);
        TrialMemoryCoordinator memory = mock(TrialMemoryCoordinator.class);

        EffectiveLimits limits = new EffectiveLimits(600_000L, 16, 120_000L, 0, 32, 60_000L, 32, 3, 8_000);
        when(limitResolver.resolve(any())).thenReturn(limits);
        when(memory.recallDurable(any(), any()))
                .thenReturn(new TrialMemoryCoordinator.Augmented(null, null));

        TrialPlan plan = new TrialPlan();
        plan.setModelInstanceId(9L);
        plan.setSystemPrompt("sys");
        plan.setLimits(limits);
        when(loader.loadSingleAgent(any(), any(), any())).thenReturn(plan);

        // 起源（ReAct）包出的业务失败：cause 指向真实出站异常
        IllegalStateException origin = new IllegalStateException("socket closed");
        TrialFailure failure = new TrialFailure("撞限：timeout（运行超时）", LimitHitReasons.TIMEOUT, origin);
        when(react.plan(any(), any(), any(), any(), any())).thenThrow(failure);

        AgentDef agent = new AgentDef();
        agent.setId(7L);
        agent.setRunMode(AgentRunMode.PLAN_AND_EXECUTE.name());
        agent.setRuntimeConfigJson(null);

        Logger logger = (Logger) LoggerFactory.getLogger(PlanTrialExecutor.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            PlanTrialExecutor executor = new PlanTrialExecutor(loader, react, prompts, limitResolver, memory);
            RuntimeException thrown = assertThrows(RuntimeException.class,
                    () -> executor.plan(agent, "原问", "原问", 1L, 2L, null));

            // 失败不能在这里被吞或改写：上层拿到的仍是同一个 TrialFailure
            assertSame(failure, thrown);

            // 规划层只应有一条摘要：无 Throwable，避免同一 cause 栈再印一遍
            assertEquals(1, appender.list.size(), "规划失败只应写一行摘要");
            ILoggingEvent event = appender.list.get(0);
            assertEquals(Level.WARN, event.getLevel());
            assertNull(event.getThrowableProxy(), "上层日志不能再带 Throwable");
            String line = event.getFormattedMessage();
            assertTrue(line.contains("计划生成失败"), line);
            assertTrue(line.contains("agentId=7"), line);
            assertTrue(line.contains("TrialFailure"), line);
            assertTrue(line.contains("IllegalStateException"), line);
            assertTrue(line.contains("socket closed"), line);
        } finally {
            logger.detachAppender(appender);
        }
    }
}
