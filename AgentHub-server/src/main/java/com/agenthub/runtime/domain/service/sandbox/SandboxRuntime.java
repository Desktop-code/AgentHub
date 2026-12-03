package com.agenthub.runtime.domain.service.sandbox;

/**
 * 可写的沙箱运行态。所属域：runtime 的 domain。
 *
 * <p>只有门面/启动探测允许写：门面在每次调用后记录会话实际模式；
 * 自动模式容器失效时门面把它降为目录。业务工具与查询侧只依赖
 * {@link SandboxRuntimeView}，避免随手改全局隔离形态。
 */
public interface SandboxRuntime extends SandboxRuntimeView {

    /**
     * 自动模式运行中容器后端不可用时，把当前进程可见地降为目录隔离。
     *
     * @param reason 失败原因（只进日志，不含密钥与正文）
     */
    void degradeToDirectory(String reason);

    /**
     * 记录某个会话最近一次实际使用的后端。
     *
     * @param normalizedSessionKey 已归一化的会话键
     * @param mode                 实际模式
     */
    void markSession(String normalizedSessionKey, SandboxMode mode);

    /**
     * 纯目录隔离的可写视图，供单元测试与不启用容器后端的场景使用。
     *
     * @return 永远目录、写操作全部无效果的运行态
     */
    static SandboxRuntime directoryOnly() {
        return new SandboxRuntime() {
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

            @Override
            public void degradeToDirectory(String reason) {
                // 测试桩：已经恒为目录，无需再降
            }

            @Override
            public void markSession(String normalizedSessionKey, SandboxMode mode) {
                // 测试桩：不保留会话级状态
            }
        };
    }
}
