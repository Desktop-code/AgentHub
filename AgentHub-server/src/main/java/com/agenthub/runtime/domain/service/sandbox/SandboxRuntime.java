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
     * 为一次工具调用解析会话后端，并承担懒启动探活。
     *
     * <p>默认实现只读模式，供纯目录测试桩使用；真实运行态在自动 / 强制容器模式下：
     * <ul>
     *   <li>未落定会话先探活，短暂失败最多重试 3 次（含首次），明确失败不重试；</li>
     *   <li>自动模式探活失败则本会话固定目录，之后不再探活、不翻成容器；</li>
     *   <li>强制容器探活失败不降目录，保持可见拒绝，下一次调用允许再探。</li>
     * </ul>
     *
     * @param normalizedSessionKey 已归一化的会话键
     * @return 本次调用应使用的后端
     */
    default SandboxMode resolveForTool(String normalizedSessionKey) {
        return modeOf(normalizedSessionKey);
    }

    /**
     * 运行中容器调用失败后的收口。自动模式由门面走可见降级；强制容器只记失败，
     * 下一次调用仍可重新探活，不把失败结果锁死到整个进程生命周期。
     *
     * @param reason 失败原因（只进日志，不含密钥与正文）
     */
    default void onContainerFailure(String reason) {
        // 纯目录 / 测试桩：没有容器可失败
    }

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
