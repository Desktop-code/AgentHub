package com.agenthub.runtime.domain.service;

import com.agenthub.runtime.domain.model.GateResultCapture;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * 把「闸门结构化结论」的采集槽挂到当前执行线程上。所属域：runtime。
 *
 * <p>为什么用线程上下文：{@code ReActTrialExecutor#execute} 是单专家 / Router 子 / 续作共用的公开签名，
 * 加参数会波及全部装配桩；而闸门结论只由串行链在运行检查角色时临时开启。
 *
 * <p>线程边界：与 {@link ChoiceCaptureHolder} 同一约定——请求线程开槽、工具持有同一个
 * {@link GateResultCapture} 引用写回，工具运行线程不直接读本 ThreadLocal。
 *
 * <p>用栈而不是单槽：闸门子 Agent 若还挂了嵌套编排，同线程内层结束时不能把外层的槽清掉。
 * 每层执行必须与 {@link #end()} 成对，且放在 finally 中。
 */
public final class GateResultCaptureHolder {

    private static final ThreadLocal<Deque<GateResultCapture>> STACK =
            ThreadLocal.withInitial(ArrayDeque::new);

    private GateResultCaptureHolder() {
    }

    /**
     * 开始一次闸门执行：压入新槽。
     *
     * @return 本次执行专属的采集槽；调用方持有并在收口时读取
     */
    public static GateResultCapture begin() {
        GateResultCapture capture = new GateResultCapture();
        STACK.get().push(capture);
        return capture;
    }

    /**
     * @return 当前线程最内层的采集槽；不在闸门执行中时为 null
     */
    public static GateResultCapture current() {
        return STACK.get().peek();
    }

    /**
     * 结束一次闸门执行：弹出本层槽；栈空时移除 ThreadLocal，避免池线程残留。
     */
    public static void end() {
        Deque<GateResultCapture> stack = STACK.get();
        stack.pop();
        if (stack.isEmpty()) {
            STACK.remove();
        }
    }
}
