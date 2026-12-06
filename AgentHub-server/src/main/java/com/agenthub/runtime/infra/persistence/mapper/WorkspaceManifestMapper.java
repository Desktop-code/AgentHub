package com.agenthub.runtime.infra.persistence.mapper;

import com.agenthub.runtime.infra.persistence.entity.WorkspaceManifestEntity;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

/**
 * workspace_file_manifest 映射。所属域：runtime。
 */
@Mapper
public interface WorkspaceManifestMapper extends BaseMapper<WorkspaceManifestEntity> {
}
