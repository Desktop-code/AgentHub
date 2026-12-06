package com.agenthub.runtime.infra.persistence;

import com.agenthub.runtime.domain.model.WorkspaceManifestEntry;
import com.agenthub.runtime.domain.repository.WorkspaceManifestRepository;
import com.agenthub.runtime.infra.persistence.entity.WorkspaceManifestEntity;
import com.agenthub.runtime.infra.persistence.mapper.WorkspaceManifestMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * 会话文件清单持久化。所属域：runtime 的 infra。
 *
 * <p>只做行映射与状态更新；版本推进、先暂存再替换等业务顺序由上层服务负责。
 * 查询一律带 {@code session_key}，不跨会话读文件清单。
 */
@Repository
public class WorkspaceManifestRepositoryImpl implements WorkspaceManifestRepository {

    private final WorkspaceManifestMapper mapper;

    /**
     * @param mapper workspace_file_manifest
     */
    public WorkspaceManifestRepositoryImpl(WorkspaceManifestMapper mapper) {
        this.mapper = mapper;
    }

    /** {@inheritDoc} */
    @Override
    public List<WorkspaceManifestEntry> activeBySession(String sessionKey) {
        if (blank(sessionKey)) {
            return List.of();
        }
        return mapper.selectList(new LambdaQueryWrapper<WorkspaceManifestEntity>()
                        .eq(WorkspaceManifestEntity::getSessionKey, sessionKey)
                        .eq(WorkspaceManifestEntity::getStatus, WorkspaceManifestEntry.Status.ACTIVE.name())
                        .orderByAsc(WorkspaceManifestEntity::getLogicalPath))
                .stream()
                .map(WorkspaceManifestRepositoryImpl::toDomain)
                .toList();
    }

    /** {@inheritDoc} */
    @Override
    public Optional<WorkspaceManifestEntry> activeByPath(String sessionKey, String logicalPath) {
        if (blank(sessionKey) || blank(logicalPath)) {
            return Optional.empty();
        }
        WorkspaceManifestEntity entity = mapper.selectOne(new LambdaQueryWrapper<WorkspaceManifestEntity>()
                .eq(WorkspaceManifestEntity::getSessionKey, sessionKey)
                .eq(WorkspaceManifestEntity::getLogicalPath, logicalPath)
                .eq(WorkspaceManifestEntity::getStatus, WorkspaceManifestEntry.Status.ACTIVE.name())
                .last("LIMIT 1"));
        return Optional.ofNullable(entity).map(WorkspaceManifestRepositoryImpl::toDomain);
    }

    /** {@inheritDoc} */
    @Override
    public boolean hasAny(String sessionKey) {
        if (blank(sessionKey)) {
            return false;
        }
        return mapper.selectCount(new LambdaQueryWrapper<WorkspaceManifestEntity>()
                .eq(WorkspaceManifestEntity::getSessionKey, sessionKey)) > 0;
    }

    /** {@inheritDoc} */
    @Override
    public void insert(WorkspaceManifestEntry entry) {
        WorkspaceManifestEntity entity = new WorkspaceManifestEntity();
        entity.setSessionKey(entry.getSessionKey());
        entity.setSessionId(entry.getSessionId());
        entity.setLogicalPath(entry.getLogicalPath());
        entity.setContentHash(entry.getContentHash());
        entity.setSizeBytes(entry.getSizeBytes());
        entity.setSourceRunKind(entry.getSourceRunKind());
        entity.setSourceRunCode(entry.getSourceRunCode());
        entity.setSourceRunId(entry.getSourceRunId());
        entity.setSourceLane(entry.getSourceLane());
        entity.setSourceMember(entry.getSourceMember());
        entity.setVersion(entry.getVersion());
        entity.setStatus(entry.getStatus() == null
                ? WorkspaceManifestEntry.Status.ACTIVE.name() : entry.getStatus().name());
        entity.setStoragePath(entry.getStoragePath());
        mapper.insert(entity);
        entry.setId(entity.getId());
    }

    /** {@inheritDoc} */
    @Override
    public void supersedeActive(String sessionKey, String logicalPath) {
        if (blank(sessionKey) || blank(logicalPath)) {
            return;
        }
        mapper.update(null, new LambdaUpdateWrapper<WorkspaceManifestEntity>()
                .eq(WorkspaceManifestEntity::getSessionKey, sessionKey)
                .eq(WorkspaceManifestEntity::getLogicalPath, logicalPath)
                .eq(WorkspaceManifestEntity::getStatus, WorkspaceManifestEntry.Status.ACTIVE.name())
                .set(WorkspaceManifestEntity::getStatus, WorkspaceManifestEntry.Status.SUPERSEDED.name()));
    }

    /**
     * 实体 → 领域。
     */
    private static WorkspaceManifestEntry toDomain(WorkspaceManifestEntity entity) {
        WorkspaceManifestEntry entry = new WorkspaceManifestEntry();
        entry.setId(entity.getId());
        entry.setSessionKey(entity.getSessionKey());
        entry.setSessionId(entity.getSessionId());
        entry.setLogicalPath(entity.getLogicalPath());
        entry.setContentHash(entity.getContentHash());
        entry.setSizeBytes(entity.getSizeBytes() == null ? 0L : entity.getSizeBytes());
        entry.setSourceRunKind(entity.getSourceRunKind());
        entry.setSourceRunCode(entity.getSourceRunCode());
        entry.setSourceRunId(entity.getSourceRunId());
        entry.setSourceLane(entity.getSourceLane() == null ? 0 : entity.getSourceLane());
        entry.setSourceMember(entity.getSourceMember());
        entry.setVersion(entity.getVersion() == null ? 1 : entity.getVersion());
        entry.setStatus(WorkspaceManifestEntry.Status.SUPERSEDED.name().equals(entity.getStatus())
                ? WorkspaceManifestEntry.Status.SUPERSEDED : WorkspaceManifestEntry.Status.ACTIVE);
        entry.setStoragePath(entity.getStoragePath());
        entry.setCreateTime(entity.getCreateTime());
        entry.setUpdateTime(entity.getUpdateTime());
        return entry;
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
