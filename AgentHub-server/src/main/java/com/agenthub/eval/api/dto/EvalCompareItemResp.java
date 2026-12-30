package com.agenthub.eval.api.dto;

import lombok.Data;

/**
 * 一条按用例对齐的对比结果。所属域：eval。
 */
@Data
public class EvalCompareItemResp {

    private String caseKey;
    private String title;
    /** 这次对比的被测对象类型 */
    private String targetType;
    /** 这次对比的被测对象主键 */
    private Long targetId;
    /** WORSE|FIXED|SAME|ERROR */
    private String change;
    private EvalCompareSideResp before;
    private EvalCompareSideResp after;
}
