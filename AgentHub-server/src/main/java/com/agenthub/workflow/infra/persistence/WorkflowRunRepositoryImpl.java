package com.agenthub.workflow.infra.persistence;

import com.agenthub.common.api.PageQuery;
import com.agenthub.workflow.domain.enums.WorkflowRunStatus;
import com.agenthub.workflow.domain.model.WorkflowRun;
import com.agenthub.workflow.domain.repository.WorkflowRunRepository;
import com.agenthub.workflow.infra.persistence.entity.WorkflowRunEntity;
import com.agenthub.workflow.infra.persistence.mapper.WorkflowRunMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 运行实例仓储实现。所属域：workflow 的 infra。
 * <p>状态写入只走 LambdaUpdateWrapper 显式列，避免把整行（含 graph_json 大字段）重写一遍。
 */
@Repository
public class WorkflowRunRepositoryImpl implements WorkflowRunRepository {

    private final WorkflowRunMapper mapper;

    /**
     * @param mapper workflow_run
     */
    public WorkflowRunRepositoryImpl(WorkflowRunMapper mapper) {
        this.mapper = mapper;
    }

    /** {@inheritDoc} */
    @Override
    public Long insert(WorkflowRun run) {
        WorkflowRunEntity entity = new WorkflowRunEntity();
        entity.setTenantId(run.getTenantId());
        entity.setWorkflowId(run.getWorkflowId());
        entity.setReleaseId(run.getReleaseId());
        entity.setReleaseVersion(run.getReleaseVersion());
        entity.setDraftBaseReleaseVersion(run.getDraftBaseReleaseVersion());
        entity.setFingerprint(run.getFingerprint());
        entity.setTraceId(run.getTraceId());
        entity.setStatus(run.getStatus());
        entity.setTriggerType(run.getTriggerType());
        entity.setTriggeredBy(run.getTriggeredBy());
        entity.setAppId(run.getAppId());
        entity.setClientRequestId(run.getClientRequestId());
        entity.setWorkbenchSessionId(run.getWorkbenchSessionId());
        entity.setInputJson(run.getInputJson());
        entity.setOutputJson(run.getOutputJson());
        entity.setErrorSummary(run.getErrorSummary());
        entity.setGraphJson(run.getGraphJson());
        entity.setRunLimitMs(run.getRunLimitMs());
        entity.setNodeLimitMs(run.getNodeLimitMs());
        entity.setRunDeadline(run.getRunDeadline());
        entity.setWaitingSince(run.getWaitingSince());
        entity.setStartTime(run.getStartTime());
        entity.setEndTime(run.getEndTime());
        entity.setCreatedBy(run.getCreatedBy());
        entity.setUpdatedBy(run.getCreatedBy());
        mapper.insert(entity);
        return entity.getId();
    }

    /** {@inheritDoc} */
    @Override
    public Optional<WorkflowRun> findById(Long id) {
        WorkflowRunEntity entity = mapper.selectById(id);
        return entity == null ? Optional.empty() : Optional.of(toDomain(entity));
    }

    /** {@inheritDoc} */
    @Override
    public boolean updateStatusIfMatches(Long id, String expectFrom, String to, String errorSummary,
                                         String outputJson, LocalDateTime endTime, Long operatorId) {
        LambdaUpdateWrapper<WorkflowRunEntity> wrapper = new LambdaUpdateWrapper<WorkflowRunEntity>()
                .eq(WorkflowRunEntity::getId, id)
                .eq(WorkflowRunEntity::getStatus, expectFrom)
                .set(WorkflowRunEntity::getStatus, to)
                .set(WorkflowRunEntity::getErrorSummary, errorSummary)
                .set(WorkflowRunEntity::getUpdatedBy, operatorId)
                .set(WorkflowRunEntity::getUpdateTime, LocalDateTime.now());
        if (outputJson != null) {
            wrapper.set(WorkflowRunEntity::getOutputJson, outputJson);
        }
        if (endTime != null) {
            wrapper.set(WorkflowRunEntity::getEndTime, endTime);
        }
        return mapper.update(null, wrapper) > 0;
    }

    /** {@inheritDoc} */
    @Override
    public void updateStatus(Long id, String to, String errorSummary, String outputJson,
                             LocalDateTime endTime, Long operatorId) {
        LambdaUpdateWrapper<WorkflowRunEntity> wrapper = new LambdaUpdateWrapper<WorkflowRunEntity>()
                .eq(WorkflowRunEntity::getId, id)
                .set(WorkflowRunEntity::getStatus, to)
                .set(WorkflowRunEntity::getErrorSummary, errorSummary)
                .set(WorkflowRunEntity::getUpdatedBy, operatorId)
                .set(WorkflowRunEntity::getUpdateTime, LocalDateTime.now());
        if (outputJson != null) {
            wrapper.set(WorkflowRunEntity::getOutputJson, outputJson);
        }
        if (endTime != null) {
            wrapper.set(WorkflowRunEntity::getEndTime, endTime);
        }
        mapper.update(null, wrapper);
    }

    /** {@inheritDoc} */
    @Override
    public void updateRunLimits(Long id, Long runLimitMs, Long nodeLimitMs, LocalDateTime runDeadline,
                                LocalDateTime waitingSince, Long operatorId) {
        if (id == null) {
            return;
        }
        // 显式 set：null 也要落成 NULL（恢复调度时清空等待时刻），不能用「null 表示不改」的写法
        mapper.update(null, new LambdaUpdateWrapper<WorkflowRunEntity>()
                .eq(WorkflowRunEntity::getId, id)
                .set(WorkflowRunEntity::getRunLimitMs, runLimitMs)
                .set(WorkflowRunEntity::getNodeLimitMs, nodeLimitMs)
                .set(WorkflowRunEntity::getRunDeadline, runDeadline)
                .set(WorkflowRunEntity::getWaitingSince, waitingSince)
                .set(WorkflowRunEntity::getUpdatedBy, operatorId)
                .set(WorkflowRunEntity::getUpdateTime, LocalDateTime.now()));
    }

    /** {@inheritDoc} */
    @Override
    public List<WorkflowRun> listByWorkflowId(Long workflowId, int limit) {
        int size = (int) PageQuery.clampSize(limit, 50);
        return mapper.selectList(new LambdaQueryWrapper<WorkflowRunEntity>()
                        .eq(WorkflowRunEntity::getWorkflowId, workflowId)
                        .orderByDesc(WorkflowRunEntity::getId)
                        .last("LIMIT " + size))
                .stream()
                .map(this::toDomain)
                .toList();
    }

    /** {@inheritDoc} */
    @Override
    public List<Long> recentIdsByWorkflowId(Long workflowId, int limit) {
        // 只查 id 列：obs 按定义过滤 trace 时不需要 graph_json 等大字段
        int size = (int) PageQuery.clampSize(limit, 500);
        return mapper.selectList(new LambdaQueryWrapper<WorkflowRunEntity>()
                        .select(WorkflowRunEntity::getId)
                        .eq(WorkflowRunEntity::getWorkflowId, workflowId)
                        .orderByDesc(WorkflowRunEntity::getId)
                        .last("LIMIT " + size))
                .stream()
                .map(WorkflowRunEntity::getId)
                .toList();
    }

    /** {@inheritDoc} */
    @Override
    public void attachTraceId(Long id, String traceId) {
        if (id == null || traceId == null || traceId.isBlank()) {
            return;
        }
        // 只写 trace_id：不碰 status / end_time，避免与调度线程的状态迁移互相覆盖
        mapper.update(null, new LambdaUpdateWrapper<WorkflowRunEntity>()
                .eq(WorkflowRunEntity::getId, id)
                .set(WorkflowRunEntity::getTraceId, traceId)
                .set(WorkflowRunEntity::getUpdateTime, LocalDateTime.now()));
    }

    /** {@inheritDoc} */
    @Override
    public Optional<WorkflowRun> findByAppAndClientRequestId(Long appId, String clientRequestId) {
        if (appId == null || clientRequestId == null || clientRequestId.isBlank()) {
            return Optional.empty();
        }
        WorkflowRunEntity entity = mapper.selectOne(new LambdaQueryWrapper<WorkflowRunEntity>()
                .eq(WorkflowRunEntity::getAppId, appId)
                .eq(WorkflowRunEntity::getClientRequestId, clientRequestId)
                .last("LIMIT 1"));
        return entity == null ? Optional.empty() : Optional.of(toDomain(entity));
    }

    /** {@inheritDoc} */
    @Override
    public Optional<WorkflowRun> findActiveByWorkbenchSession(Long workflowId, Long workbenchSessionId) {
        if (workflowId == null || workbenchSessionId == null) {
            return Optional.empty();
        }
        // 只看未结束态：终态 run 不阻止下一轮重新发起；等待回复也属于「同一条运行还没走完」
        WorkflowRunEntity entity = mapper.selectOne(new LambdaQueryWrapper<WorkflowRunEntity>()
                .eq(WorkflowRunEntity::getWorkflowId, workflowId)
                .eq(WorkflowRunEntity::getWorkbenchSessionId, workbenchSessionId)
                .in(WorkflowRunEntity::getStatus,
                        WorkflowRunStatus.RUNNING.name(), WorkflowRunStatus.PAUSED_HUMAN.name(),
                        WorkflowRunStatus.WAITING_REPLY.name())
                .orderByDesc(WorkflowRunEntity::getId)
                .last("LIMIT 1"));
        return entity == null ? Optional.empty() : Optional.of(toDomain(entity));
    }

    /** {@inheritDoc} */
    @Override
    public List<WorkflowRun> listActiveByWorkbenchSession(Long workbenchSessionId) {
        if (workbenchSessionId == null) {
            return List.of();
        }
        // 未结束四态：CREATED 也要算——run 已落库但调度线程还没起时，停止必须能覆盖到它；
        // 终态 run 不需要取消，也不应让停止请求因它失败
        return mapper.selectList(new LambdaQueryWrapper<WorkflowRunEntity>()
                        .eq(WorkflowRunEntity::getWorkbenchSessionId, workbenchSessionId)
                        .in(WorkflowRunEntity::getStatus,
                                WorkflowRunStatus.CREATED.name(),
                                WorkflowRunStatus.RUNNING.name(), WorkflowRunStatus.PAUSED_HUMAN.name(),
                                WorkflowRunStatus.WAITING_REPLY.name())
                        .orderByDesc(WorkflowRunEntity::getId))
                .stream()
                .map(this::toDomain)
                .toList();
    }

    /**
     * {@inheritDoc}
     *
     * <p>只认终态：上一轮必须已经收口，才能说「接着它的结果继续做」。
     */
    @Override
    public Optional<WorkflowRun> findLatestFinishedByWorkbenchSession(Long workflowId, Long workbenchSessionId) {
        if (workflowId == null || workbenchSessionId == null) {
            return Optional.empty();
        }
        WorkflowRunEntity entity = mapper.selectOne(new LambdaQueryWrapper<WorkflowRunEntity>()
                .eq(WorkflowRunEntity::getWorkflowId, workflowId)
                .eq(WorkflowRunEntity::getWorkbenchSessionId, workbenchSessionId)
                .in(WorkflowRunEntity::getStatus,
                        WorkflowRunStatus.SUCCESS.name(), WorkflowRunStatus.FAILED.name(),
                        WorkflowRunStatus.CANCELLED.name())
                .orderByDesc(WorkflowRunEntity::getId)
                .last("LIMIT 1"));
        return entity == null ? Optional.empty() : Optional.of(toDomain(entity));
    }

    /**
     * {@inheritDoc}
     *
     * <p>只认 PAUSED_HUMAN，且不做任何超时结算：入口判断时只读状态。
     */
    @Override
    public Optional<WorkflowRun> findPausedHumanByWorkbenchSession(Long workbenchSessionId) {
        if (workbenchSessionId == null) {
            return Optional.empty();
        }
        WorkflowRunEntity entity = mapper.selectOne(new LambdaQueryWrapper<WorkflowRunEntity>()
                .eq(WorkflowRunEntity::getWorkbenchSessionId, workbenchSessionId)
                .eq(WorkflowRunEntity::getStatus, WorkflowRunStatus.PAUSED_HUMAN.name())
                .orderByDesc(WorkflowRunEntity::getId)
                .last("LIMIT 1"));
        return entity == null ? Optional.empty() : Optional.of(toDomain(entity));
    }

    /** {@inheritDoc} */
    @Override
    public Optional<WorkflowRun> findWaitingReplyByWorkbenchSession(Long workbenchSessionId) {
        if (workbenchSessionId == null) {
            return Optional.empty();
        }
        // 只认等待回复这一态：人工待办的等待不走对话续跑，不能被这里抢走
        WorkflowRunEntity entity = mapper.selectOne(new LambdaQueryWrapper<WorkflowRunEntity>()
                .eq(WorkflowRunEntity::getWorkbenchSessionId, workbenchSessionId)
                .eq(WorkflowRunEntity::getStatus, WorkflowRunStatus.WAITING_REPLY.name())
                .orderByDesc(WorkflowRunEntity::getId)
                .last("LIMIT 1"));
        return entity == null ? Optional.empty() : Optional.of(toDomain(entity));
    }

    /** {@inheritDoc} */
    @Override
    public void updateInput(Long id, String inputJson, Long operatorId) {
        if (id == null || inputJson == null) {
            return;
        }
        // 只写 input_json：状态仍由条件迁移改写，避免与调度线程互相覆盖
        mapper.update(null, new LambdaUpdateWrapper<WorkflowRunEntity>()
                .eq(WorkflowRunEntity::getId, id)
                .set(WorkflowRunEntity::getInputJson, inputJson)
                .set(WorkflowRunEntity::getUpdatedBy, operatorId)
                .set(WorkflowRunEntity::getUpdateTime, LocalDateTime.now()));
    }

    private WorkflowRun toDomain(WorkflowRunEntity entity) {
        WorkflowRun run = new WorkflowRun();
        run.setId(entity.getId());
        run.setTenantId(entity.getTenantId());
        run.setWorkflowId(entity.getWorkflowId());
        run.setReleaseId(entity.getReleaseId());
        run.setReleaseVersion(entity.getReleaseVersion());
        run.setDraftBaseReleaseVersion(entity.getDraftBaseReleaseVersion());
        run.setFingerprint(entity.getFingerprint());
        run.setTraceId(entity.getTraceId());
        run.setStatus(entity.getStatus());
        run.setTriggerType(entity.getTriggerType());
        run.setTriggeredBy(entity.getTriggeredBy());
        run.setAppId(entity.getAppId());
        run.setClientRequestId(entity.getClientRequestId());
        run.setWorkbenchSessionId(entity.getWorkbenchSessionId());
        run.setInputJson(entity.getInputJson());
        run.setOutputJson(entity.getOutputJson());
        run.setErrorSummary(entity.getErrorSummary());
        run.setGraphJson(entity.getGraphJson());
        run.setRunLimitMs(entity.getRunLimitMs());
        run.setNodeLimitMs(entity.getNodeLimitMs());
        run.setRunDeadline(entity.getRunDeadline());
        run.setWaitingSince(entity.getWaitingSince());
        run.setStartTime(entity.getStartTime());
        run.setEndTime(entity.getEndTime());
        run.setCreatedBy(entity.getCreatedBy());
        run.setCreateTime(entity.getCreateTime());
        run.setUpdatedBy(entity.getUpdatedBy());
        run.setUpdateTime(entity.getUpdateTime());
        return run;
    }
}
