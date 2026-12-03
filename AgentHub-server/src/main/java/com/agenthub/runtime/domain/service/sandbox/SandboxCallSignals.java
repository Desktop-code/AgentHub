package com.agenthub.runtime.domain.service.sandbox;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 本轮工具调用的容器执行信号表。所属域：runtime 的 domain。
 *
 * <p>它不是沙箱模式状态：只按引擎的 {@code toolCallId} 记下「这条调用实际走了容器」，
 * 由工具结果包装层写入、事件采集层一次取走。不参与后端选择、不跨轮保存、不落业务表，
 * 因此不会形成第二套沙箱状态，也不会用会话级模式覆盖已结束的调用。
 *
 * <p>为什么要按调用 ID 而不是按工具名：同一轮里同名工具可能先容器成功、降级后目录成功；
 * 按名字记录会让两条调用互相污染。按 ID 记录后，先完成的容器调用保有自己的信号。
 *
 * <p>线程安全：工具在 AgentScope 的 boundedElastic 线程执行，事件采集在主链；
 * 使用 {@link ConcurrentHashMap}，信号只写入一次、读取即删除。
 */
public final class SandboxCallSignals {

    /** toolCallId → 本次调用是否走容器；只保存容器信号，目录调用不占位 */
    private final Map<String, Boolean> containerByCall = new ConcurrentHashMap<>();

    /**
     * 记录一条已经成功走容器后端的调用。
     *
     * @param toolCallId 引擎调用 id；空值时忽略（无法与结果对齐）
     */
    public void recordContainer(String toolCallId) {
        if (toolCallId == null || toolCallId.isBlank()) {
            return;
        }
        containerByCall.put(toolCallId.trim(), Boolean.TRUE);
    }

    /**
     * 取走一条调用的容器信号。读取即删除，避免同一调用 ID 被重复消费。
     *
     * @param toolCallId 引擎调用 id，可空
     * @return true 表示这次调用走过容器；没有记录时 false
     */
    public boolean takeContainer(String toolCallId) {
        if (toolCallId == null || toolCallId.isBlank()) {
            return false;
        }
        return Boolean.TRUE.equals(containerByCall.remove(toolCallId.trim()));
    }

    /**
     * @return 当前尚未消费的信号条数，仅用于诊断与单测
     */
    public int pendingCount() {
        return containerByCall.size();
    }
}
