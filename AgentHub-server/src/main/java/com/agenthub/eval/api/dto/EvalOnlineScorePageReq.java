package com.agenthub.eval.api.dto;

import com.agenthub.common.api.PageQuery;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 线上打分分页。所属域：eval。
 */
@Data
@EqualsAndHashCode(callSuper = true)
public class EvalOnlineScorePageReq extends PageQuery {

    /** AGENT|MA|WORKFLOW，可空 */
    private String targetType;
    /** 被测对象主键，可空 */
    private Long targetId;
    /** PASS|FAIL|ERROR，可空 */
    private String verdict;
}
