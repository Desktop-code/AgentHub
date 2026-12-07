package com.agenthub.runtime.api.dto;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 一个逻辑路径的冲突组。所属域：runtime。
 *
 * <p>只出短路径、来源标签、哈希摘要与候选下载地址；旁路存储名与主机路径不出现在这里。
 */
@Data
public class WorkspaceConflictResp {

    /** 展示用短路径（逻辑路径） */
    private String logicalPath;
    /** 候选，按到达顺序 */
    private List<Candidate> candidates = new ArrayList<>();

    /**
     * 冲突候选。
     */
    @Data
    public static class Candidate {
        /** 清单主键，用户指定正本时回传 */
        private Long id;
        /** 展示用短路径 */
        private String fileName;
        private long size;
        /** 不含内部编码的中性来源文案；前端优先用 displayName */
        private String sourceLabel;
        /** 内容哈希前 8 位，便于区分内容相近的两份 */
        private String hashBrief;
        /** 成员显示名，例如「家庭类文案写手」；解析不到时为 null */
        private String displayName;
        /** 「分别改名」时这一份的目标逻辑路径 */
        private String keepBothName;
        /** 已鉴权的候选下载地址；服务端解析旁路存储名 */
        private String downloadUrl;
    }
}
