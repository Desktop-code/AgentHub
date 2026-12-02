package com.agenthub.runtime.application.router;

import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.agent.domain.model.AgentRoute;
import com.agenthub.runtime.domain.model.MaPlanGate;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 第一版本轮计划名单生成的窄测。所属域：runtime（路由后串行，MA 专用）。
 *
 * <p>锁定的口径：
 * <ol>
 *   <li>判路由只点询问、只点实现、或两者都点，第一版计划都写成「询问在前、实现在后」；</li>
 *   <li>只有命中落在交付段内才采用交付段，任务没分给这段流水线时不硬塞询问；</li>
 *   <li>交付者之后的命中（如点评）按方案顺序接在尾部，不丢判路由结论；</li>
 *   <li>受 maxRouteChildren 约束时保留询问与交付者；没有角色标记 / 没有询问者时退回原命中。</li>
 * </ol>
 */
class SchemePlanRosterTest {

    /**
     * 复现现网：判路由只点了「询问实现语言」，计划也必须带出「游戏实现」，且询问在前。
     */
    @Test
    void askOnlyHitIsPromotedToAskThenDeliverer() {
        Candidate ask = candidate("game_ask_language", 10, "询问实现语言",
                "只负责询问用户想用哪种语言，不写代码");
        Candidate implement = candidate("game_implement", 20, "游戏实现",
                "按确认的语言写代码，输出完整可运行程序");
        List<Candidate> candidates = List.of(ask, implement);

        List<RoutedIntent> planned = SchemePlanRoster.compose(
                List.of(intent(ask, "先问实现语言")), candidates, "做一局井字棋", 5);

        assertEquals(List.of("game_ask_language", "game_implement"), keys(planned));
        // 命中过的询问者沿用判路由子问；补入的实现者拿完整用户原文
        assertEquals("先问实现语言", planned.get(0).subQuery());
        assertEquals("做一局井字棋", planned.get(1).subQuery());
    }

    /**
     * 这一刀的核心：判路由看起来直接点了「游戏实现」，计划里仍要先上「询问实现语言」。
     */
    @Test
    void delivererOnlyHitStillStartsWithAsk() {
        Candidate ask = candidate("game_ask_language", 10, "询问实现语言", "只负责询问实现语言");
        Candidate implement = candidate("game_implement", 20, "游戏实现", "写代码，输出完整源码");

        List<RoutedIntent> planned = SchemePlanRoster.compose(
                List.of(intent(implement, "实现游戏")), List.of(ask, implement), "做一局井字棋", 5);

        assertEquals(List.of("game_ask_language", "game_implement"), keys(planned));
        assertEquals("做一局井字棋", planned.get(0).subQuery(), "补入的询问者要看到完整交付要求");
        assertEquals("实现游戏", planned.get(1).subQuery(), "命中的实现者沿用判路由子问");
    }

    /**
     * 判路由同时点了询问与实现：第一版计划仍是同一份 [询问, 实现]，不因命中顺序改变。
     */
    @Test
    void bothHitsKeepAskBeforeDeliverer() {
        Candidate ask = candidate("game_ask_language", 10, "询问实现语言", "只负责询问实现语言");
        Candidate implement = candidate("game_implement", 20, "游戏实现", "写代码");

        List<RoutedIntent> planned = SchemePlanRoster.compose(
                List.of(intent(implement), intent(ask)), List.of(implement, ask), "做一局井字棋", 5);

        assertEquals(List.of("game_ask_language", "game_implement"), keys(planned));
    }

    /**
     * 询问与实现之间的设计成员按方案顺序保留；询问仍在前。
     */
    @Test
    void designBetweenAskAndDelivererIsKept() {
        Candidate ask = candidate("game_ask_language", 10, "询问实现语言", "只负责询问实现语言");
        Candidate design = candidate("game_play_design", 20, "游戏玩法设计", "设计规则与胜负判定");
        Candidate implement = candidate("game_implement", 30, "游戏实现", "写代码");

        List<RoutedIntent> planned = SchemePlanRoster.compose(
                List.of(intent(ask)), List.of(ask, design, implement), "做一局井字棋", 5);

        assertEquals(List.of("game_ask_language", "game_play_design", "game_implement"), keys(planned));
    }

    /**
     * 名称带「实现」的设计成员不能抢成交付段终点：真正的「游戏实现」仍要在段内。
     */
    @Test
    void designNameContainingImplementIsNotDeliveryEnd() {
        Candidate ask = candidate("game_ask_language", 10, "询问实现语言", "先了解偏好");
        Candidate design = candidate("game_play_design", 20, "实现方案设计", "设计规则与胜负判定");
        Candidate implement = candidate("game_implement", 30, "游戏实现", "按选择产出成品");

        List<RoutedIntent> planned = SchemePlanRoster.compose(
                List.of(intent(ask)), List.of(ask, design, implement), "做一局井字棋", 5);

        assertEquals(List.of("game_ask_language", "game_play_design", "game_implement"), keys(planned));
    }

    /**
     * 排在询问之前的设计成员不因命中而回塞：交付段从询问开始，保证询问在先。
     */
    @Test
    void designBeforeAskIsNotForcedBack() {
        Candidate design = candidate("game_play_design", 10, "游戏玩法设计", "设计规则");
        Candidate ask = candidate("game_ask_language", 20, "询问实现语言", "只负责询问实现语言");
        Candidate implement = candidate("game_implement", 30, "游戏实现", "写代码");

        List<RoutedIntent> planned = SchemePlanRoster.compose(
                List.of(intent(implement)), List.of(design, ask, implement), "做一局井字棋", 5);

        assertEquals(List.of("game_ask_language", "game_implement"), keys(planned));
    }

    /**
     * 交付者之后的命中（如点评）按方案顺序接在计划尾部，不丢判路由结论。
     */
    @Test
    void reviewHitAfterDelivererIsAppended() {
        Candidate ask = candidate("game_ask_language", 10, "询问实现语言", "只负责询问实现语言");
        Candidate implement = candidate("game_implement", 20, "游戏实现", "写代码");
        Candidate review = candidate("play_review", 30, "游戏点评", "点评成品体验");

        List<RoutedIntent> planned = SchemePlanRoster.compose(
                List.of(intent(implement), intent(review)),
                List.of(ask, implement, review), "做一局井字棋", 5);

        assertEquals(List.of("game_ask_language", "game_implement", "play_review"), keys(planned));
    }

    /**
     * 判路由只点了交付段之外的点评：不硬塞询问步，原样沿用命中。
     */
    @Test
    void reviewOnlyHitFallsBackToRouted() {
        Candidate ask = candidate("game_ask_language", 10, "询问实现语言", "只负责询问实现语言");
        Candidate implement = candidate("game_implement", 20, "游戏实现", "写代码");
        Candidate review = candidate("play_review", 30, "游戏点评", "点评成品体验");
        List<RoutedIntent> routed = List.of(intent(review));

        List<RoutedIntent> planned = SchemePlanRoster.compose(
                routed, List.of(ask, implement, review), "点评一下", 5);

        assertSame(routed, planned);
    }

    /**
     * 候选没有询问 / 交付标记：退回判路由命中，行为与改前一致。
     */
    @Test
    void noRoleMarkersFallsBackToRouted() {
        Candidate first = candidate("expert_a", 10, "专家甲", null);
        Candidate second = candidate("expert_b", 20, "专家乙", null);
        List<RoutedIntent> routed = List.of(intent(first), intent(second));

        List<RoutedIntent> planned = SchemePlanRoster.compose(
                routed, List.of(first, second), "做一个游戏", 5);

        assertSame(routed, planned);
    }

    /**
     * 现网短名本身就是可靠角色信号：简介里没写「只负责询问 / 写代码」也要能识别。
     *
     * <p>复现「询问实现语言」简介只写偏好说明、「游戏实现」简介只写产出成品的情况：
     * 旧尾部补齐只读简介，会退回 1 步；新名单必须仍写出询问 + 实现。
     */
    @Test
    void shortNamesAloneIdentifyAskAndDeliverer() {
        Candidate ask = candidate("game_ask_language", 10, "询问实现语言", "先了解用户的实现偏好");
        Candidate implement = candidate("game_implement", 20, "游戏实现", "按用户的选择产出成品");
        Candidate review = candidate("play_review", 30, "游戏点评", "点评成品体验");

        List<RoutedIntent> planned = SchemePlanRoster.compose(
                List.of(intent(ask)), List.of(ask, implement, review), "做一局井字棋", 5);

        assertEquals(List.of("game_ask_language", "game_implement"), keys(planned));
        assertTrue(SchemePlanRoster.isAskOnly(ask), "短名「询问…」必须与续跑共用同一询问口径");
    }

    /**
     * 没有询问者（只有交付者）：没有可识别的「先确认」段，退回命中。
     */
    @Test
    void noAskerFallsBackToRouted() {
        Candidate implement = candidate("game_implement", 10, "游戏实现", "写代码");
        Candidate review = candidate("play_review", 20, "游戏点评", "点评成品体验");
        List<RoutedIntent> routed = List.of(intent(implement));

        List<RoutedIntent> planned = SchemePlanRoster.compose(
                routed, List.of(implement, review), "做一个游戏", 5);

        assertSame(routed, planned);
    }

    /**
     * 上限装不下完整交付段时，保留「询问 + 交付者」，先舍中间成员。
     */
    @Test
    void capKeepsAskAndDeliverer() {
        Candidate ask = candidate("game_ask_language", 10, "询问实现语言", "只负责询问实现语言");
        Candidate design = candidate("game_play_design", 20, "游戏玩法设计", "设计规则");
        Candidate implement = candidate("game_implement", 30, "游戏实现", "写代码");

        List<RoutedIntent> planned = SchemePlanRoster.compose(
                List.of(intent(implement)), List.of(ask, design, implement), "做一局井字棋", 2);

        assertEquals(List.of("game_ask_language", "game_implement"), keys(planned));
    }

    /**
     * 上限小于 2 时单步链无法交接，退回命中，不越过上限硬塞。
     */
    @Test
    void capBelowTwoFallsBackToRouted() {
        Candidate ask = candidate("game_ask_language", 10, "询问实现语言", "只负责询问实现语言");
        Candidate implement = candidate("game_implement", 20, "游戏实现", "写代码");
        List<RoutedIntent> routed = List.of(intent(ask));

        List<RoutedIntent> planned = SchemePlanRoster.compose(
                routed, List.of(ask, implement), "做一局井字棋", 1);

        assertSame(routed, planned);
    }

    /**
     * 候选装载顺序与 sort_order 不一致时，仍按 sort_order 决定交付段顺序。
     */
    @Test
    void sortOrderNotListOrder() {
        Candidate ask = candidate("game_ask_language", 10, "询问实现语言", "只负责询问实现语言");
        Candidate implement = candidate("game_implement", 20, "游戏实现", "写代码");
        Candidate review = candidate("play_review", 30, "游戏点评", "点评成品体验");

        List<RoutedIntent> planned = SchemePlanRoster.compose(
                List.of(intent(ask)), List.of(review, implement, ask), "做一局井字棋", 5);

        assertEquals(List.of("game_ask_language", "game_implement"), keys(planned));
    }

    /**
     * 检查者简介里的「读源码 / 不改出完整代码」不能被当成交付终点。
     */
    @Test
    void checkerIsNotMistakenForDeliverer() {
        Candidate ask = candidate("game_ask_language", 10, "询问实现语言", "只负责询问实现语言");
        Candidate check = candidate("game_experience_check", 20, "游戏体验检查",
                "先读本轮实现落盘的源码，再走查；有问题只列清单，不改出一份完整代码");
        Candidate implement = candidate("game_implement", 30, "游戏实现", "写代码，输出完整源码");

        List<RoutedIntent> planned = SchemePlanRoster.compose(
                List.of(intent(ask)), List.of(ask, check, implement), "做一局井字棋", 5);

        assertEquals(List.of("game_ask_language", "game_experience_check", "game_implement"), keys(planned));
    }

    /**
     * 「不写代码」这类否定说法不能算交付：没有真正交付者时不补半截名单。
     */
    @Test
    void negationIsNotTreatedAsDelivery() {
        Candidate ask = candidate("game_ask_language", 10, "询问实现语言", "只负责询问，不写代码");
        Candidate design = candidate("game_design", 20, "游戏玩法设计", "设计规则与胜负判定");
        List<RoutedIntent> routed = List.of(intent(ask));

        List<RoutedIntent> planned = SchemePlanRoster.compose(
                routed, List.of(ask, design), "做一局井字棋", 5);

        assertSame(routed, planned);
    }

    /**
     * 空命中 / 空候选不做任何处理。
     */
    @Test
    void emptyInputsStayEmpty() {
        Candidate ask = candidate("game_ask_language", 10, "询问实现语言", "只负责询问");
        assertEquals(List.of(), SchemePlanRoster.compose(List.of(), List.of(ask), "问", 5));
        List<RoutedIntent> routed = List.of(intent(ask));
        assertSame(routed, SchemePlanRoster.compose(routed, List.of(), "问", 5));
    }

    /**
     * 计划与停等续跑共用同一套「询问 / 交付」判断。
     */
    @Test
    void askOnlyMarkerIsSharedWithResume() {
        Candidate ask = candidate("game_ask_language", 10, "询问实现语言", "只负责询问实现语言");
        Candidate implement = candidate("game_implement", 20, "游戏实现", "写代码");

        assertTrue(SchemePlanRoster.isAskOnly(ask));
        assertFalse(SchemePlanRoster.isAskOnly(implement));
        assertFalse(SchemePlanRoster.requiresMemberConclusion(ask));
        assertTrue(SchemePlanRoster.requiresMemberConclusion(implement));
        assertTrue(SchemePlanRoster.requiresMemberConclusion(
                candidate("game_design", 15, "游戏玩法设计", "设计规则")));
        assertFalse(SchemePlanRoster.requiresMemberConclusion(
                candidate("game_experience_check", 30, "游戏体验检查", "验收")));
        // 点评排在检查之后、不是闸门，但也要交一句总评：否则收口汇总里最后一位的结论缺席
        assertTrue(SchemePlanRoster.requiresMemberConclusion(
                candidate("game_review", 40, "游戏点评", "点评成品体验")));
        assertFalse(SchemePlanRoster.isGate(candidate("game_review", 40, "游戏点评", "点评成品体验")),
                "要交结论不等于闸门：点评不参与回修、也不生成闸门声明");
    }

    /**
     * 这一刀的核心：方案里配好的检查角色即使没被路由命中，也必须接在交付者之后。
     *
     * <p>分别覆盖「只点询问」「只点交付」「询问与交付都点」三种命中；三种名单都应是
     * 询问在前、交付在后、检查收尾，不能因为这次路由没点检查就丢掉验收。
     */
    @Test
    void configuredCheckGateIsAddedAfterDelivererEvenWhenNotHit() {
        Candidate ask = candidate("game_ask_language", 10, "询问实现语言", "只负责询问实现语言");
        Candidate implement = candidate("game_implement", 20, "游戏实现", "写代码");
        Candidate check = candidate("game_experience_check", 30, "游戏体验检查", "验收实现是否满足要求");
        List<Candidate> candidates = List.of(ask, implement, check);

        List<String> expected = List.of("game_ask_language", "game_implement", "game_experience_check");
        assertEquals(expected, keys(SchemePlanRoster.compose(
                List.of(intent(ask)), candidates, "做一局井字棋", 5)));
        assertEquals(expected, keys(SchemePlanRoster.compose(
                List.of(intent(implement)), candidates, "做一局井字棋", 5)));
        assertEquals(expected, keys(SchemePlanRoster.compose(
                List.of(intent(ask), intent(implement)), candidates, "做一局井字棋", 5)));
        // 补入的检查看到用户完整验收要求，而不是半个子问
        assertEquals("做一局井字棋", SchemePlanRoster.compose(
                List.of(intent(ask)), candidates, "做一局井字棋", 5).get(2).subQuery());
    }

    /**
     * 闸门标记至少覆盖检查 / 验收 / 评审 / 测试；设计 / 说明 / 点评不算必须上场的闸门。
     */
    @Test
    void gateMarkersCoverCheckAcceptanceReviewAndTestOnly() {
        assertTrue(SchemePlanRoster.isGate(candidate("check", 10, "游戏体验检查", "按验收标准检查实现")));
        assertTrue(SchemePlanRoster.isGate(candidate("accept", 20, "交付验收", "输出验收意见")));
        assertTrue(SchemePlanRoster.isGate(candidate("review", 30, "方案评审", "给出评审结论")));
        assertTrue(SchemePlanRoster.isGate(candidate("test", 40, "回归测试", "跑测试并报告")));
        // 简介里写明「负责验收」也算，不要求名称恰好带闸门字样
        assertTrue(SchemePlanRoster.isGate(candidate("quality", 50, "质量把关", "负责验收与复核")));

        assertFalse(SchemePlanRoster.isGate(candidate("design", 60, "游戏玩法设计", "设计规则与胜负判定")),
                "设计不是必须上场的闸门");
        assertFalse(SchemePlanRoster.isGate(candidate("note", 70, "结果说明", "说明本轮做了什么")),
                "说明不是必须上场的闸门");
        assertFalse(SchemePlanRoster.isGate(candidate("comment", 80, "游戏点评", "点评成品体验")),
                "点评不是必须上场的闸门");
        assertFalse(SchemePlanRoster.isGate(candidate("comment_walk", 81, "游戏点评",
                        "先走查成品体验，再给出点评；有缺口只列清单")),
                "点评简介含走查也不能当成强制闸门");
        assertFalse(SchemePlanRoster.isGate(candidate("impl", 90, "游戏实现", "写代码并自测")),
                "交付者不能被误判成闸门");
    }

    /**
     * 显式闸门标记优先于关键词：名称 / 简介都不含「检查 / 验收」也照样进名单、接在交付之后。
     *
     * <p>这是配置页「闸门」开关的后端契约：成员改成「质量守门人」「QA_Bot」这类名字后，
     * 只要打了标记，就必须和旧「检查」方案一样在交付之后按序上场，并生成回修声明。
     */
    @Test
    void explicitGateFlagGatesMembersWithoutKeywords() {
        Candidate ask = candidate("game_ask_language", 10, "询问实现语言", "只负责询问实现语言");
        Candidate implement = candidate("game_implement", 20, "游戏实现", "写代码");
        Candidate doorman = gated("quality_guard", 30, "质量守门人", "守住本轮交付质量");
        List<Candidate> candidates = List.of(ask, implement, doorman);

        assertTrue(SchemePlanRoster.isGate(doorman), "打标即闸门，不再要求名称带关键词");
        assertFalse(SchemePlanRoster.requiresMemberConclusion(doorman), "闸门不要求交一句话结论");

        List<String> expected = List.of("game_ask_language", "game_implement", "quality_guard");
        assertEquals(expected, keys(SchemePlanRoster.compose(
                List.of(intent(ask)), candidates, "做一局井字棋", 5)));
        // 只点交付者时同样补在交付之后
        assertEquals(expected, keys(SchemePlanRoster.compose(
                List.of(intent(implement)), candidates, "做一局井字棋", 5)));

        List<MaPlanGate> gates = SchemePlanRoster.gatesOf(
                SchemePlanRoster.compose(List.of(intent(ask)), candidates, "做一局井字棋", 5));
        assertEquals(1, gates.size());
        assertEquals("quality_guard", gates.get(0).gateKey());
        assertEquals("game_implement", gates.get(0).reworkToKey(), "回修交回最近的交付者");
    }

    /**
     * 未打标的旧方案：名称 / 简介含关键词仍按兜底上场；都不含则不上场，行为与改前一致。
     */
    @Test
    void unmarkedCandidatesStillFallBackToKeywords() {
        Candidate implement = candidate("game_implement", 20, "游戏实现", "写代码");
        Candidate legacyCheck = candidate("game_experience_check", 30, "游戏体验检查", "按验收标准检查实现");
        Candidate noKeyword = candidate("qa_bot", 40, "QA_Bot", "守住本轮交付质量");

        assertTrue(SchemePlanRoster.isGate(legacyCheck), "未打标但名称含「检查」仍按兜底上场");
        assertFalse(SchemePlanRoster.isGate(noKeyword), "未打标又不含关键词：不当闸门");

        assertEquals(List.of("game_implement", "game_experience_check"), keys(SchemePlanRoster.compose(
                List.of(intent(implement)), List.of(implement, legacyCheck), "做一个游戏", 5)));
        assertEquals(List.of("game_implement"), keys(SchemePlanRoster.compose(
                List.of(intent(implement)), List.of(implement, noKeyword), "做一个游戏", 5)));
    }

    /**
     * 询问型和交付者即使打了显式闸门标记也不是闸门：不能既交付又验收。
     */
    @Test
    void askAndDelivererAreNeverGatesEvenWhenFlagged() {
        assertFalse(SchemePlanRoster.isGate(gated("game_ask_language", 10, "询问实现语言",
                "只负责询问实现语言")), "询问型不能当闸门");
        assertFalse(SchemePlanRoster.isGate(gated("game_implement", 20, "游戏实现",
                "写代码并自测")), "交付者不能当闸门");
    }

    /**
     * 超 cap 时先舍非闸门的中间成员，闸门与询问、交付者一起保留。
     */
    @Test
    void capDropsDesignButKeepsCheckAfterDeliverer() {
        Candidate ask = candidate("game_ask_language", 10, "询问实现语言", "只负责询问实现语言");
        Candidate design = candidate("game_play_design", 20, "游戏玩法设计", "设计规则");
        Candidate implement = candidate("game_implement", 30, "游戏实现", "写代码");
        Candidate check = candidate("game_experience_check", 40, "游戏体验检查", "验收实现");

        List<RoutedIntent> planned = SchemePlanRoster.compose(
                List.of(intent(ask)), List.of(ask, design, implement, check), "做一局井字棋", 3);

        assertEquals(List.of("game_ask_language", "game_implement", "game_experience_check"), keys(planned));
    }

    /**
     * 上限小到装不下「询问 + 交付者 + 闸门」时，宁可在必保项上略超，也不裁掉检查。
     */
    @Test
    void tinyCapStillKeepsAskDelivererAndCheck() {
        Candidate ask = candidate("game_ask_language", 10, "询问实现语言", "只负责询问实现语言");
        Candidate design = candidate("game_play_design", 20, "游戏玩法设计", "设计规则");
        Candidate implement = candidate("game_implement", 30, "游戏实现", "写代码");
        Candidate check = candidate("game_experience_check", 40, "游戏体验检查", "验收实现");

        List<RoutedIntent> planned = SchemePlanRoster.compose(
                List.of(intent(ask)), List.of(ask, design, implement, check), "做一局井字棋", 2);

        assertEquals(List.of("game_ask_language", "game_implement", "game_experience_check"), keys(planned));
    }

    /**
     * 没有询问者而退回命中时，只要命中里已有交付者，仍要把它后面的配置闸门补上。
     */
    @Test
    void configuredGateFollowsDelivererWhenNoAskerFallback() {
        Candidate implement = candidate("game_implement", 10, "游戏实现", "写代码");
        Candidate check = candidate("game_experience_check", 20, "游戏体验检查", "验收实现");

        List<RoutedIntent> planned = SchemePlanRoster.compose(
                List.of(intent(implement)), List.of(implement, check), "做一个游戏", 5);

        assertEquals(List.of("game_implement", "game_experience_check"), keys(planned));
    }

    private static List<String> keys(List<RoutedIntent> intents) {
        return intents.stream().map(item -> item.candidate().route().getRouteKey()).toList();
    }

    private static RoutedIntent intent(Candidate candidate) {
        return intent(candidate, "子问");
    }

    private static RoutedIntent intent(Candidate candidate, String subQuery) {
        return new RoutedIntent(candidate, subQuery, "判定", null);
    }

    /**
     * 造一位方案候选：路由键、排序、展示名与职责简介（简介是角色标记的唯一真源）。
     *
     * @param routeKey    路由键
     * @param sortOrder   方案执行顺序
     * @param name        委员展示名
     * @param description 委员职责简介
     * @return 候选
     */
    private static Candidate candidate(String routeKey, int sortOrder, String name, String description) {
        return build(routeKey, sortOrder, name, description, null);
    }

    /**
     * 造一位显式打了闸门标记的候选（{@code ma_candidate.is_gate=1}）。
     *
     * @param routeKey    路由键
     * @param sortOrder   方案执行顺序
     * @param name        委员展示名
     * @param description 委员职责简介
     * @return 候选（gate=true）
     */
    private static Candidate gated(String routeKey, int sortOrder, String name, String description) {
        return build(routeKey, sortOrder, name, description, Boolean.TRUE);
    }

    /**
     * 造候选的公共装配。
     *
     * @param routeKey    路由键
     * @param sortOrder   方案执行顺序
     * @param name        委员展示名
     * @param description 委员职责简介
     * @param gate        显式闸门标记；null 表示未打标（按关键词兜底）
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
}
