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
 * <p>只做行映射与状态更新；版本推进、波次判断、先暂存再替换等业务顺序由上层服务负责。
 * 查询一律带 {@code session_key}，不跨会话读文件清单。逻辑路径列使用库默认的
 * {@code utf8mb4_general_ci}，因此大小写不同的同名在查询与唯一键上按同一路径处理。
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
        return byStatuses(sessionKey, List.of(WorkspaceManifestEntry.Status.ACTIVE));
    }

    /** {@inheritDoc} */
    @Override
    public List<WorkspaceManifestEntry> currentBySession(String sessionKey) {
        return byStatuses(sessionKey,
                List.of(WorkspaceManifestEntry.Status.ACTIVE, WorkspaceManifestEntry.Status.CONFLICT));
    }

    /** {@inheritDoc} */
    @Override
    public List<WorkspaceManifestEntry> conflictsBySession(String sessionKey) {
        return byStatuses(sessionKey, List.of(WorkspaceManifestEntry.Status.CONFLICT));
    }

    /** {@inheritDoc} */
    @Override
    public List<WorkspaceManifestEntry> allBySession(String sessionKey) {
        if (blank(sessionKey)) {
            return List.of();
        }
        return mapper.selectList(new LambdaQueryWrapper<WorkspaceManifestEntity>()
                        .eq(WorkspaceManifestEntity::getSessionKey, sessionKey)
                        .orderByAsc(WorkspaceManifestEntity::getLogicalPath)
                        .orderByAsc(WorkspaceManifestEntity::getVersion))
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
    public Optional<WorkspaceManifestEntry> findById(Long id) {
        if (id == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(mapper.selectById(id)).map(WorkspaceManifestRepositoryImpl::toDomain);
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
        entity.setSourceWave(entry.getSourceWave() == null ? "" : entry.getSourceWave());
        entity.setVersion(entry.getVersion());
        entity.setStatus(entry.getStatus() == null
                ? WorkspaceManifestEntry.Status.ACTIVE.name() : entry.getStatus().name());
        entity.setStoragePath(entry.getStoragePath());
        mapper.insert(entity);
        entry.setId(entity.getId());
    }

    /** {@inheritDoc} */
    @Override
    public int maxVersion(String sessionKey, String logicalPath) {
        if (blank(sessionKey) || blank(logicalPath)) {
            return 0;
        }
        WorkspaceManifestEntity latest = mapper.selectOne(new LambdaQueryWrapper<WorkspaceManifestEntity>()
                .eq(WorkspaceManifestEntity::getSessionKey, sessionKey)
                .eq(WorkspaceManifestEntity::getLogicalPath, logicalPath)
                .orderByDesc(WorkspaceManifestEntity::getVersion)
                .last("LIMIT 1"));
        return latest == null || latest.getVersion() == null ? 0 : latest.getVersion();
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

    /** {@inheritDoc} */
    @Override
    public void updateStatus(Long id, WorkspaceManifestEntry.Status status) {
        if (id == null || status == null) {
            return;
        }
        mapper.update(null, new LambdaUpdateWrapper<WorkspaceManifestEntity>()
                .eq(WorkspaceManifestEntity::getId, id)
                .set(WorkspaceManifestEntity::getStatus, status.name()));
    }

    /** {@inheritDoc} */
    @Override
    public void updateStoragePath(Long id, String storagePath, WorkspaceManifestEntry.Status status) {
        if (id == null || blank(storagePath) || status == null) {
            return;
        }
        mapper.update(null, new LambdaUpdateWrapper<WorkspaceManifestEntity>()
                .eq(WorkspaceManifestEntity::getId, id)
                .set(WorkspaceManifestEntity::getStoragePath, storagePath)
                .set(WorkspaceManifestEntity::getStatus, status.name()));
    }

    /** {@inheritDoc} */
    @Override
    public void updatePaths(Long id, String logicalPath, String storagePath,
                            WorkspaceManifestEntry.Status status) {
        if (id == null || blank(logicalPath) || blank(storagePath) || status == null) {
            return;
        }
        mapper.update(null, new LambdaUpdateWrapper<WorkspaceManifestEntity>()
                .eq(WorkspaceManifestEntity::getId, id)
                .set(WorkspaceManifestEntity::getLogicalPath, logicalPath)
                .set(WorkspaceManifestEntity::getStoragePath, storagePath)
                .set(WorkspaceManifestEntity::getStatus, status.name()));
    }

    /** {@inheritDoc} */
    @Override
    public void updateContent(Long id, String contentHash, long sizeBytes) {
        if (id == null || blank(contentHash)) {
            return;
        }
        // 同一条登记只换内容指纹与体积：路径、主键、版本、状态都不动，
        // 这样历史产物行按主键下载时拿到的就是这次追加后的正式文件
        mapper.update(null, new LambdaUpdateWrapper<WorkspaceManifestEntity>()
                .eq(WorkspaceManifestEntity::getId, id)
                .set(WorkspaceManifestEntity::getContentHash, contentHash)
                .set(WorkspaceManifestEntity::getSizeBytes, Math.max(0L, sizeBytes)));
    }

    /**
     * 按状态集合查当前行。
     */
    private List<WorkspaceManifestEntry> byStatuses(String sessionKey,
                                                    List<WorkspaceManifestEntry.Status> statuses) {
        if (blank(sessionKey) || statuses == null || statuses.isEmpty()) {
            return List.of();
        }
        return mapper.selectList(new LambdaQueryWrapper<WorkspaceManifestEntity>()
                        .eq(WorkspaceManifestEntity::getSessionKey, sessionKey)
                        .in(WorkspaceManifestEntity::getStatus, statuses.stream().map(Enum::name).toList())
                        .orderByAsc(WorkspaceManifestEntity::getLogicalPath)
                        .orderByAsc(WorkspaceManifestEntity::getVersion)
                        .orderByAsc(WorkspaceManifestEntity::getId))
                .stream()
                .map(WorkspaceManifestRepositoryImpl::toDomain)
                .toList();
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
        entry.setSourceWave(entity.getSourceWave() == null ? "" : entity.getSourceWave());
        entry.setVersion(entity.getVersion() == null ? 1 : entity.getVersion());
        entry.setStatus(statusOf(entity.getStatus()));
        entry.setStoragePath(entity.getStoragePath());
        entry.setCreateTime(entity.getCreateTime());
        entry.setUpdateTime(entity.getUpdateTime());
        return entry;
    }

    /**
     * 状态字符串 → 枚举；未知值按 ACTIVE 兜底，避免历史脏行让清单整页读不出。
     */
    private static WorkspaceManifestEntry.Status statusOf(String raw) {
        if (WorkspaceManifestEntry.Status.CONFLICT.name().equals(raw)) {
            return WorkspaceManifestEntry.Status.CONFLICT;
        }
        if (WorkspaceManifestEntry.Status.SUPERSEDED.name().equals(raw)) {
            return WorkspaceManifestEntry.Status.SUPERSEDED;
        }
        return WorkspaceManifestEntry.Status.ACTIVE;
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
