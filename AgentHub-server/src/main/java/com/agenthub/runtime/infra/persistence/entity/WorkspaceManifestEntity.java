package com.agenthub.runtime.infra.persistence.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * workspace_file_manifest。所属域：runtime。
 *
 * <p>只记会话逻辑文件与来源运行，不记主机绝对路径、.run 临时目录、模型密钥。
 * 版本由「当前 ACTIVE 行的 version + 1」推进，旧行改 SUPERSEDED。
 */
@Data
@TableName("workspace_file_manifest")
public class WorkspaceManifestEntity {

    @TableId(type = IdType.AUTO)
    private Long id;
    private String sessionKey;
    private Long sessionId;
    private String logicalPath;
    private String contentHash;
    private Long sizeBytes;
    private String sourceRunKind;
    private String sourceRunCode;
    private String sourceRunId;
    private Integer sourceLane;
    private String sourceMember;
    private Integer version;
    private String status;
    private String storagePath;
    private LocalDateTime createTime;
    private LocalDateTime updateTime;
}
