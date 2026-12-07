package com.agenthub.runtime.api.dto;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 平台冲突选项卡「选完之后」的回执。所属域：runtime。
 *
 * <p>这份结构同时是接口返回值与 {@code workspace_conflict} 会话事件的正文：
 * 选完立刻回给前端收成回执，同时写进会话正本，刷新 / 回放时按同一份字段重建。
 * 因此不拼下载地址（会话主键在路径里，前端按 {@code entryId} 现拼），
 * 也不含旁路存储名或主机路径。
 *
 * <p>与成员选项卡的区别：它只是平台对文件的处置结果，不触发停等 / HOLD，
 * 不阻塞结束汇总，也不占用成员 NEED_USER 的位置。
 */
@Data
public class WorkspaceConflictReceiptResp {

    /** 冲突组展示路径（历史产物行上的短名） */
    private String logicalPath;

    /**
     * 冲突组签名：小写逻辑路径 + {@code #} + 排序后的候选清单主键。
     *
     * <p>与前端 {@code conflictSignatureOf} 同口径：同一路径在新一轮再次冲突时
     * 候选主键是新的，签名因此不同，旧回执不会被新冲突覆盖。
     */
    private String signature;

    /** 解除方式：ADOPT 指定一份正本 / KEEP_BOTH 两份都保留、分别改名 */
    private String action;

    /** 一句给用户看的回执文案，与成员选项卡的回执位置一致 */
    private String receipt;

    /** 「分别改名」后真正落盘的映射；采用一份时为空数组 */
    private List<Rename> renames = new ArrayList<>();

    /**
     * 一份改名后的正式文件。
     *
     * <p>历史产物行落的是 {@code fromPath}；展示时刷新成 {@code toPath}，
     * 下载仍按 {@code entryId} 精确取当时这一位写的那一份，两个按钮不会都打到同一份。
     */
    @Data
    public static class Rename {

        /** 改名前的短逻辑路径（历史产物行上仍显示的名字） */
        private String fromPath;
        /** 改名后的正式逻辑路径（与磁盘、回执一致） */
        private String toPath;
        /** 清单主键；下载按它精确取这一份 */
        private Long entryId;
        /** 字节数，用于和历史产物行对齐 */
        private long size;
        /** 成员显示名，例如「家庭类文案写手」；可空 */
        private String displayName;
    }
}
