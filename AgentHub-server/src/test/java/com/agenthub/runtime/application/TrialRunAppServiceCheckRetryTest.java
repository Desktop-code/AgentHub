package com.agenthub.runtime.application;

import com.agenthub.runtime.domain.model.MaPauseMember;
import com.agenthub.runtime.domain.model.MaPauseSnapshot;
import com.agenthub.runtime.domain.model.MaPlanGate;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
}
