package com.agenthub.eval.api.dto;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 一条线上打分。所属域：eval。
 * <p>{@code traceId} 用来打开这次调用追踪。
 */
@Data
public class EvalOnlineScoreResp {

    private Long id;
    private Long sessionId;
    private String traceId;
    private String targetType;
    private Long targetId;
    private String verdict;
    private Integer rulePassed;
    private JsonNode failReasons;
    private JsonNode checks;
    private JsonNode input;
    private Integer hasArtifact;
    private Integer latencyMs;
    private Integer llmCallCount;
    private Integer toolCallCount;
    private String errorMessage;
    private LocalDateTime finishedTime;
    private LocalDateTime createTime;
}
