package com.agenthub.agent.infra.persistence.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * ma_candidate。所属域：agent 的 infra。
 *
 * <p>候选是方案从属子资源：保存方案时全量替换，不做逻辑删除。
 * Entity 不出本包。
 */
@Data
@TableName("ma_candidate")
public class MaCandidateEntity {

    @TableId(type = IdType.AUTO)
    private Long id;
    private Long maId;
    private Long agentId;
    /** 候选目标类型：AGENT / MA / WORKFLOW；存量行为 AGENT，列 NOT NULL */
    private String targetType;
    private Long maDefId;
    /** target_type=WORKFLOW 时指向 workflow_def.id */
    private Long workflowDefId;
    private String routeKey;
    private String intentDesc;
    private Integer sortNo;
    private Integer enabled;
    /**
     * 是否显式标记为闸门：1=是，0=未打标。
     *
     * <p>库列 {@code is_gate} 为 {@code tinyint(4) NOT NULL DEFAULT 0}：老数据一律 0，
     * 判定层对 0 走名称 / 简介关键词兜底，不打标也不会改变既有方案的行为。
     */
    private Integer isGate;
    private LocalDateTime createTime;
    private LocalDateTime updateTime;
}
