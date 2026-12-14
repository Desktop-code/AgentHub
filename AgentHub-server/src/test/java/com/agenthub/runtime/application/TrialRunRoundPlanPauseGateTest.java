package com.agenthub.runtime.application;

import com.agenthub.agent.domain.model.AgentRunMode;
import com.agenthub.agent.domain.model.AgentRuntimeConfig;
import com.agenthub.runtime.domain.model.MaRunSpec;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 试跑页「本轮计划」停等开关的判定边界。所属域：runtime。
 *
 * <p>为什么单独锁这条：停等采集槽原先只看工作台入口，试跑页（DEBUG）不开槽，
 * 子专家询问不会产生等待态，用户下一句就被当成新问题重新判路由，名单中途变长。
 * 判定必须与 {@code SchemeRoundPlanTracker} 的生成条件严格对齐，不能多开也不能少开。
 */
class TrialRunRoundPlanPauseGateTest {

    /**
     * 业务方案 + 路由后串行 + 开关打开：试跑页也应按计划停等 / 续跑。
     */
    @Test
    void businessSchemeWithRoundPlanAllowsPauseOnTrialPage() {
        assertTrue(TrialRunAppService.roundPlanPauseAllowed(
                spec(AgentRuntimeConfig.TEMPLATE_ROUTER_THEN_SEQUENCE, true, false)));
    }

    /**
     * 开关关着的旧方案也按计划停等：入口以外不再读这个开关。
     */
    @Test
    void legacySchemeWithoutToggleStillPauses() {
        assertTrue(TrialRunAppService.roundPlanPauseAllowed(
                spec(AgentRuntimeConfig.TEMPLATE_ROUTER_THEN_SEQUENCE, false, false)));
    }

    /**
     * 智能网关即使误开开关也不停等：入口只识别与分发，不生成计划。
     */
    @Test
    void receptionGatewayNeverPausesForRoundPlan() {
        assertFalse(TrialRunAppService.roundPlanPauseAllowed(
                spec(AgentRuntimeConfig.TEMPLATE_ROUTER_THEN_SEQUENCE, true, true)));
    }

    /**
     * 入口路由模板本身不是业务方案：不停等。
     */
    @Test
    void entryRouterTemplateNeverPausesForRoundPlan() {
        assertFalse(TrialRunAppService.roundPlanPauseAllowed(
                spec(AgentRuntimeConfig.TEMPLATE_ENTRY_ROUTER, true, false)));
    }

    /**
     * 非「路由后串行」的方案同样由方案主排人，停等跟着计划走：不再按模板拒绝。
     */
    @Test
    void nonSerialTemplateStillPausesForRoundPlan() {
        assertTrue(TrialRunAppService.roundPlanPauseAllowed(
                spec(AgentRuntimeConfig.TEMPLATE_ROUTER_PARALLEL, true, false)));
    }

    /**
     * 没有方案执行来源（旧 Agent 试跑）：不走计划停等，避免把普通链误标成待续跑。
     */
    @Test
    void nullSpecNeverPausesForRoundPlan() {
        assertFalse(TrialRunAppService.roundPlanPauseAllowed(null));
    }

    /**
     * 造一个方案执行来源。
     *
     * @param template         协作模式模板码
     * @param roundPlanEnabled 「生成本轮计划」开关
     * @param receptionDefault 是否平台默认接待（智能网关）
     * @return 最小可判定方案
     */
    private static MaRunSpec spec(String template, boolean roundPlanEnabled, boolean receptionDefault) {
        String json = "{\"maTemplate\":\"" + template + "\",\"maRoundPlanEnabled\":" + roundPlanEnabled + "}";
        return new MaRunSpec(7L, "ma_game_team", "游戏研发团队", "从实现到点评", template,
                AgentRuntimeConfig.parse(json, AgentRunMode.ROUTER.name()), List.of(), null, 9L,
                receptionDefault);
    }
}
