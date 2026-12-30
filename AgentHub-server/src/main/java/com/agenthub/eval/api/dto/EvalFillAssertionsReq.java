package com.agenthub.eval.api.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

/**
 * 给待补断言的坏案补检查。所属域：eval。
 * <p>保存后升套件版本；保存前该结果仍是待补断言。
 */
@Data
public class EvalFillAssertionsReq {

    /** 源结果 */
    @NotNull(message = "不能为空")
    @JsonProperty("result_id")
    @JsonAlias("resultId")
    private Long resultId;

    /** 断言数组，须非空 */
    @NotNull(message = "不能为空")
    private JsonNode assertions;
}
