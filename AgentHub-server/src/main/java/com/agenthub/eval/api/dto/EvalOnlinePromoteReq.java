package com.agenthub.eval.api.dto;

import jakarta.validation.constraints.NotNull;
import lombok.Data;

/**
 * 把线上失败的一轮留进回归用例。所属域：eval。
 */
@Data
public class EvalOnlinePromoteReq {

    /** 目标套件 */
    @NotNull
    private Long suiteId;
    /** 新 case_key；空则服务端生成 */
    private String caseKey;
    /** 标题 */
    private String title;
    /** 备注 */
    private String note;
}
