package com.agenthub.runtime.domain.service;

import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.runtime.domain.model.EffectiveLimits;
import com.agenthub.common.config.RuntimeLimitsProperties;
import com.agenthub.runtime.domain.service.limit.RuntimeLimitResolver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 空覆盖吃 YAML 默认；有覆盖时再与硬顶取 min。
 */
class RuntimeLimitResolverTest {

    private RuntimeLimitResolver resolver;
    private RuntimeLimitsProperties props;

    @BeforeEach
    void setUp() {
        props = new RuntimeLimitsProperties();
        resolver = new RuntimeLimitResolver(props);
    }

    @Test
    void nullAgentUsesDefaults() {
        EffectiveLimits limits = resolver.resolve(null);
        assertEquals(props.getTimeoutMs().getDefault(), limits.timeoutMs());
        assertEquals(props.getMaxRounds().getDefault(), limits.maxRounds());
        assertEquals(props.getToolResultMaxChars().getDefault(), limits.toolResultMaxChars());
    }

    /**
     * 平台默认与硬顶是运行配置页的权威值：整次超时 10 分钟 / 硬顶 20 分钟，
     * 最大轮次 16 / 硬顶 32，工具超时 2 分钟 / 硬顶 5 分钟；未改项保持原值。
     * 留空的 Agent 必须直接拿到这套默认。
     */
    @Test
    void platformDefaultsMatchPageContract() {
        assertEquals(600_000L, props.getTimeoutMs().getDefault());
        assertEquals(1_200_000L, props.getTimeoutMs().getMax());
        assertEquals(16L, props.getMaxRounds().getDefault());
        assertEquals(32L, props.getMaxRounds().getMax());
        assertEquals(120_000L, props.getToolTimeoutMs().getDefault());
        assertEquals(300_000L, props.getToolTimeoutMs().getMax());
        assertEquals(60_000L, props.getLlmTimeoutMs().getDefault());
        assertEquals(120_000L, props.getLlmTimeoutMs().getMax());
        assertEquals(0L, props.getToolMaxRetries().getDefault());
        assertEquals(3L, props.getToolMaxRetries().getMax());
        assertEquals(8_000L, props.getToolResultMaxChars().getDefault());
        assertEquals(32_000L, props.getToolResultMaxChars().getMax());

        EffectiveLimits limits = resolver.resolve(null);
        assertEquals(600_000L, limits.timeoutMs());
        assertEquals(16, limits.maxRounds());
        assertEquals(120_000L, limits.toolTimeoutMs());
    }

    @Test
    void agentOverrideIsCappedByMax() {
        AgentDef agent = new AgentDef();
        agent.setMaxRounds((int) props.getMaxRounds().getMax() + 10);
        agent.setTimeoutMs(props.getTimeoutMs().getDefault());
        EffectiveLimits limits = resolver.resolve(agent);
        assertEquals(props.getMaxRounds().getMax(), limits.maxRounds());
        assertEquals(props.getTimeoutMs().getDefault(), limits.timeoutMs());
    }

    @Test
    void smallerOverrideWins() {
        AgentDef agent = new AgentDef();
        agent.setMaxRounds(2);
        agent.setTimeoutMs(5_000L);
        EffectiveLimits limits = resolver.resolve(agent);
        assertEquals(2, limits.maxRounds());
        assertEquals(5_000L, limits.timeoutMs());
        assertTrue(limits.timeoutMs() <= props.getTimeoutMs().getMax());
    }

    /**
     * 方案整次超时：留空用平台默认，填了与硬顶取小。
     */
    @Test
    void schemeRoundTimeoutUsesDefaultWhenBlankAndCapsWhenSet() {
        assertEquals(props.getTimeoutMs().getDefault(), resolver.schemeRoundTimeoutMs(null));
        assertEquals(600_000L, resolver.schemeRoundTimeoutMs(600_000L));
        assertEquals(props.getTimeoutMs().getMax(), resolver.schemeRoundTimeoutMs(props.getTimeoutMs().getMax() + 1));
    }
}
