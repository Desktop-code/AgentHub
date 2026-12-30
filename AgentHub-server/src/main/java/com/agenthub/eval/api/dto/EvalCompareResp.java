package com.agenthub.eval.api.dto;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 两次跑批对比出参。所属域：eval。
 * <p>不可比时 comparable=false，reason 说明原因；可比时给出分类计数与按用例对齐的明细。
 */
@Data
public class EvalCompareResp {

    private boolean comparable;
    private String reason;
    private Long beforeRunId;
    private Long afterRunId;
    private Long suiteId;
    private Integer suiteVersion;
    private String targetType;
    private Long targetId;
    /** 改后失败数减去改前失败数（FAIL + 待补断言） */
    private int extraFailCount;
    private int worseCount;
    private int fixedCount;
    private int sameCount;
    private int errorCount;
    private List<EvalCompareItemResp> items = new ArrayList<>();
}
