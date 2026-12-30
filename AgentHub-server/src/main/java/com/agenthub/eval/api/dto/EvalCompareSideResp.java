package com.agenthub.eval.api.dto;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.Data;

/**
 * 对比里一侧（改前或改后）的用例结果。所属域：eval。
 */
@Data
public class EvalCompareSideResp {

    private Long runId;
    private Long resultId;
    private String verdict;
    private JsonNode input;
    private JsonNode expect;
    private String actual;
    private String sessionId;
    private String traceId;
    private JsonNode turns;
}
