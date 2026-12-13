package com.agenthub.runtime.application.router;

/**
 * 嵌套出站的归属闸。所属域：runtime。
 *
 * <p>子专家的增量先经过自己的包装器，再经过外层方案的包装器。
 * 内层已经声明过归属时，外层只负责把同一次调用转出去，不能再改挂成方案。
 * 计数挂在线程上：并行子线程各记各的，不会把别人的归属抢回来。
 */
final class NestedAttribution {

    /** 当前线程上，已经有几层包装器正在把这次增量归给自己 */
    private static final ThreadLocal<Integer> DEPTH = ThreadLocal.withInitial(() -> 0);

    private NestedAttribution() {
    }

    /**
     * 以当前包装器的身份把一次增量送出去。
     *
     * <p>最外层调用（深度为 0）才声明归属，然后转发。
     * 转发途中再进到外层包装器时深度已经大于 0，只转发、不再声明。
     * 这次调用结束后深度回到调用前的值，下一次增量仍由当时的最内层自己认领。
     *
     * @param claim   声明「这次增量是我的」；外层被挡住时不会执行
     * @param forward 真正把增量交给下游；内外层都会执行
     */
    static void emit(Runnable claim, Runnable forward) {
        int previous = DEPTH.get();
        if (previous > 0) {
            forward.run();
            return;
        }
        DEPTH.set(1);
        try {
            claim.run();
            forward.run();
        } finally {
            DEPTH.set(previous);
        }
    }

    /**
     * 用「已声明的身份」把一组写出夹起来：期间任何参与者包装器都不再改挂归属。
     *
     * <p>为什么要它：方案主短交接是一个自带身份的完整小单元（身份 → 短句 → 判定思考 → 终态），
     * 紧随其后的确认卡也属于这一单元。这个单元从外层方案的参与者包装器里发出时，
     * 包装器会在每次转发的**前面**声明自己的归属（「这段是方案的」），把短句与选项一起改挂回方案：
     * 短句因此读不出说话人、确认卡又对不上任何成员，投影只能把卡丢掉——
     * 直播没有确认卡、刷新却有的根源就在这里。
     *
     * <p>与 {@link #emit} 共用同一份线程计数：进入时把深度抬一层，期间所有包装器的
     * {@code claim} 都被跳过（只转发），退出时恢复到调用前的深度，外层并行子互不影响。
     *
     * @param action 这一单元要写出的全部帧；空值忽略
     */
    static void pin(Runnable action) {
        if (action == null) {
            return;
        }
        int previous = DEPTH.get();
        DEPTH.set(previous + 1);
        try {
            action.run();
        } finally {
            DEPTH.set(previous);
        }
    }
}
