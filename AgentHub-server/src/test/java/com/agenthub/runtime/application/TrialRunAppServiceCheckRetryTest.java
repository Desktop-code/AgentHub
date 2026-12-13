package com.agenthub.runtime.application;

import com.agenthub.runtime.domain.model.AgentChoice;
import com.agenthub.runtime.domain.model.MaPauseMember;
import com.agenthub.runtime.domain.model.MaPauseSnapshot;
import com.agenthub.runtime.domain.model.MaPlanGate;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 检查「重新检查」的新访次标记。所属域：runtime 的测试。
 *
 * <p>只测入口处这一个纯函数：闸门停等点「重新检查」时给快照打上 CHECK_RETRY，
 * 续跑据此写新的机械路由行，旧停等卡和新结论卡才不会叠在一起；
 * 名单成员的「再补一次」和普通询问不能被误标。
 */
class TrialRunAppServiceCheckRetryTest {

    /**
     * 闸门成员 + 计划里锁定的闸门声明：标记为 CHECK_RETRY。
     */
    @Test
    void marksGatePauseAsCheckRetry() {
        MaPauseMember paused = new MaPauseMember();
        paused.setRouteKey("game_experience_check");
        paused.setStepKind("NORMAL");
        MaPauseSnapshot state = new MaPauseSnapshot();
        state.setPausedMember(paused);
        state.setPlanGates(List.of(new MaPlanGate("game_experience_check", "game_implement", 2,
                MaPlanGate.ON_EXHAUST_STOP)));

        TrialRunAppService.markCheckRetry(state);

        assertEquals(MaPauseMember.STEP_CHECK_RETRY, paused.getStepKind());
    }

    /**
     * 闸门键直接挂在停等成员上（老快照 / 没有计划声明）：同样标记。
     */
    @Test
    void marksGateKeyOnPausedMember() {
        MaPauseMember paused = new MaPauseMember();
        paused.setRouteKey("game_experience_check");
        paused.setGateKey("game_experience_check");
        paused.setStepKind("NORMAL");
        MaPauseSnapshot state = new MaPauseSnapshot();
        state.setPausedMember(paused);

        TrialRunAppService.markCheckRetry(state);

        assertEquals(MaPauseMember.STEP_CHECK_RETRY, paused.getStepKind());
    }

    /**
     * 普通成员询问（不是闸门）：不标记，续跑仍追加到原卡。
     */
    @Test
    void leavesNormalMemberPauseUntouched() {
        MaPauseMember paused = new MaPauseMember();
        paused.setRouteKey("game_implement");
        paused.setStepKind("NORMAL");
        MaPauseSnapshot state = new MaPauseSnapshot();
        state.setPausedMember(paused);
        state.setPlanGates(List.of(new MaPlanGate("game_experience_check", "game_implement", 2,
                MaPlanGate.ON_EXHAUST_STOP)));

        TrialRunAppService.markCheckRetry(state);

        assertEquals("NORMAL", paused.getStepKind());
    }

    /**
     * 到顶卡上选「补充要求」同样用掉最后一次机会：落 cap 标记，后续不再生成第二张。
     */
    @Test
    void marksCapConsumedWhenAdjustingOnExhaustedCard() {
        MaPauseSnapshot state = exhaustedState();
        state.setChoice(AgentChoice.of("已交回 2 次（上限 2 次）仍未通过，是否让检查再判一次？", List.of(
                new AgentChoice.Option("recheck", "让检查再判一次"),
                new AgentChoice.Option("adjust", "我补充要求后再判"))));

        TrialRunAppService.markCapConsumed(state);

        assertTrue(state.getGateReworks().containsKey(
                        com.agenthub.runtime.application.router.SchemeRoundPlanTracker.CAP_RECHECK_PREFIX
                                + "game_experience_check"),
                "选补充要求也要把到顶卡标记为已用过");
    }

    /**
     * 缺结论卡（retry）不是到顶卡：即使点重检也不能误标，否则到顶卡会被提前吞掉。
     */
    @Test
    void doesNotMarkCapConsumedForMissingConclusionRetry() {
        MaPauseSnapshot state = exhaustedState();
        state.setChoice(AgentChoice.of("检查没有给出可执行的验收结论，是否让它重新检查？", List.of(
                new AgentChoice.Option("retry", "让检查重新检查"),
                new AgentChoice.Option("hold", "先停在这里"))));

        TrialRunAppService.markCapConsumed(state);

        assertTrue(state.getGateReworks() == null || state.getGateReworks().isEmpty(),
                "缺结论卡不能占用到顶卡这一次机会");
    }

    /**
     * 普通成员询问没有到顶选项：不落标记。
     */
    @Test
    void doesNotMarkCapConsumedForNormalMember() {
        MaPauseMember paused = new MaPauseMember();
        paused.setRouteKey("game_implement");
        paused.setStepKind("NORMAL");
        MaPauseSnapshot state = new MaPauseSnapshot();
        state.setPausedMember(paused);
        state.setChoice(AgentChoice.of("要用哪种语言实现？", List.of(
                new AgentChoice.Option("java", "Java"),
                new AgentChoice.Option("ts", "TypeScript"))));

        TrialRunAppService.markCapConsumed(state);

        assertTrue(state.getGateReworks() == null || state.getGateReworks().isEmpty(),
                "普通询问不占用到顶卡机会");
    }

    /**
     * 造一个停在闸门上的快照，闸门声明来自本轮计划。
     *
     * @return 等待快照
     */
    private static MaPauseSnapshot exhaustedState() {
        MaPauseMember paused = new MaPauseMember();
        paused.setRouteKey("game_experience_check");
        paused.setStepKind("NORMAL");
        MaPauseSnapshot state = new MaPauseSnapshot();
        state.setPausedMember(paused);
        state.setPlanGates(List.of(new MaPlanGate("game_experience_check", "game_implement", 2,
                MaPlanGate.ON_EXHAUST_STOP)));
        return state;
    }
}
