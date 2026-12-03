package com.agenthub.runtime.domain.service.sandbox;

/**
 * 运行沙箱的实际隔离形态。所属域：runtime 的 domain。
 *
 * <p>只表达「这一次调用最终落在哪种后端」：
 * <ul>
 *   <li>{@link #CONTAINER}：会话工作区挂进一台短生命周期容器，读写与执行都在容器内完成；</li>
 *   <li>{@link #DIRECTORY}：沿用改前的宿主目录隔离，只做路径前缀与后缀校验。</li>
 * </ul>
 *
 * <p>这是运行态结果，<b>不是</b>配置项；配置项见
 * {@code agenthub.workspace.sandbox.mode}。知识库的 PHYSICAL / PUBLIC 隔离模式与本枚举无关。
 */
public enum SandboxMode {

    /** 容器后端：具备独立文件系统、网络与能力限制，执行也在容器内 */
    CONTAINER("容器隔离"),

    /** 目录后端：仅宿主工作区目录 + 路径校验，不具备系统级隔离 */
    DIRECTORY("目录隔离");

    private final String label;

    SandboxMode(String label) {
        this.label = label;
    }

    /**
     * @return 面向控制台的中文短标签
     */
    public String label() {
        return label;
    }
}
