package com.agenthub.runtime.domain.service.sandbox;

/**
 * 单次工具调用的「容器执行」内部标记。所属域：runtime 的 domain。
 *
 * <p>这个标记只用于把「本次调用实际走了容器后端」从工具返回结果带到运行时展示层，
 * <b>不是</b>沙箱模式状态，也不参与隔离决策。形状固定为 {@code [SANDBOX_CONTAINER]}，
 * 由工作区工具在成功返回后拼接，{@code FileMarkerAgentTool} 在结果回灌模型前剔除。
 *
 * <p>为什么标记要跟着单次结果走：会话可能在某一轮中途从容器降级到目录。若只看页面打开时的
 * 会话级 {@code sandboxMode}，已完成的容器调用会被后续模式改写，目录调用也可能被误标。
 * 标记落在每次结果上，降级前后各自保留真实形态；旧数据没有标记时按「不显示」处理。
 */
public final class SandboxCallMarker {

    /** 容器调用标记；只通过 {@link #mark(String)} 拼接，禁止散落手写。 */
    public static final String CONTAINER = "[SANDBOX_CONTAINER]";

    private SandboxCallMarker() {
    }

    /**
     * 给工具结果加上容器调用标记。
     *
     * @param text 工具结果正文，可空
     * @return 带标记的正文；空值只返回标记本身
     */
    public static String mark(String text) {
        return CONTAINER + (text == null ? "" : text);
    }

    /**
     * 按调用形态决定是否加标记。
     *
     * @param text      工具结果正文，可空
     * @param container 本次调用是否实际走容器后端
     * @return 容器调用带标记，其余原样返回
     */
    public static String markIfContainer(String text, boolean container) {
        return container ? mark(text) : text;
    }

    /**
     * 扫描并剔除标记。
     *
     * @param raw 原始正文，可空
     * @return 清洗后的正文与是否命中容器标记；没有标记时 clean 与入参一致
     */
    public static Scan scan(String raw) {
        if (raw == null || raw.isEmpty() || raw.indexOf(CONTAINER) < 0) {
            return new Scan(raw == null ? "" : raw, false);
        }
        return new Scan(raw.replace(CONTAINER, ""), true);
    }

    /**
     * 只取清洗后的正文。
     *
     * @param raw 原始正文，可空
     * @return 已剔除标记的正文
     */
    public static String strip(String raw) {
        return scan(raw).clean();
    }

    /**
     * 一次扫描结果。
     *
     * @param clean     已剔除标记的正文
     * @param container 是否命中容器标记
     */
    public record Scan(String clean, boolean container) {
    }
}
