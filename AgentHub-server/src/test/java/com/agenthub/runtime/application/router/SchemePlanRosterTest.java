package com.agenthub.runtime.application.router;

import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.agent.domain.model.AgentRoute;
import com.agenthub.runtime.domain.model.MaPlanGate;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 方案成员角色口径的窄测。所属域：runtime（路由后串行，MA 专用）。
 *
 * <p>本轮计划已改由方案主生成，本类不再测「代码组名单」；只锁定执行期仍复用的角色判断：
 * 询问 / 交付 / 闸门，以及按锁定计划生成闸门回修声明。
 */
class SchemePlanRosterTest {

    /**
     * 名称或简介命中「询问 / 先确认」即视为只确认不交付。
     */
    @Test
    void askOnlyIsRecognizedByNameAndDescription() {
        assertTrue(SchemePlanRoster.isAskOnly(candidate("ask", 10, "询问实现语言", "先问清语言")));
        assertTrue(SchemePlanRoster.isAskOnly(candidate("confirm", 20, "需求确认", "只负责确认范围")));
        assertFalse(SchemePlanRoster.isAskOnly(candidate("impl", 30, "游戏实现", "写完整可运行程序")));
    }

    /**
     * 除询问与闸门外，计划上的普通成员都要交一句话结论。
     */
    @Test
    void conclusionRequiredForNormalMembersOnly() {
        assertFalse(SchemePlanRoster.requiresMemberConclusion(
                candidate("ask", 10, "询问实现语言", "只负责询问")));
        assertFalse(SchemePlanRoster.requiresMemberConclusion(
                gated("qa", 20, "质量守门人", "验收交付")));
        assertTrue(SchemePlanRoster.requiresMemberConclusion(
                candidate("impl", 30, "游戏实现", "写代码")));
        assertTrue(SchemePlanRoster.requiresMemberConclusion(
                candidate("review", 40, "体验点评", "写一句总评")));
    }

    /**
     * 显式闸门标记优先；名称带「点评 / 设计 / 说明」的成员不按关键词误判成闸门。
     */
    @Test
    void gateMarkerWinsAndNonGateNamesAreExcluded() {
        assertTrue(SchemePlanRoster.isGate(gated("qa_bot", 10, "QA_Bot", "对最终产物做验收")));
        assertTrue(SchemePlanRoster.isGate(candidate("check", 20, "游戏体验检查", "检查可玩性")));
        assertFalse(SchemePlanRoster.isGate(candidate("design", 30, "界面设计", "走查视觉")));
        assertFalse(SchemePlanRoster.isGate(candidate("ask", 40, "询问实现语言", "只负责询问")));
        assertFalse(SchemePlanRoster.isGate(candidate("impl", 50, "游戏实现", "写完整代码")));
    }

    /**
     * 闸门声明交回它前面最近一位非闸门、非询问型成员。
     */
    @Test
    void gatesReworkToNearestDeliverer() {
        Candidate ask = candidate("ask", 10, "询问实现语言", "只负责询问");
        Candidate impl = candidate("impl", 20, "游戏实现", "写完整可运行程序");
        Candidate qa = gated("qa", 30, "质量守门人", "验收交付");
        List<RoutedIntent> plan = List.of(intent(ask), intent(impl), intent(qa));

        List<MaPlanGate> gates = SchemePlanRoster.gatesOf(plan);

        assertEquals(1, gates.size());
        assertEquals("qa", gates.get(0).gateKey());
        assertEquals("impl", gates.get(0).reworkToKey());
    }

    /**
     * 闸门前只有询问者时没有可交回对象，不生成空回修声明。
     */
    @Test
    void gateWithoutDelivererHasNoReworkTarget() {
        Candidate ask = candidate("ask", 10, "询问实现语言", "只负责询问");
        Candidate qa = gated("qa", 20, "质量守门人", "验收交付");

        assertTrue(SchemePlanRoster.gatesOf(List.of(intent(ask), intent(qa))).isEmpty());
    }

    /**
     * 造一位方案候选：路由键、排序、展示名与职责简介。
     *
     * @param routeKey    路由键
     * @param sortOrder   排序
     * @param name        展示名
     * @param description 职责简介
     * @return 候选
     */
    private static Candidate candidate(String routeKey, int sortOrder, String name, String description) {
        return build(routeKey, sortOrder, name, description, null);
    }

    /**
     * 造一位显式打了闸门标记的候选。
     *
     * @param routeKey    路由键
     * @param sortOrder   排序
     * @param name        展示名
     * @param description 职责简介
     * @return 候选（gate=true）
     */
    private static Candidate gated(String routeKey, int sortOrder, String name, String description) {
        return build(routeKey, sortOrder, name, description, Boolean.TRUE);
    }

    /**
     * 造候选的公共装配。
     *
     * @param routeKey    路由键
     * @param sortOrder   排序
     * @param name        展示名
     * @param description 职责简介
     * @param gate        显式闸门标记；null 表示按关键词兜底
     * @return 候选
     */
    private static Candidate build(String routeKey, int sortOrder, String name, String description, Boolean gate) {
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

    /**
     * @param candidate 候选
     * @return 普通意图
     */
    private static RoutedIntent intent(Candidate candidate) {
        return new RoutedIntent(candidate, "任务", "", null);
    }
}
