package com.agenthub.runtime.model.acl.impl;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 流式空闲超时的两档预算。所属域：runtime（模型出站 ACL 的实现细节）。
 *
 * <p>为什么分两档：思考型模型（如 DeepSeek 的 reasoning）会先连续输出思考，正文迟迟不出；
 * 单档 60 秒会把「思考中途的长空档」误判成故障切断，而这时正文一个字都还没写。
 * 这里按「本次模型请求是否已开始出正文」给出两个上限，切换只发生在同一条 SSE 请求内：
 * 正文一开始，后续空档立刻按收紧档计时，不会把 180 秒的宽松档继续用到正文阶段。
 *
 * <p>判据与排查日志字段对齐：只有非空的可见正文增量（{@code outputChars > 0}）才算「开始出正文」，
 * 思考帧、工具调用帧都停留宽松档。
 *
 * <p>线程约束：一条流一份（由订阅处新建）。{@link #markOutputStarted()} 在解码链上顺序调用，
 * 读取方是超时调度线程，故用原子布尔保证可见性；档位只允许 false → true 单向翻转。
 */
final class StreamIdleBudget {

    /** 还没出正文时的空闲上限：思考 / 工具调用阶段留足空档 */
    private final Duration beforeOutput;
    /** 已经出正文后的空闲上限 */
    private final Duration afterOutput;
    /** 本次请求是否已经产出可见正文；只翻转一次，不回头 */
    private final AtomicBoolean outputStarted = new AtomicBoolean(false);

    /**
     * @param beforeOutput 还没出正文时的空闲上限（宽松档），如 180 秒
     * @param afterOutput  已经出正文后的空闲上限（收紧档），如 60 秒
     */
    StreamIdleBudget(Duration beforeOutput, Duration afterOutput) {
        this.beforeOutput = Objects.requireNonNull(beforeOutput, "beforeOutput");
        this.afterOutput = Objects.requireNonNull(afterOutput, "afterOutput");
    }

    /**
     * 当前应生效的空闲上限。
     *
     * <p>空闲计时只在两次字节之间推进，而档位只可能在某次字节到达时变化，任意字节到达都会重排计时；
     * 因此超时触发时再取一次，拿到的就是「刚过期的那一档」，不需要额外记录本次用的是哪档。
     *
     * @return 还没出正文返回宽松档，已经出正文返回收紧档
     */
    Duration current() {
        return outputStarted.get() ? afterOutput : beforeOutput;
    }

    /**
     * 标记本次请求已经开始出正文：之后的空档一律按收紧档计时。
     * 重复调用无副作用。
     */
    void markOutputStarted() {
        outputStarted.set(true);
    }
}
