package com.agenthub.runtime.domain.service.sandbox;

/**
 * 单次工作区调用的后端探针。所属域：runtime 的 domain。
 *
 * <p>只做一件事：在工具调用前后各读一次 {@link WorkspaceSandboxFacade#modeOf(String)}，
 * 判断这次调用是否<b>从头到尾</b>都实际落在容器后端。它不缓存、不切换、不修改沙箱模式，
 * 也不替代门面自身的后端选择；仅用于给本次结果决定要不要加 {@link SandboxCallMarker}。
 *
 * <p>为什么前后都要读：自动模式下容器写入失败会降级到目录后端，若只看调用前，会把一次
 * 实际落在目录的调用误标成容器；若只看调用后，强制容器失败后仍停在 CONTAINER，也会误标。
 * 前后都是 CONTAINER 才认为本次真的在容器内完成。
 *
 * <p>线程安全：实例只在单次工具调用内使用，不跨线程共享。
 */
public final class SandboxCallProbe {

    private final WorkspaceSandboxFacade facade;
    private final String sessionKey;
    private final SandboxMode before;

    /**
     * @param facade     沙箱门面
     * @param sessionKey 门面归一化后的会话键
     * @param before     调用前读到的模式，可空
     */
    private SandboxCallProbe(WorkspaceSandboxFacade facade, String sessionKey, SandboxMode before) {
        this.facade = facade;
        this.sessionKey = sessionKey;
        this.before = before;
    }

    /**
     * 从引擎原始 sessionId 创建探针。会话不合法或门面不可用时返回 null，调用方按「不标」处理。
     *
     * @param facade        沙箱门面，可空
     * @param rawSessionId  引擎传入的原始会话标识，可空
     * @return 探针；无法判断时为 null
     */
    public static SandboxCallProbe beginForRawSession(WorkspaceSandboxFacade facade, String rawSessionId) {
        if (facade == null || rawSessionId == null || rawSessionId.isBlank()) {
            return null;
        }
        try {
            return beginForKey(facade, facade.sessionKey(rawSessionId));
        } catch (RuntimeException ex) {
            // 探针只是展示旁路：会话缺失时交给工具本身报错，不影响主路径
            return null;
        }
    }

    /**
     * 从已归一化的会话键创建探针。读取模式失败时返回 null。
     *
     * @param facade     沙箱门面，可空
     * @param sessionKey 门面归一化后的会话键，可空
     * @return 探针；无法判断时为 null
     */
    public static SandboxCallProbe beginForKey(WorkspaceSandboxFacade facade, String sessionKey) {
        if (facade == null || sessionKey == null || sessionKey.isBlank()) {
            return null;
        }
        try {
            return new SandboxCallProbe(facade, sessionKey, facade.modeOf(sessionKey));
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /**
     * 本次调用是否实际走容器后端。
     *
     * <p>调用结束后再读一次模式；只有调用前、调用后都是 {@link SandboxMode#CONTAINER} 才为 true。
     * 读取失败按 false 处理，宁可少标也不误标。
     *
     * @return true 表示本次调用全程在容器后端
     */
    public boolean usedContainer() {
        if (before != SandboxMode.CONTAINER) {
            return false;
        }
        try {
            return facade.modeOf(sessionKey) == SandboxMode.CONTAINER;
        } catch (RuntimeException ex) {
            return false;
        }
    }
}
