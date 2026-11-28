package com.agenthub.runtime.domain.service;

import com.agenthub.runtime.domain.model.MemberConclusionCapture;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * 把设计 / 实现结论采集槽挂到当前执行线程。所属域：runtime。
 *
 * <p>与 {@link GateResultCaptureHolder} 同一约定：请求线程开槽，工具持有同一个槽写回，
 * 不给执行器公开签名加参数。用栈是为了同线程嵌套时内层结束不会清掉外层。
 */
public final class MemberConclusionCaptureHolder {

    private static final ThreadLocal<Deque<MemberConclusionCapture>> STACK =
            ThreadLocal.withInitial(ArrayDeque::new);

    private MemberConclusionCaptureHolder() {
    }

    /**
     * 开始一次需要结论的交卷。
     *
     * @return 本次专属采集槽
     */
    public static MemberConclusionCapture begin() {
        MemberConclusionCapture capture = new MemberConclusionCapture();
        STACK.get().push(capture);
        return capture;
    }

    /**
     * @return 当前线程最内层的槽；不是设计 / 实现交卷时为 null
     */
    public static MemberConclusionCapture current() {
        return STACK.get().peek();
    }

    /**
     * 结束本次交卷并弹出槽。栈空时卸掉 ThreadLocal，避免线程池残留。
     */
    public static void end() {
        Deque<MemberConclusionCapture> stack = STACK.get();
        if (stack.isEmpty()) {
            STACK.remove();
            return;
        }
        stack.pop();
        if (stack.isEmpty()) {
            STACK.remove();
        }
    }
}
