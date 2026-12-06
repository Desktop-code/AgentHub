package com.agenthub.runtime.domain.repository;

import com.agenthub.runtime.domain.model.WorkspaceManifestEntry;

import java.util.List;
import java.util.Optional;

/**
 * 会话工作区文件清单仓储。所属域：runtime 的 domain。
 *
 * <p>清单只由平台播种 / 上交写入，模型与成员没有任何直接写入入口。
 * 同一会话 + 逻辑路径同时只有一行 {@code ACTIVE}，旧版本改为 {@code SUPERSEDED}。
 */
public interface WorkspaceManifestRepository {

    /**
     * 列出某会话当前有效的全部清单行，按逻辑路径排序。
     *
     * @param sessionKey 归一化会话键
     * @return 当前有效行；没有时为空表
     */
    List<WorkspaceManifestEntry> activeBySession(String sessionKey);

    /**
     * 查某会话某逻辑路径的当前有效行。
     *
     * @param sessionKey 归一化会话键
     * @param logicalPath 相对会话根逻辑路径
     * @return 当前有效行
     */
    Optional<WorkspaceManifestEntry> activeByPath(String sessionKey, String logicalPath);

    /**
     * 该会话是否已经登记过任意文件。用于「升级前已有文件只扫描补登记一次」。
     *
     * @param sessionKey 归一化会话键
     * @return true 表示已有清单行
     */
    boolean hasAny(String sessionKey);

    /**
     * 新增一行。
     *
     * @param entry 清单行；id 由库生成
     */
    void insert(WorkspaceManifestEntry entry);

    /**
     * 把同一会话 + 逻辑路径的当前有效行标为已被替代。
     *
     * @param sessionKey 归一化会话键
     * @param logicalPath 逻辑路径
     */
    void supersedeActive(String sessionKey, String logicalPath);
}
