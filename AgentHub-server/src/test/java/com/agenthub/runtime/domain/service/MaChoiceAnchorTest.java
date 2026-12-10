package com.agenthub.runtime.domain.service;

import com.agenthub.runtime.domain.model.AgentChoice;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 点选收口的卡片判定。所属域：runtime（方案停等）的测试。
 *
 * <p>锁住：只有当前等待的那一条 CHOICE 能续跑；旧卡即使 optionId 相同也不会命中
 * 会话里更新的另一条等待；已答复 / 已失效各有明确结果，交给调用方收口。
 */
class MaChoiceAnchorTest {

    private static final AgentChoice WAITING = AgentChoice.of("继续吗？",
            List.of(new AgentChoice.Option("retry", "让检查再判一次"),
                    new AgentChoice.Option("stop", "先停在这里"))).awaiting();

    /** 被点事件就是当前等待：放行续跑。 */
    @Test
    void currentWhenClickedIsLatestWaiting() {
        assertEquals(MaChoiceAnchor.Kind.CURRENT,
                MaChoiceAnchor.decide(WAITING, true, 88L, 88L));
    }

    /** 会话里已换成另一条等待：被点旧卡不能续跑。 */
    @Test
    void expiredWhenClickedIsNotLatestWaiting() {
        assertEquals(MaChoiceAnchor.Kind.EXPIRED,
                MaChoiceAnchor.decide(WAITING, true, 99L, 88L));
    }

    /** 等行已经没了，被点事件本身带答复：按已答复回执，不再续跑。 */
    @Test
    void alreadyRepliedWhenClickedCarriesReply() {
        AgentChoice replied = WAITING.replied("让检查再判一次");
        assertEquals(MaChoiceAnchor.Kind.ALREADY_REPLIED,
                MaChoiceAnchor.decide(replied, false, null, 88L));
    }

    /** 不是停等 CHOICE（单 Agent / 工作流）：交给既有路径，不在这里拦。 */
    @Test
    void notWaitingFallsThroughToExistingPath() {
        assertEquals(MaChoiceAnchor.Kind.NOT_WAITING,
                MaChoiceAnchor.decide(AgentChoice.of("普通选项",
                        List.of(new AgentChoice.Option("a", "甲"), new AgentChoice.Option("b", "乙"))),
                        true, 88L, 88L));
    }
}
