package com.agenthub.runtime.domain.model;

/**
 * 一次闸门子执行的结论采集槽。所属域：runtime。
 *
 * <p>线程封闭：由 {@code GateResultCaptureHolder} 在运行闸门子 Agent 的同一线程上开槽，
 * 内部工具写入后，串行链在子执行收口时读走并清空。跨线程异步调用一律拿不到槽，
 * 避免 A 子执行误读 B 子执行的结论。
 *
 * <p>只保留第一条合法结论：模型重复调工具不覆盖第一次判定。
 */
public final class GateResultCapture {

    private MaGateResult result;

    /**
     * 接收一条结构化结论。
     *
     * @param candidate 工具参数整理出的结论；为空或非法时忽略
     * @return true 表示本次写入生效（第一条合法结论）
     */
    public synchronized boolean accept(MaGateResult candidate) {
        if (result != null || candidate == null || !candidate.usable()) {
            return false;
        }
        result = candidate;
        return true;
    }

    /**
     * 只读，不清空。终态帧在 {@link #take()} 之前就要能拼出展示结论。
     *
     * @return 已收下的结论；还没有时 null
     */
    public synchronized MaGateResult peek() {
        return result;
    }

    /**
     * 读取并清空：一次闸门执行只消费一次，防止复检误读上一轮结论。
     *
     * @return 本次闸门结论；没有合法结论时为空
     */
    public synchronized MaGateResult take() {
        MaGateResult current = result;
        result = null;
        return current;
    }
}
