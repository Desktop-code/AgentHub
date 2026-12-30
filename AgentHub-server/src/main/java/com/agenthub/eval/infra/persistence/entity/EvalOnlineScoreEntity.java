package com.agenthub.eval.infra.persistence.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.ToString;

import java.time.LocalDateTime;

/**
 * eval_online_score。所属域：eval 的 infra。
 * <p>列名与现表一致。唯一键 trace_id：同一轮只留一份打分。
 * JSON 列按字符串读写；大字段不进 toString。
 */
@Data
@TableName("eval_online_score")
public class EvalOnlineScoreEntity {

    @TableId(type = IdType.AUTO)
    private Long id;
    private Long tenantId;
    private Long sessionId;
    private String traceId;
    private String targetType;
    private Long targetId;
    /** PASS|FAIL|ERROR */
    private String verdict;
    private Integer rulePassed;
    @ToString.Exclude
    private String failReasonsJson;
    @ToString.Exclude
    private String checksJson;
    @ToString.Exclude
    private String inputJson;
    private Integer hasArtifact;
    private Integer latencyMs;
    private Integer llmCallCount;
    private Integer toolCallCount;
    private String errorMessage;
    private LocalDateTime finishedTime;
    private LocalDateTime createTime;
    private LocalDateTime updateTime;

    @TableLogic
    private Integer deleted;
}
