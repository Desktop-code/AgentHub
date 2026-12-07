package com.agenthub.runtime.api.dto;

import lombok.Data;

/**
 * 「两份都保留，分别改名」后的一份正式文件映射。所属域：runtime。
 *
 * <p>只出旧短名、新正式名与按清单主键拼好的下载地址；旁路目录与主机路径不出现在这里。
 * 前端用 {@code fromPath} 找历史产物行，用 {@code toPath} 刷新展示名，
 * 用 {@code downloadUrl} 继续下到这一位当时写的那一份。
 */
@Data
public class WorkspaceConflictRenameResp {

    /** 改名前的短逻辑路径（历史产物行上仍显示的名字） */
    private String fromPath;
    /** 改名后的正式逻辑路径（与回执、磁盘一致） */
    private String toPath;
    /** 清单主键，下载按它精确取这一份 */
    private Long entryId;
    /** 字节数，用于和历史产物行对齐 */
    private long size;
    /** 成员显示名，例如「家庭类文案写手」；可空 */
    private String displayName;
    /** 已鉴权的清单主键下载地址；不会暴露旁路存储名 */
    private String downloadUrl;
}
