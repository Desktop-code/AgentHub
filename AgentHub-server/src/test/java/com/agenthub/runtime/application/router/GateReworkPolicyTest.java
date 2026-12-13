package com.agenthub.runtime.application.router;

import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.agent.domain.model.AgentRoute;
import com.agenthub.runtime.domain.model.AgentChoice;
import com.agenthub.runtime.domain.model.MaGateResult;
import com.agenthub.runtime.domain.model.MaPlanGate;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 检查不通过后的有界回修判定。所属域：runtime 的测试（MA 专用）。
 *
 * <p>不连库、不打模型。钉住四件事：
 * <ol>
 *   <li>通过就继续名单，不通过才交回；</li>
 *   <li>交回对象固定为闸门前面最近的交付者，不由方案主临时选人；</li>
 *   <li>缺结构化结论 / 任务可能理解有误 / 回修到顶都必须停等，不能冒充通过；</li>
 *   <li>回修上限复用闸门声明里的 {@link MaPlanGate#maxRounds()}。</li>
 * </ol>
 */
class GateReworkPolicyTest {

    /**
     * 名单：[询问, 实现, 检查]：闸门声明必须指向「实现」，不指向询问者。
     */
    @Test
    void gateTargetsNearestDelivererBeforeIt() {
        List<MaPlanGate> gates = SchemePlanRoster.gatesOf(roster());
        assertEquals(1, gates.size());
        assertEquals("game_experience_check", gates.get(0).gateKey());
        assertEquals("game_implement", gates.get(0).reworkToKey(), "交回对象是检查前面最近一位交付者");
        assertEquals(2, gates.get(0).maxRounds(), "没有可复用的轮次字段时用默认 2 次");
        assertEquals(MaPlanGate.ON_EXHAUST_STOP, gates.get(0).onExhaust(), "到顶停下问用户，不自动接受");
    }

    /**
     * 锁定声明不因当前候选池缩水而清空：已完成成员不可用时检查仍按快照闸门判定。
     */
    @Test
    void ofLockedKeepsGatesWhenRosterShrinks() {
        List<MaPlanGate> locked = List.of(new MaPlanGate("game_experience_check", "game_implement", 2,
                MaPlanGate.ON_EXHAUST_STOP));
        // 池子里只剩检查：模拟已完成交付者停用后的续跑池
        List<RoutedIntent> shrunk = List.of(roster().get(2));
        GateReworkPolicy policy = GateReworkPolicy.ofLocked(locked, shrunk);
        assertTrue(policy.hasGates(), "不能因名单不完整静默 List.of()");
        assertEquals(GateReworkPolicy.Action.REWORK, policy.decide("game_experience_check",
                new MaGateResult(MaGateResult.FAIL, List.of("缺项"), "缺项未补"), 0).action());
        assertEquals(null, policy.intentOf("game_implement"),
                "交回目标不可定位时 intentOf 为空，由执行层明确失败");
    }

    /**
     * PASS：继续名单，不产生补课、不弹选项。
     */
    @Test
    void passContinuesRoster() {
        GateReworkPolicy policy = GateReworkPolicy.of(roster());
        GateReworkPolicy.Decision decision = policy.decide("game_experience_check",
                new MaGateResult(MaGateResult.PASS, List.of(), "规则都满足"), 0);
        assertEquals(GateReworkPolicy.Action.PASS, decision.action());
        assertEquals(null, decision.choice());
        assertTrue(policy.hasGates());
        assertTrue(policy.isGate(policy.intentOf("game_experience_check")));
        assertFalse(policy.isGate(policy.intentOf("game_implement")));
    }

    /**
     * FAIL 带未满足条件且未到上限：交回补课。
     */
    @Test
    void failWithUnmetReworksBeforeLimit() {
        GateReworkPolicy policy = GateReworkPolicy.of(roster());
        GateReworkPolicy.Decision decision = policy.decide("game_experience_check",
                new MaGateResult(MaGateResult.FAIL, List.of("棋盘不是 3×3", "没有平局判定"), "两项都没满足"), 0);
        assertEquals(GateReworkPolicy.Action.REWORK, decision.action());
    }

    /**
     * 到达上限仍不通过：停等问用户，不继续自动打回。
     */
    @Test
    void failAtLimitPausesForUser() {
        GateReworkPolicy policy = GateReworkPolicy.of(roster());
        GateReworkPolicy.Decision decision = policy.decide("game_experience_check",
                new MaGateResult(MaGateResult.FAIL, List.of("没有再来一局"), "还缺再来一局"), 2);
        assertEquals(GateReworkPolicy.Action.PAUSE, decision.action());
        assertNotNull(decision.choice(), "到顶必须给用户可点的选择");
        assertTrue(decision.choice().options().size() >= 2, "不能出现点了没人接的单按钮");
    }

    /**
     * 到顶卡已经用过「再判一次」：仍不通过时按结论收束，不能再弹出同一张卡。
     */
    @Test
    void capRecheckUsedConcludesInsteadOfRepeatingCard() {
        GateReworkPolicy policy = GateReworkPolicy.of(roster());
        GateReworkPolicy.Decision decision = policy.decide("game_experience_check",
                new MaGateResult(MaGateResult.FAIL, List.of("没有再来一局"), "还缺再来一局"), 2, 0, true);

        assertEquals(GateReworkPolicy.Action.CONCLUDE, decision.action(),
                "到顶卡只能出现一次，用过之后再失败按结论收束");
        assertNotNull(decision.choice(), "保留原始到顶选项只作动态补人来源，不再推给用户");
    }

    /**
     * 任务可能理解有误：停等问用户，不擅自打回、不换人。
     */
    @Test
    void needUserPausesInsteadOfReworking() {
        GateReworkPolicy policy = GateReworkPolicy.of(roster());
        GateReworkPolicy.Decision decision = policy.decide("game_experience_check",
                new MaGateResult(MaGateResult.NEED_USER, List.of(), "用户说的「再来一局」是指重开还是撤销？"), 0);
        assertEquals(GateReworkPolicy.Action.PAUSE, decision.action());
        assertEquals("NEED_USER", decision.note(), "有原因但还没有问题和选项，执行层改走缺结论卡");
        assertEquals(null, decision.choice(), "不替检查编造按钮");
    }

    /**
     * 通过但没写原因：不能当成通过，按缺结论停等。
     */
    @Test
    void passWithoutReasonPauses() {
        GateReworkPolicy policy = GateReworkPolicy.of(roster());
        GateReworkPolicy.Decision decision = policy.decide("game_experience_check",
                new MaGateResult(MaGateResult.PASS, List.of(), ""), 0);
        assertEquals(GateReworkPolicy.Action.PAUSE, decision.action());
        assertNotNull(decision.choice());
        assertTrue(decision.choice().question().contains("检查没有给出可执行的验收结论"));
    }

    /**
     * 不通过列了缺口但没写原因：同样按缺结论停等，不先交回。
     */
    @Test
    void failWithoutReasonPauses() {
        GateReworkPolicy policy = GateReworkPolicy.of(roster());
        GateReworkPolicy.Decision decision = policy.decide("game_experience_check",
                new MaGateResult(MaGateResult.FAIL, List.of("没有平局判定"), "  "), 0);
        assertEquals(GateReworkPolicy.Action.PAUSE, decision.action());
        assertTrue(decision.choice().question().contains("检查没有给出可执行的验收结论"));
    }

    /**
     * 只开口、没有结构化结论：不能当成通过，也不能擅自派回。
     */
    @Test
    void missingStructuredResultIsNotPass() {
        GateReworkPolicy policy = GateReworkPolicy.of(roster());
        GateReworkPolicy.Decision decision = policy.decide("game_experience_check", null, 0);
        assertEquals(GateReworkPolicy.Action.PAUSE, decision.action());
        assertNotNull(decision.choice());
        assertTrue(decision.choice().find(GateReworkPolicy.OPTION_RETRY).isPresent());
        assertTrue(decision.choice().find(GateReworkPolicy.OPTION_HOLD).isPresent());
    }

    /**
     * 缺结论重新检查到顶：选项里不能再只剩会空转的「重新检查」。
     */
    @Test
    void missingRetryCapDropsBareRetry() {
        GateReworkPolicy policy = GateReworkPolicy.of(roster());
        GateReworkPolicy.Decision decision = policy.decide("game_experience_check", null, 0,
                GateReworkPolicy.DEFAULT_MISSING_RETRIES);
        assertEquals(GateReworkPolicy.Action.PAUSE, decision.action());
        assertNotNull(decision.choice());
        assertTrue(decision.choice().find(GateReworkPolicy.OPTION_RETRY).isEmpty(),
                "到顶后不能再只靠重新检查空转");
        assertTrue(decision.choice().find(GateReworkPolicy.OPTION_HOLD).isPresent());
        assertTrue(decision.choice().find(GateReworkPolicy.OPTION_ADJUST).isPresent());
    }

    /**
     * 「先停在这里」与「不做了」都应识别为真正停住。
     */
    @Test
    void holdAndStopIntentAreDetected() {
        AgentChoice missing = GateReworkPolicy.missingChoice(0);
        assertTrue(GateReworkPolicy.shouldStopWait(missing, GateReworkPolicy.OPTION_HOLD, ""));
        assertTrue(GateReworkPolicy.shouldStopWait(missing, "", "不做了，就这样吧"));
        assertFalse(GateReworkPolicy.shouldStopWait(missing, GateReworkPolicy.OPTION_RETRY, ""));
        assertTrue(GateReworkPolicy.isRetryOption(missing, GateReworkPolicy.OPTION_RETRY, ""));
    }

    /**
     * FAIL 但没有一条未满足条件：无缺口可补，先停等补结果。
     */
    @Test
    void failWithoutUnmetPauses() {
        GateReworkPolicy policy = GateReworkPolicy.of(roster());
        GateReworkPolicy.Decision decision = policy.decide("game_experience_check",
                new MaGateResult(MaGateResult.FAIL, List.of(), "就是不行"), 0);
        assertEquals(GateReworkPolicy.Action.PAUSE, decision.action());
    }

    /**
     * 没有闸门的名单：不启用回修，成员按原节奏继续。
     */
    @Test
    void rosterWithoutGateHasNoRework() {
        List<RoutedIntent> plain = List.of(intent("game_ask_language", "询问实现语言"),
                intent("game_implement", "游戏实现"));
        GateReworkPolicy policy = GateReworkPolicy.of(plain);
        assertFalse(policy.hasGates());
        // 没有声明时即使拿到 FAIL 也按通过处理：没有闸门就没有回修语义
        assertEquals(GateReworkPolicy.Action.PASS,
                policy.decide("game_implement", new MaGateResult(MaGateResult.FAIL,
                        List.of("缺棋盘"), ""), 0).action());
    }

    /**
     * 交回 / 复检的短交接文案：只在这两句话里点人，不出现「路由 / 派发」。
     */
    @Test
    void handoffLinesNameTheMember() {
        assertEquals("未通过检查，交回游戏实现", GateReworkTexts.reworkLine("游戏实现"));
        assertEquals("修复完成，交给游戏体验检查复检", GateReworkTexts.recheckLine("游戏体验检查"));
        assertFalse(GateReworkTexts.reworkLine("").contains("null"));
    }

    private static List<RoutedIntent> roster() {
        return List.of(
                intent("game_ask_language", "询问实现语言"),
                intent("game_implement", "游戏实现"),
                intent("game_experience_check", "游戏体验检查"));
    }

    /**
     * 造一位方案候选；简介决定闸门 / 询问角色。
     *
     * @param routeKey 路由键
     * @param name     展示名
     * @return 带执行意图的成员
     */
    private static RoutedIntent intent(String routeKey, String name) {
        AgentRoute route = new AgentRoute();
        route.setId((long) Math.abs(routeKey.hashCode()));
        route.setRouteKey(routeKey);
        route.setSortOrder(10 + Math.abs(routeKey.hashCode() % 50));
        AgentDef agent = new AgentDef();
        agent.setId(100L + Math.abs(routeKey.hashCode() % 1000));
        agent.setName(name);
        agent.setDescription(descriptionOf(routeKey));
        Candidate candidate = new Candidate(route, agent);
        return new RoutedIntent(candidate, "子问", "判定", null);
    }

    /**
     * 角色标记只认职责简介：检查 / 询问 / 交付各一份写法。
     *
     * @param routeKey 路由键
     * @return 简介
     */
    private static String descriptionOf(String routeKey) {
        if (routeKey.contains("ask")) {
            return "只负责询问用户想用哪种语言，不写代码";
        }
        if (routeKey.contains("check")) {
            return "按验收标准检查实现，缺项只列清单";
        }
        return "按确认的语言写代码，输出完整可运行程序";
    }
}
