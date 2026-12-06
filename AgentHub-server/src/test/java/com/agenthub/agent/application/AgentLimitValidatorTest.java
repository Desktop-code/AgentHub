package com.agenthub.agent.application;

import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.common.error.BizException;
import com.agenthub.common.config.RuntimeLimitsProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 保存运行限制：空可通过，超顶拒绝。
 */
class AgentLimitValidatorTest {

    private AgentLimitValidator validator;
    private RuntimeLimitsProperties props;

    @BeforeEach
    void setUp() {
        props = new RuntimeLimitsProperties();
        validator = new AgentLimitValidator(props);
    }

    @Test
    void nullMeansFollowPlatform() {
        AgentDef agent = new AgentDef();
        validator.apply(agent, null, null, null, null, null, null, null, null, null);
        assertNull(agent.getTimeoutMs());
        assertNull(agent.getMaxRounds());
    }

    @Test
    void withinCapIsStored() {
        AgentDef agent = new AgentDef();
        validator.apply(agent, 60_000L, 4, null, null, null, null, null, null, null);
        assertEquals(60_000L, agent.getTimeoutMs());
        assertEquals(4, agent.getMaxRounds());
    }

    @Test
    void overCapIsRejected() {
        AgentDef agent = new AgentDef();
        long over = props.getMaxRounds().getMax() + 1;
        BizException ex = assertThrows(BizException.class,
                () -> validator.apply(agent, null, (int) over, null, null, null, null, null, null, null));
        assertTrue(ex.getMessage().contains("maxRounds"));
        assertTrue(ex.getMessage().contains("硬顶"));
    }

    /**
     * 新硬顶边界：600000 整次超时可存、1200000 可存、1200001 被拦；
     * 轮次 16 / 32 可存、33 被拦；工具超时 120000 / 300000 可存、300001 被拦。
     * 覆盖旧 300000 / 120000 硬顶下会被前端或后端挡住的真实诉求。
     */
    @Test
    void newCapsAcceptBoundaryAndRejectOverflow() {
        AgentDef agent = new AgentDef();
        validator.apply(agent, 600_000L, 16, 120_000L, 0, 32, 60_000L, 32, 3, 8_000);
        assertEquals(600_000L, agent.getTimeoutMs());
        assertEquals(16, agent.getMaxRounds());
        assertEquals(120_000L, agent.getToolTimeoutMs());

        // 硬顶本身可保存：20 分钟整轮、32 轮、5 分钟工具
        validator.apply(agent, 1_200_000L, 32, 300_000L, 3, 64, 120_000L, 64, 10, 32_000);
        assertEquals(1_200_000L, agent.getTimeoutMs());
        assertEquals(32, agent.getMaxRounds());
        assertEquals(300_000L, agent.getToolTimeoutMs());

        // 超一格即拦：报错带字段名，页面可定位
        BizException timeout = assertThrows(BizException.class, () -> validator.apply(
                new AgentDef(), 1_200_001L, null, null, null, null, null, null, null, null));
        assertTrue(timeout.getMessage().contains("timeoutMs"));
        BizException toolTimeout = assertThrows(BizException.class, () -> validator.apply(
                new AgentDef(), null, null, 300_001L, null, null, null, null, null, null));
        assertTrue(toolTimeout.getMessage().contains("toolTimeoutMs"));
        BizException rounds = assertThrows(BizException.class, () -> validator.apply(
                new AgentDef(), null, 33, null, null, null, null, null, null, null));
        assertTrue(rounds.getMessage().contains("maxRounds"));
    }

    /**
     * 本刀未改的项仍是原硬顶：LLM 超时 120000、工具重试 3、截断 32000。
     * 防止把「避免模型超时」误接到本页或顺手放大未改项。
     */
    @Test
    void untouchedCapsStayAsBefore() {
        BizException llm = assertThrows(BizException.class, () -> validator.apply(
                new AgentDef(), null, null, null, null, null, 120_001L, null, null, null));
        assertTrue(llm.getMessage().contains("llmTimeoutMs"));
        BizException retries = assertThrows(BizException.class, () -> validator.apply(
                new AgentDef(), null, null, null, 4, null, null, null, null, null));
        assertTrue(retries.getMessage().contains("toolMaxRetries"));
        BizException chars = assertThrows(BizException.class, () -> validator.apply(
                new AgentDef(), null, null, null, null, null, null, null, null, 32_001));
        assertTrue(chars.getMessage().contains("toolResultMaxChars"));
    }
}
