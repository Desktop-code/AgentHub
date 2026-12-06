package com.agenthub.runtime.domain.model;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 会话工作区文件清单的一行。所属域：runtime 的 domain。
 *
 * <p>只描述「会话根目录里这一份逻辑文件是谁在什么运行 / 线路上产出的」。
 * 不含主机绝对路径；{@code storagePath} 是相对会话根的逻辑位置。
 */
@Data
public class WorkspaceManifestEntry {

    private Long id;
    /** 归一化会话键，如 trial-123 */
    private String sessionKey;
    /** 会话主键；工作流独立运行可空 */
    private Long sessionId;
    /** 相对会话根的逻辑路径，统一 / 分隔 */
    private String logicalPath;
    /** 内容 SHA-256 十六进制 */
    private String contentHash;
    private long sizeBytes;
    /** 运行类型：AGENT / PLAN / WORKFLOW */
    private String sourceRunKind;
    private String sourceRunCode;
    private String sourceRunId;
    /** 线路号；0 表示单路 */
    private int sourceLane;
    /** 成员路由键；可空 */
    private String sourceMember;
    private int version;
    private Status status = Status.ACTIVE;
    /** 相对会话根的存储位置 */
    private String storagePath;
    private LocalDateTime createTime;
    private LocalDateTime updateTime;

    /**
     * 清单状态。只允许「当前有效」与「已被替代」两态，本刀不做历史版本浏览。
     */
    public enum Status {
        /** 当前有效版本 */
        ACTIVE,
        /** 已被同一逻辑路径的新版本替代 */
        SUPERSEDED
    }
}
