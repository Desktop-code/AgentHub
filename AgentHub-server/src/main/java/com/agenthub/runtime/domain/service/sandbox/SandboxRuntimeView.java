package com.agenthub.runtime.domain.service.sandbox;

/**
 * 只读的沙箱运行态视图。所属域：runtime 的 domain。
 *
 * <p>应用层（会话查询 / 调试页展示）只允许读，不允许改；实际状态由 infra 的
 * {@code SandboxRuntimeState} 维护。这样查询服务不必依赖 Docker 或具体后端。
 */
public interface SandboxRuntimeView {

    /**
     * 当前进程实际选定的后端。自动模式下 Docker 不可用时已经是 {@link SandboxMode#DIRECTORY}。
     *
     * @return 当前有效模式
     */
    SandboxMode effectiveMode();

    /**
     * 启动探测是否失败（强制容器模式下用于让工具调用明确拒绝）。
     *
     * @return true 表示本机 Docker 未就绪或运行中失效
     */
    boolean containerProbeFailed();

    /**
     * 某个会话最近一次实际使用的模式；从未用过沙箱时回落到当前有效模式。
     *
     * @param normalizedSessionKey 已归一化的会话键，如 {@code trial-123}
     * @return 该会话的模式
     */
    SandboxMode modeOf(String normalizedSessionKey);

    /**
     * 纯目录隔离的只读视图，供不启动 Spring、没有 Docker 的单元测试使用。
     *
     * @return 永远返回目录隔离的视图
     */
    static SandboxRuntimeView directoryOnly() {
        return new SandboxRuntimeView() {
            @Override
            public SandboxMode effectiveMode() {
                return SandboxMode.DIRECTORY;
            }

            @Override
            public boolean containerProbeFailed() {
                return false;
            }

            @Override
            public SandboxMode modeOf(String normalizedSessionKey) {
                return SandboxMode.DIRECTORY;
            }
        };
    }
}
