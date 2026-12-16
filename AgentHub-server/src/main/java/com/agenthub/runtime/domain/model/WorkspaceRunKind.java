package com.agenthub.runtime.domain.model;

import com.agenthub.runtime.domain.service.sandbox.WorkspaceAccessException;

import java.util.Locale;

/**
 * 工作区临时目录所属的运行类型。所属域：runtime 的 domain。
 *
 * <p>只用于拼 {@code .run/<类型>-<编码>-<runId>} 这一段目录名，不参与业务编排判断。
 * 枚举值与目录前缀一一对应，避免各处再手写字符串。
 */
public enum WorkspaceRunKind {

    /** 单 Agent 的一次运行（含控制台调试里的单个专家）。 */
    AGENT("agent"),

    /** 一套方案（含内层方案）的一轮运行。 */
    PLAN("plan"),

    /** 一次工作流运行（含工作台内委托的工作流）。 */
    WORKFLOW("workflow");

    private final String directoryPrefix;

    WorkspaceRunKind(String directoryPrefix) {
        this.directoryPrefix = directoryPrefix;
    }

    /**
     * @return 目录名里的类型前缀，如 {@code plan}
     */
    public String directoryPrefix() {
        return directoryPrefix;
    }

    /**
     * 把持久化 / 配置里的字符串还原成枚举。
     *
     * @param raw 类型字符串，忽略大小写
     * @return 对应类型
     * @throws WorkspaceAccessException 空值或未知类型；不猜测、不静默回落到单 Agent
     */
    public static WorkspaceRunKind parse(String raw) {
        String value = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        for (WorkspaceRunKind kind : values()) {
            if (kind.directoryPrefix.equals(value) || kind.name().equalsIgnoreCase(value)) {
                return kind;
            }
        }
        throw new WorkspaceAccessException("运行类型不可用，无法定位本次工作区。");
    }
}
