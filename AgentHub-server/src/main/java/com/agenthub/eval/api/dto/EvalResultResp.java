package com.agenthub.eval.api.dto;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 单 case 结果出参。所属域：eval。
 * <p>占位行的判定与产物字段为 null，属正常状态（尚未执行）；
 * 前端展示时应把 null 说成「未执行」，不要当失败。
 */
@Data
public class EvalResultResp {

    private Long id;
    private Long runId;
    private String caseKey;
    private Long caseId;
    /** 用例标题，详情展开用 */
    private String title;
    /** 用例输入（含多轮 turns） */
    private JsonNode input;
    /** 用例期望 */
    private JsonNode expect;
    private Integer sortOrder;
    /** PASS|FAIL|ERROR|SKIPPED|PENDING_ASSERT；null = 尚未出判定 */
    private String verdict;
    /**
     * 重复汇总：ALWAYS_PASS / PARTIAL_PASS / NEVER_PASS / PENDING_ASSERT。
     * 部分通过不能显示成每次都过；没有断言时仍是 PENDING_ASSERT。
     */
    private String repeatSummary;
    /** 每一次重复的判定、输入、实际输出和调用追踪 */
    private JsonNode repeats;
    /** 1 规则门禁通过 / 0 未通过 / null 未判定 */
    private Integer rulePassed;
    /** OK|SKIPPED|ERROR|DISABLED */
    private String openjudgeStatus;
    private JsonNode scores;
    private JsonNode artifactSummary;
    private String sessionId;
    private String traceId;
    private Integer cacheHit;
    private JsonNode promptBreakdown;
    private Integer latencyMs;
    private JsonNode assertionDetails;
    private String errorMessage;
    private LocalDateTime startedTime;
    private LocalDateTime finishedTime;
}
