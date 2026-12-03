package com.agenthub.runtime.domain.service.sandbox;

import java.time.Instant;

/**
 * 会话工作区里的一条文件记录。所属域：runtime 的 domain。
 *
 * @param relativePath 相对会话工作区根的路径（统一 / 分隔）
 * @param size         字节数；取不到时为 -1
 * @param modifiedAt   最后修改时间；取不到时为空
 */
public record WorkspaceFileEntry(String relativePath, long size, Instant modifiedAt) {
}
