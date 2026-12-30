package com.agenthub.eval.api.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Data;

/**
 * 坏案（跨 run 结果）分页查询。所属域：eval。
 * <p>默认查待补断言 + 规则失败；{@code kind} 可只看待补断言或只看规则失败。
 * {@code includeError=true} 时并入 ERROR。
 */
@Data
public class EvalBadCasePageReq {

    @Min(1)
    private long current = 1;

    @Min(1)
    @Max(100)
    private long size = 20;

    /** 是否并入 ERROR 行；默认 false */
    private Boolean includeError;

    /**
     * 筛选：ALL（待补断言 + 规则失败）/ PENDING_ASSERT / FAIL。
     * 空则 ALL，待补断言与规则失败分开可筛。
     */
    private String kind;
}
