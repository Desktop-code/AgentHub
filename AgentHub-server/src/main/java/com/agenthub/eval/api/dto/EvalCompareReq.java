package com.agenthub.eval.api.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import lombok.Data;

/**
 * 两次跑批对比入参。所属域：eval。
 * <p>只允许同一套件版本、同一被测对象。
 */
@Data
public class EvalCompareReq {

    /** 改前跑批 */
    @NotNull(message = "不能为空")
    @Positive(message = "必须是正整数")
    @JsonProperty("before_run_id")
    @JsonAlias("beforeRunId")
    private Long beforeRunId;

    /** 改后跑批 */
    @NotNull(message = "不能为空")
    @Positive(message = "必须是正整数")
    @JsonProperty("after_run_id")
    @JsonAlias("afterRunId")
    private Long afterRunId;
}
