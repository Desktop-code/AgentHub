package com.agenthub.runtime.api.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

/**
 * 用户解除同名冲突。所属域：runtime。
 *
 * <p>两种方式共用同一个入口：
 * <ul>
 *   <li>{@code ADOPT}（默认）：指定一份候选为正本，{@code candidateId} 必填；</li>
 *   <li>{@code KEEP_BOTH}：两份都保留、分别改名，无需 candidateId。</li>
 * </ul>
 * candidateId 必须来自同一会话冲突列表；服务端会再校验归属与状态，
 * 不接受前端直接传存储路径或新文件名。
 */
@Data
public class WorkspaceConflictResolveReq {

    @NotNull(message = "请指定会话或运行")
    private Long sessionId;

    @NotBlank(message = "请指定冲突文件")
    private String logicalPath;

    /**
     * 解除方式：{@code ADOPT} 指定正本 / {@code KEEP_BOTH} 分别改名；空按 ADOPT 处理。
     */
    private String mode;

    /** 指定正本时的候选主键；KEEP_BOTH 时忽略 */
    private Long candidateId;
}
