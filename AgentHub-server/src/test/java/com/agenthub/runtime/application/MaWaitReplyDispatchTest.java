package com.agenthub.runtime.application;

import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 方案停等回复意图到动作的共用分派。所属域：runtime。
 *
 * <p>点选和输入框都走 {@link MaWaitReplyDispatch#settle}。这里只锁分派本身，
 * 不改 replyIntent 的停止 / 等待 / 继续 / 交付方式判断。
 */
class MaWaitReplyDispatchTest {

    /** 四种意图分别落到对应动作；空意图按答复继续。 */
    @Test
    void mapsEachIntentToTheSameAction() {
        assertEquals(MaWaitReplyDispatch.Action.HOLD,
                MaWaitReplyDispatch.of(MaReplyResumer.ReplyIntent.HOLD));
        assertEquals(MaWaitReplyDispatch.Action.STOP,
                MaWaitReplyDispatch.of(MaReplyResumer.ReplyIntent.STOP));
        assertEquals(MaWaitReplyDispatch.Action.WAIT,
                MaWaitReplyDispatch.of(MaReplyResumer.ReplyIntent.WAIT));
        assertEquals(MaWaitReplyDispatch.Action.ROUND,
                MaWaitReplyDispatch.of(MaReplyResumer.ReplyIntent.ROUND));
        assertEquals(MaWaitReplyDispatch.Action.ANSWER,
                MaWaitReplyDispatch.of(MaReplyResumer.ReplyIntent.ANSWER));
        assertEquals(MaWaitReplyDispatch.Action.ANSWER, MaWaitReplyDispatch.of(null));
    }

    /** HOLD / STOP / WAIT 收口成功才返回结果；ROUND 只打标，ANSWER 什么都不做。 */
    @Test
    void settleRunsOnlyTheMatchingAction() {
        AtomicInteger hold = new AtomicInteger();
        AtomicInteger stop = new AtomicInteger();
        AtomicInteger wait = new AtomicInteger();
        AtomicBoolean round = new AtomicBoolean();

        Optional<String> held = MaWaitReplyDispatch.settle(MaReplyResumer.ReplyIntent.HOLD,
                () -> {
                    hold.incrementAndGet();
                    return "hold";
                },
                () -> {
                    stop.incrementAndGet();
                    return "stop";
                },
                () -> {
                    wait.incrementAndGet();
                    return "wait";
                },
                () -> round.set(true));
        assertEquals(Optional.of("hold"), held);
        assertEquals(1, hold.get());
        assertEquals(0, stop.get());
        assertEquals(0, wait.get());
        assertFalse(round.get());

        Optional<String> stopped = MaWaitReplyDispatch.settle(MaReplyResumer.ReplyIntent.STOP,
                () -> "hold", () -> "stop", () -> "wait", () -> round.set(true));
        assertEquals(Optional.of("stop"), stopped);

        Optional<String> waiting = MaWaitReplyDispatch.settle(MaReplyResumer.ReplyIntent.WAIT,
                () -> "hold", () -> "stop", () -> "wait", () -> round.set(true));
        assertEquals(Optional.of("wait"), waiting);

        Optional<String> rounded = MaWaitReplyDispatch.settle(MaReplyResumer.ReplyIntent.ROUND,
                () -> "hold", () -> "stop", () -> "wait", () -> round.set(true));
        assertTrue(rounded.isEmpty());
        assertTrue(round.get());

        Optional<String> answered = MaWaitReplyDispatch.settle(MaReplyResumer.ReplyIntent.ANSWER,
                () -> "hold", () -> "stop", () -> "wait", () -> round.set(true));
        assertTrue(answered.isEmpty());
    }

    /** 停止或等待的回调返回空：并发已收口，调用方继续后面的路径。 */
    @Test
    void emptySettleResultFallsThrough() {
        Optional<String> held = MaWaitReplyDispatch.settle(MaReplyResumer.ReplyIntent.HOLD,
                () -> null, () -> "stop", () -> "wait", () -> {
                });
        assertTrue(held.isEmpty());
    }
}
