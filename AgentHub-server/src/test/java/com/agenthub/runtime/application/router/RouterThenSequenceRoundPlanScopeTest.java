package com.agenthub.runtime.application.router;

import com.agenthub.agent.domain.model.AgentRunMode;
import com.agenthub.agent.domain.model.AgentRuntimeConfig;
import com.agenthub.runtime.domain.model.MaRunSpec;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 本轮计划的层级判定。所属域：runtime 的测试。
 *
 * <p>为什么单独锁这条：主页对话挂的是入口网关，真正执行业务方案的是嵌套一层的方案拓扑。
 * 如果计划只在 depth=0 生成，主页永远没有计划卡；而停等能力已按「外层单链」开到了 depth=1，
 * 就会出现「能停住、没计划、回复后重新选人」的错位。
 *
 * <p>同时必须守住反向边界：多分支外层、两层业务方案嵌套、depth>=2 都不生成计划，
 * 避免把无法完整恢复的兄弟分支写进计划卡。
 */
class RouterThenSequenceRoundPlanScopeTest {

    /**
     * 根层业务方案：与改前一致，正常生成。
     */
    @Test
    void rootBusinessSchemeAlwaysAllowed() {
        assertTrue(RouterThenSequenceTopology.planAllowedAtDepth(
                spec(false, true), runtime(true), 0, false, false));
    }

    /**
     * 外层单链 + 尚未绑定计划：主页嵌套一层的业务方案允许生成计划。
     */
    @Test
    void singleChainNestedBusinessSchemeAllowed() {
        assertTrue(RouterThenSequenceTopology.planAllowedAtDepth(
                spec(false, true), runtime(true), 1, true, false));
    }

    /**
     * 外层多分支：停等快照覆盖不了兄弟分支，不允许生成计划。
     */
    @Test
    void multiBranchOuterChainRejected() {
        assertFalse(RouterThenSequenceTopology.planAllowedAtDepth(
                spec(false, true), runtime(true), 1, false, false));
    }

    /**
     * 外层已绑定计划：本刀不支持两层业务方案各带一张计划，不能覆盖外层。
     */
    @Test
    void nestedPlanOverExistingPlanRejected() {
        assertFalse(RouterThenSequenceTopology.planAllowedAtDepth(
                spec(false, true), runtime(true), 1, true, true));
    }

    /**
     * 更深嵌套不在本刀验收范围，继续不生成。
     */
    @Test
    void deeperNestingRejected() {
        assertFalse(RouterThenSequenceTopology.planAllowedAtDepth(
                spec(false, true), runtime(true), 2, true, false));
    }

    /**
     * 智能网关不生成计划：入口只识别与分发。
     */
    @Test
    void receptionGatewayRejected() {
        assertFalse(RouterThenSequenceTopology.planAllowedAtDepth(
                spec(true, true), runtime(true), 0, false, false));
    }

    /**
     * 入口路由模板本身不是业务方案。
     */
    @Test
    void entryRouterTemplateRejected() {
        assertFalse(RouterThenSequenceTopology.planAllowedAtDepth(
                spec(false, true, AgentRuntimeConfig.TEMPLATE_ENTRY_ROUTER), runtime(true), 0, false, false));
    }

    /**
     * 库里的「生成本轮计划」关着也照排：入口以外的业务方案不再读这个开关。
     *
     * <p>旧口径是「开关关就不排计划、按判路由组名单」，现在入口以外一律由方案主排人，
     * 开关只作为库内残留标记，不影响是否生成计划。
     */
    @Test
    void roundPlanSwitchOffStillPlans() {
        assertTrue(RouterThenSequenceTopology.planAllowedAtDepth(
                spec(false, false), runtime(false), 0, false, false));
    }

    /**
     * 非「路由后串行」模板同样由方案主排人：不再按协作模式决定是否排计划。
     */
    @Test
    void nonSerialTemplateStillPlans() {
        assertTrue(RouterThenSequenceTopology.planAllowedAtDepth(
                spec(false, true, AgentRuntimeConfig.TEMPLATE_ROUTER_PARALLEL), runtime(true), 0, false, false));
    }

    /**
     * 造一个方案执行来源。
     *
     * @param receptionDefault 是否平台默认接待（智能网关）
     * @param roundPlanEnabled 「生成本轮计划」开关
     * @param template         协作模式模板码
     * @return 最小可判定方案
     */
    private static MaRunSpec spec(boolean receptionDefault, boolean roundPlanEnabled, String template) {
        String json = "{\"maTemplate\":\"" + template + "\",\"maRoundPlanEnabled\":" + roundPlanEnabled + "}";
        return new MaRunSpec(7L, "ma_game_team", "游戏研发团队", "从实现到点评", template,
                AgentRuntimeConfig.parse(json, AgentRunMode.ROUTER.name()), List.of(), null, 9L,
                receptionDefault);
    }

    /**
     * 业务方案默认模板。
     */
    private static MaRunSpec spec(boolean receptionDefault, boolean roundPlanEnabled) {
        return spec(receptionDefault, roundPlanEnabled, AgentRuntimeConfig.TEMPLATE_ROUTER_THEN_SEQUENCE);
    }

    /**
     * 已归一化的串行运行时配置。
     *
     * @param roundPlanEnabled 是否打开本轮计划
     * @return 运行时配置
     */
    private static AgentRuntimeConfig runtime(boolean roundPlanEnabled) {
        String json = "{\"maTemplate\":\"" + AgentRuntimeConfig.TEMPLATE_ROUTER_THEN_SEQUENCE + "\","
                + "\"maRoundPlanEnabled\":" + roundPlanEnabled + "}";
        return AgentRuntimeConfig.parse(json, AgentRunMode.ROUTER.name());
    }
}
