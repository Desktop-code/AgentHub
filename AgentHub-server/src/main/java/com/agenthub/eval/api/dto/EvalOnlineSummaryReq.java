package com.agenthub.eval.api.dto;

import lombok.Data;

/**
 * 线上打分按时间汇总。所属域：eval。
 */
@Data
public class EvalOnlineSummaryReq {

    /** day 或 week；空则 day */
    private String grain;
    /** 起始日期 yyyy-MM-dd，可空 */
    private String from;
    /** 结束日期 yyyy-MM-dd（含当天），可空 */
    private String to;
    /** AGENT|MA|WORKFLOW，可空 */
    private String targetType;
    /** 被测对象主键，可空 */
    private Long targetId;
}
