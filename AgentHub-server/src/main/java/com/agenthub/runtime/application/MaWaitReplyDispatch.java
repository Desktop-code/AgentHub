package com.agenthub.runtime.application;

import java.util.Optional;
import java.util.function.Supplier;

/**
 * 方案停等回复：把意图分派到停止、继续等待、只选定交付方式或按答复继续。所属域：runtime。
 *
 * <p>点选走 {@code continueChoice}，输入框走 {@code runTurn}，两边共用这一处。
 * 不改 {@link MaReplyResumer#replyIntent} 的判定。自填是否等待下一条由 replyIntent 给出，这里只按意图分派。
 *
 * <p>HOLD / STOP / WAIT 的回调返回空，表示并发已经收口，调用方按原口径继续后面的路径。
 */
public final class MaWaitReplyDispatch {

    /**
     * 回复意图对应的动作。与 {@link MaReplyResumer.ReplyIntent} 一一对应，不另造语义。
     */
    public enum Action {
        /** 点了平台原有的「先停在这里」：沿用现有停等收口 */
        HOLD,
        /** 用户自己打字表达停止：结束本轮，不交给下一步 */
        STOP,
        /** 所选只是承诺下一条再给内容：留在等待态 */
        WAIT,
        /** 只选定了交付方式：打标后按本轮交付继续 */
        ROUND,
        /** 按现有逻辑继续续跑 */
        ANSWER
    }

    private MaWaitReplyDispatch() {
    }

    /**
     * 把回复意图映射成动作。空意图按答复继续，与原先 if-else 都不命中时一致。
     *
     * @param intent 回复意图；可空
     * @return 对应动作；不会是 null
     */
    public static Action of(MaReplyResumer.ReplyIntent intent) {
        if (intent == MaReplyResumer.ReplyIntent.HOLD) {
            return Action.HOLD;
        }
        if (intent == MaReplyResumer.ReplyIntent.STOP) {
            return Action.STOP;
        }
        if (intent == MaReplyResumer.ReplyIntent.WAIT) {
            return Action.WAIT;
        }
        if (intent == MaReplyResumer.ReplyIntent.ROUND) {
            return Action.ROUND;
        }
        return Action.ANSWER;
    }

    /**
     * 按意图执行停等动作。点选和输入框都把各自的收口回调交进来。
     *
     * @param intent  回复意图；可空
     * @param onHold  HOLD 时的收口；返回空表示并发已收口
     * @param onStop  STOP 时的收口；返回空表示并发已收口
     * @param onWait  WAIT 时的收口；返回空表示并发已收口
     * @param onRound ROUND 时打标；不收口
     * @param <T>     本轮响应类型
     * @return 已收口的结果；empty 表示应继续续跑
     */
    public static <T> Optional<T> settle(MaReplyResumer.ReplyIntent intent,
                                         Supplier<T> onHold,
                                         Supplier<T> onStop,
                                         Supplier<T> onWait,
                                         Runnable onRound) {
        Action action = of(intent);
        // 停止与继续等待：回调给出本轮结果才算收口；空则落到后面的续跑
        if (action == Action.HOLD) {
            return present(onHold == null ? null : onHold.get());
        }
        if (action == Action.STOP) {
            return present(onStop == null ? null : onStop.get());
        }
        if (action == Action.WAIT) {
            return present(onWait == null ? null : onWait.get());
        }
        // 只选定交付方式：只打标，后面仍走续跑
        if (action == Action.ROUND && onRound != null) {
            onRound.run();
        }
        return Optional.empty();
    }

    /**
     * @param value 回调结果；可空
     * @param <T>   本轮响应类型
     * @return 非空则收口，空则继续
     */
    private static <T> Optional<T> present(T value) {
        return value == null ? Optional.empty() : Optional.of(value);
    }
}
