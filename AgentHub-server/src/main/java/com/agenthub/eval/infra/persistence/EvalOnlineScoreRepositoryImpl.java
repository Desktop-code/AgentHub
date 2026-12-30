package com.agenthub.eval.infra.persistence;

import com.agenthub.common.api.PageQuery;
import com.agenthub.common.api.PageResult;
import com.agenthub.eval.domain.model.EvalOnlineScore;
import com.agenthub.eval.domain.repository.EvalOnlineScoreRepository;
import com.agenthub.eval.infra.persistence.entity.EvalOnlineScoreEntity;
import com.agenthub.eval.infra.persistence.mapper.EvalOnlineScoreMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 线上打分仓储实现。所属域：eval 的 infra。Entity 不出本包。
 * <p>插入撞上 trace_id 唯一键时视为已经打过分，不覆盖。
 */
@Repository
public class EvalOnlineScoreRepositoryImpl implements EvalOnlineScoreRepository {

    private final EvalOnlineScoreMapper mapper;

    /**
     * @param mapper eval_online_score
     */
    public EvalOnlineScoreRepositoryImpl(EvalOnlineScoreMapper mapper) {
        this.mapper = mapper;
    }

    /** {@inheritDoc} */
    @Override
    public Optional<EvalOnlineScore> findByTraceId(String traceId) {
        if (traceId == null || traceId.isBlank()) {
            return Optional.empty();
        }
        EvalOnlineScoreEntity entity = mapper.selectOne(new LambdaQueryWrapper<EvalOnlineScoreEntity>()
                .eq(EvalOnlineScoreEntity::getTraceId, traceId.trim())
                .last("LIMIT 1"));
        return Optional.ofNullable(entity).map(this::toDomain);
    }

    /** {@inheritDoc} */
    @Override
    public Optional<EvalOnlineScore> findById(Long id) {
        if (id == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(mapper.selectById(id)).map(this::toDomain);
    }

    /** {@inheritDoc} */
    @Override
    public boolean insertIfAbsent(EvalOnlineScore row) {
        if (row == null || row.getTraceId() == null || row.getTraceId().isBlank()) {
            return false;
        }
        if (findByTraceId(row.getTraceId()).isPresent()) {
            return false;
        }
        try {
            EvalOnlineScoreEntity entity = toEntity(row);
            mapper.insert(entity);
            row.setId(entity.getId());
            return true;
        } catch (DuplicateKeyException ex) {
            // 并发下另一条已经写入：再见 skip
            return false;
        }
    }

    /** {@inheritDoc} */
    @Override
    public PageResult<EvalOnlineScore> page(long tenantId, String targetType, Long targetId, String verdict,
                                            long current, long size) {
        long pageNo = PageQuery.clampCurrent(current);
        long pageSize = PageQuery.clampSize(size);
        LambdaQueryWrapper<EvalOnlineScoreEntity> query = baseQuery(tenantId, targetType, targetId);
        if (verdict != null && !verdict.isBlank()) {
            query.eq(EvalOnlineScoreEntity::getVerdict, verdict.trim().toUpperCase());
        }
        query.orderByDesc(EvalOnlineScoreEntity::getId);
        IPage<EvalOnlineScoreEntity> page = mapper.selectPage(new Page<>(pageNo, pageSize), query);
        List<EvalOnlineScore> rows = page.getRecords().stream().map(this::toDomain).toList();
        return PageResult.of(page.getTotal(), pageNo, pageSize, rows);
    }

    /** {@inheritDoc} */
    @Override
    public List<EvalOnlineScore> listForSummary(long tenantId, LocalDateTime from, LocalDateTime to,
                                                String targetType, Long targetId, int limit) {
        int cap = Math.max(1, Math.min(limit, 5000));
        LambdaQueryWrapper<EvalOnlineScoreEntity> query = baseQuery(tenantId, targetType, targetId);
        if (from != null) {
            query.ge(EvalOnlineScoreEntity::getFinishedTime, from);
        }
        if (to != null) {
            query.lt(EvalOnlineScoreEntity::getFinishedTime, to);
        }
        query.orderByAsc(EvalOnlineScoreEntity::getFinishedTime)
                .last("LIMIT " + cap);
        return mapper.selectList(query).stream().map(this::toDomain).toList();
    }

    private LambdaQueryWrapper<EvalOnlineScoreEntity> baseQuery(long tenantId, String targetType, Long targetId) {
        LambdaQueryWrapper<EvalOnlineScoreEntity> query = new LambdaQueryWrapper<EvalOnlineScoreEntity>()
                .eq(EvalOnlineScoreEntity::getTenantId, tenantId);
        if (targetType != null && !targetType.isBlank()) {
            query.eq(EvalOnlineScoreEntity::getTargetType, targetType.trim().toUpperCase());
        }
        if (targetId != null) {
            query.eq(EvalOnlineScoreEntity::getTargetId, targetId);
        }
        return query;
    }

    private EvalOnlineScoreEntity toEntity(EvalOnlineScore row) {
        EvalOnlineScoreEntity entity = new EvalOnlineScoreEntity();
        entity.setTenantId(row.getTenantId());
        entity.setSessionId(row.getSessionId());
        entity.setTraceId(row.getTraceId());
        entity.setTargetType(row.getTargetType());
        entity.setTargetId(row.getTargetId());
        entity.setVerdict(row.getVerdict());
        entity.setRulePassed(row.getRulePassed());
        entity.setFailReasonsJson(row.getFailReasonsJson());
        entity.setChecksJson(row.getChecksJson());
        entity.setInputJson(row.getInputJson());
        entity.setHasArtifact(row.getHasArtifact());
        entity.setLatencyMs(row.getLatencyMs());
        entity.setLlmCallCount(row.getLlmCallCount());
        entity.setToolCallCount(row.getToolCallCount());
        entity.setErrorMessage(row.getErrorMessage());
        entity.setFinishedTime(row.getFinishedTime());
        // 逻辑删除列必须显式写 0，避免插入 NULL 撞上 NOT NULL
        entity.setDeleted(0);
        return entity;
    }

    private EvalOnlineScore toDomain(EvalOnlineScoreEntity entity) {
        EvalOnlineScore row = new EvalOnlineScore();
        row.setId(entity.getId());
        row.setTenantId(entity.getTenantId());
        row.setSessionId(entity.getSessionId());
        row.setTraceId(entity.getTraceId());
        row.setTargetType(entity.getTargetType());
        row.setTargetId(entity.getTargetId());
        row.setVerdict(entity.getVerdict());
        row.setRulePassed(entity.getRulePassed());
        row.setFailReasonsJson(entity.getFailReasonsJson());
        row.setChecksJson(entity.getChecksJson());
        row.setInputJson(entity.getInputJson());
        row.setHasArtifact(entity.getHasArtifact());
        row.setLatencyMs(entity.getLatencyMs());
        row.setLlmCallCount(entity.getLlmCallCount());
        row.setToolCallCount(entity.getToolCallCount());
        row.setErrorMessage(entity.getErrorMessage());
        row.setFinishedTime(entity.getFinishedTime());
        row.setCreateTime(entity.getCreateTime());
        row.setUpdateTime(entity.getUpdateTime());
        return row;
    }
}
