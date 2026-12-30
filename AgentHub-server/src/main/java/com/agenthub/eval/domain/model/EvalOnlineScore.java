package com.agenthub.eval.domain.model;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 对话页一轮结束后的线上打分。所属域：eval。对应表 eval_online_score。
 * <p>单独存放，{@link #traceId} 指向这次调用追踪。不写入 eval_result，也不改对话终态。
 */
@Data
public class EvalOnlineScore {

    /** 主键 */
    private Long id;
    /** 租户 */
    private Long tenantId;
    /** 对话会话 */
    private Long sessionId;
    /** 这次调用追踪 */
    private String traceId;
    /** AGENT|MA|WORKFLOW */
    private String targetType;
    /** 被测对象主键 */
    private Long targetId;
    /** PASS|FAIL|ERROR */
    private String verdict;
    /** 通用硬检查是否通过；打分自身失败时为空 */
    private Integer rulePassed;
    /** 失败原因 JSON 数组 */
    private String failReasonsJson;
    /** 通用检查明细 JSON */
    private String checksJson;
    /** 当时原始输入；多轮含前文 */
    private String inputJson;
    /** 是否留下产物文件 */
    private Integer hasArtifact;
    /** 耗时毫秒 */
    private Integer latencyMs;
    /** 模型调用次数 */
    private Integer llmCallCount;
    /** 工具调用次数 */
    private Integer toolCallCount;
    /** 打分自身失败说明 */
    private String errorMessage;
    /** 这次调用终态时间 */
    private LocalDateTime finishedTime;
    /** 打分写入时间 */
    private LocalDateTime createTime;
    /** 更新时间 */
    private LocalDateTime updateTime;
}
