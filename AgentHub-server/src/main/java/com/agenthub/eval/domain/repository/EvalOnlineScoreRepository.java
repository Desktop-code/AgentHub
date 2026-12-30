package com.agenthub.eval.domain.repository;

import com.agenthub.common.api.PageResult;
import com.agenthub.eval.domain.model.EvalOnlineScore;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 线上打分仓储。所属域：eval 的 domain。
 * <p>同一 trace_id 只成功写入一次；实现须无状态。
 */
public interface EvalOnlineScoreRepository {

    /**
     * 按追踪查找已留下的打分。
     *
     * @param traceId 调用追踪
     * @return 已有行
     */
    Optional<EvalOnlineScore> findByTraceId(String traceId);

    /**
     * 按主键查找。
     *
     * @param id 主键
     * @return 行
     */
    Optional<EvalOnlineScore> findById(Long id);

    /**
     * 插入一行。trace_id 冲突时返回 false，不覆盖已有结果。
     *
     * @param row 打分
     * @return true 表示本次写入成功
     */
    boolean insertIfAbsent(EvalOnlineScore row);

    /**
     * 分页列出线上打分，新在前。
     *
     * @param tenantId   租户
     * @param targetType 被测对象类型，可空
     * @param targetId   被测对象主键，可空
     * @param verdict    判定，可空
     * @param current    页码
     * @param size       页大小
     * @return 分页
     */
    PageResult<EvalOnlineScore> page(long tenantId, String targetType, Long targetId, String verdict,
                                     long current, long size);

    /**
     * 列出汇总要用的已留下记录。只读，不编造。
     *
     * @param tenantId   租户
     * @param from       起始时间（含），可空
     * @param to         结束时间（不含），可空
     * @param targetType 被测对象类型，可空
     * @param targetId   被测对象主键，可空
     * @param limit      上限，防止一次拉全表
     * @return 记录
     */
    List<EvalOnlineScore> listForSummary(long tenantId, LocalDateTime from, LocalDateTime to,
                                         String targetType, Long targetId, int limit);
}
