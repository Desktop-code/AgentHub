package com.agenthub.runtime.application.router;

import com.agenthub.runtime.domain.model.TrialTurn;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 续跑成员结果旁路的抄写口径。所属域：runtime 的测试（MA 专用）。
 *
 * <p>为什么这条旁路必须有单测：串行中途抛错时它是唯一能证明「前面谁已经跑完」的来源。
 * 抄漏一位，失败轮落库就会少一张卡；深度串了，子方案成员会被挂到父方案名下。
 */
class MaRoundOutcomeJournalTest {

    @AfterEach
    void tearDown() {
        MaRoundOutcomeJournal.clear();
        while (MaNestedContext.inside()) {
            MaNestedContext.exit();
        }
    }

    /**
     * 同一深度的成员按执行顺序抄下；drain 取走后列表清空，但停止原因仍可读。
     */
    @Test
    void recordsOutcomesInOrderAndKeepsStopReasonAfterDrain() {
        MaRoundOutcomeJournal.begin(0);
        MaRoundOutcomeJournal.record(outcome("game_play_design", "玩法设计完成"));
        MaRoundOutcomeJournal.record(ChildOutcome.failed(intent("game_implement"), "撞限：max_rounds（超过 8 轮）"));
        MaRoundOutcomeJournal.stop("检查不通过后，交付者修复未完成：撞限：max_rounds（超过 8 轮）");

        List<ChildOutcome> drained = MaRoundOutcomeJournal.drain();

        assertEquals(2, drained.size(), "已跑完的两位都必须抄到：" + drained);
        assertEquals("路由到 game_play_design", drained.get(0).intent().routeLine());
        assertEquals("撞限：max_rounds（超过 8 轮）", drained.get(1).error());
        // 取走结果不等于重置本轮：入口还要读停止原因去写失败收口
        assertTrue(MaRoundOutcomeJournal.stopReason().contains("修复未完成"),
                "drain 后停止原因必须还在：" + MaRoundOutcomeJournal.stopReason());
        assertTrue(MaRoundOutcomeJournal.drain().isEmpty(), "再取一次不能重复给同一批结果");
        // 没有 begin 时，任何写入都是空操作，不能把结果带到下一轮
        MaRoundOutcomeJournal.clear();
        MaRoundOutcomeJournal.record(outcome("game_implement", "不该出现"));
        assertTrue(MaRoundOutcomeJournal.drain().isEmpty(), "未 begin 时不得记录");
        assertFalse(MaRoundOutcomeJournal.stopReason().contains("修复未完成"));
    }

    /**
     * 嵌套方案内部再进一层串行时深度不同：不能被外层那条链误抄。
     */
    @Test
    void ignoresOutcomesFromDeeperNesting() {
        MaRoundOutcomeJournal.begin(0);
        MaRoundOutcomeJournal.record(outcome("game_play_design", "外层成员"));
        // 子方案在更深一层跑：它的成员属于它自己的段，不能混进外层
        MaNestedContext.enter("game_team");
        MaRoundOutcomeJournal.record(outcome("inner_member", "子方案成员"));
        MaNestedContext.exit();
        MaRoundOutcomeJournal.record(outcome("game_experience_check", "外层检查"));

        List<ChildOutcome> drained = MaRoundOutcomeJournal.drain();

        assertEquals(2, drained.size(), "只抄本层成员：" + drained);
        assertEquals("路由到 game_play_design", drained.get(0).intent().routeLine());
        assertEquals("路由到 game_experience_check", drained.get(1).intent().routeLine());
    }

    private static ChildOutcome outcome(String routeKey, String answer) {
        TrialTurn turn = new TrialTurn();
        turn.setAssistantText(answer);
        return ChildOutcome.ok(intent(routeKey), List.of(), turn);
    }

    private static RoutedIntent intent(String routeKey) {
        return new RoutedIntent(null, routeKey, "固定串行", "路由到 " + routeKey);
    }
}
