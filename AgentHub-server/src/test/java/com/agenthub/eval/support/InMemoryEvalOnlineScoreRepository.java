package com.agenthub.eval.support;

import com.agenthub.common.api.PageQuery;
import com.agenthub.common.api.PageResult;
import com.agenthub.eval.domain.model.EvalOnlineScore;
import com.agenthub.eval.domain.repository.EvalOnlineScoreRepository;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 内存版线上打分仓储（测试专用）。所属域：eval 的 test。
 * <p>同一 trace_id 只接受第一次写入。
 */
public class InMemoryEvalOnlineScoreRepository implements EvalOnlineScoreRepository {

    private final Map<Long, EvalOnlineScore> rows = new LinkedHashMap<>();
    private long seq = 0;

    /** {@inheritDoc} */
    @Override
    public Optional<EvalOnlineScore> findByTraceId(String traceId) {
        if (traceId == null) {
            return Optional.empty();
        }
        return rows.values().stream().filter(one -> traceId.equals(one.getTraceId())).findFirst();
    }

    /** {@inheritDoc} */
    @Override
    public Optional<EvalOnlineScore> findById(Long id) {
        return Optional.ofNullable(rows.get(id));
    }

    /** {@inheritDoc} */
    @Override
    public boolean insertIfAbsent(EvalOnlineScore row) {
        if (row == null || row.getTraceId() == null || findByTraceId(row.getTraceId()).isPresent()) {
            return false;
        }
        seq++;
        row.setId(seq);
        if (row.getCreateTime() == null) {
            row.setCreateTime(LocalDateTime.now());
        }
        rows.put(seq, copy(row));
        return true;
    }

    /** {@inheritDoc} */
    @Override
    public PageResult<EvalOnlineScore> page(long tenantId, String targetType, Long targetId, String verdict,
                                            long current, long size) {
        List<EvalOnlineScore> matched = filter(tenantId, targetType, targetId, verdict, null, null);
        matched.sort(Comparator.comparing(EvalOnlineScore::getId).reversed());
        long pageNo = PageQuery.clampCurrent(current);
        long pageSize = PageQuery.clampSize(size);
        int from = (int) Math.min((pageNo - 1) * pageSize, matched.size());
        int to = (int) Math.min(from + pageSize, matched.size());
        return PageResult.of(matched.size(), pageNo, pageSize, matched.subList(from, to));
    }

    /** {@inheritDoc} */
    @Override
    public List<EvalOnlineScore> listForSummary(long tenantId, LocalDateTime from, LocalDateTime to,
                                                String targetType, Long targetId, int limit) {
        List<EvalOnlineScore> matched = filter(tenantId, targetType, targetId, null, from, to);
        matched.sort(Comparator.comparing(EvalOnlineScore::getFinishedTime,
                Comparator.nullsLast(Comparator.naturalOrder())));
        int cap = Math.max(1, limit);
        if (matched.size() > cap) {
            return matched.subList(0, cap);
        }
        return matched;
    }

    private List<EvalOnlineScore> filter(long tenantId, String targetType, Long targetId, String verdict,
                                         LocalDateTime from, LocalDateTime to) {
        List<EvalOnlineScore> matched = new ArrayList<>();
        for (EvalOnlineScore one : rows.values()) {
            if (one.getTenantId() == null || one.getTenantId() != tenantId) {
                continue;
            }
            if (targetType != null && !targetType.isBlank()
                    && (one.getTargetType() == null || !targetType.equalsIgnoreCase(one.getTargetType()))) {
                continue;
            }
            if (targetId != null && (one.getTargetId() == null || !targetId.equals(one.getTargetId()))) {
                continue;
            }
            if (verdict != null && !verdict.isBlank()
                    && (one.getVerdict() == null || !verdict.equalsIgnoreCase(one.getVerdict()))) {
                continue;
            }
            if (from != null && (one.getFinishedTime() == null || one.getFinishedTime().isBefore(from))) {
                continue;
            }
            if (to != null && (one.getFinishedTime() == null || !one.getFinishedTime().isBefore(to))) {
                continue;
            }
            matched.add(copy(one));
        }
        return matched;
    }

    private static EvalOnlineScore copy(EvalOnlineScore src) {
        EvalOnlineScore one = new EvalOnlineScore();
        one.setId(src.getId());
        one.setTenantId(src.getTenantId());
        one.setSessionId(src.getSessionId());
        one.setTraceId(src.getTraceId());
        one.setTargetType(src.getTargetType());
        one.setTargetId(src.getTargetId());
        one.setVerdict(src.getVerdict());
        one.setRulePassed(src.getRulePassed());
        one.setFailReasonsJson(src.getFailReasonsJson());
        one.setChecksJson(src.getChecksJson());
        one.setInputJson(src.getInputJson());
        one.setHasArtifact(src.getHasArtifact());
        one.setLatencyMs(src.getLatencyMs());
        one.setLlmCallCount(src.getLlmCallCount());
        one.setToolCallCount(src.getToolCallCount());
        one.setErrorMessage(src.getErrorMessage());
        one.setFinishedTime(src.getFinishedTime());
        one.setCreateTime(src.getCreateTime());
        one.setUpdateTime(src.getUpdateTime());
        return one;
    }
}
