package com.agenthub.runtime.domain.repository;

import com.agenthub.runtime.domain.model.WorkspaceManifestEntry;

import java.util.List;
import java.util.Optional;

/**
 * 会话工作区文件清单仓储。所属域：runtime 的 domain。
 *
 * <p>清单只由平台播种 / 上交 / 冲突裁决写入，模型与成员没有任何直接写入入口。
 * 同一会话 + 逻辑路径同一时刻只有一行 {@code ACTIVE}；同一波并发冲突时允许多行
 * {@code CONFLICT} 并存，旧版本改为 {@code SUPERSEDED}。
 */
public interface WorkspaceManifestRepository {

    /**
     * 列出某会话当前有效的全部清单行，按逻辑路径排序。
     *
     * <p>冲突行不在其中：冲突解除前不能把任何一份当成唯一正本。
     *
     * @param sessionKey 归一化会话键
     * @return 当前有效行；没有时为空表
     */
    List<WorkspaceManifestEntry> activeBySession(String sessionKey);

    /**
     * 列出某会话当前仍参与正本判断的行（ACTIVE + CONFLICT）。
     *
     * @param sessionKey 归一化会话键
     * @return 当前行；没有时为空表
     */
    List<WorkspaceManifestEntry> currentBySession(String sessionKey);

    /**
     * 列出某会话处于冲突中的行。
     *
     * @param sessionKey 归一化会话键
     * @return 冲突候选；没有时为空表
     */
    List<WorkspaceManifestEntry> conflictsBySession(String sessionKey);

    /**
     * 列出某会话的全部行，含历史 SUPERSEDED；仅用于版本推进与冲突归并。
     *
     * @param sessionKey 归一化会话键
     * @return 全部行；没有时为空表
     */
    List<WorkspaceManifestEntry> allBySession(String sessionKey);

    /**
     * 查某会话某逻辑路径的当前有效行。
     *
     * @param sessionKey 归一化会话键
     * @param logicalPath 相对会话根逻辑路径
     * @return 当前有效行
     */
    Optional<WorkspaceManifestEntry> activeByPath(String sessionKey, String logicalPath);

    /**
     * 按主键查一行。冲突候选下载与用户指定正本时需要。
     *
     * @param id 清单主键
     * @return 清单行
     */
    Optional<WorkspaceManifestEntry> findById(Long id);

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
     * 同一会话 + 逻辑路径已出现过的最大版本号（含 SUPERSEDED）。
     *
     * @param sessionKey 归一化会话键
     * @param logicalPath 逻辑路径
     * @return 最大版本；没有时返回 0
     */
    int maxVersion(String sessionKey, String logicalPath);

    /**
     * 把同一会话 + 逻辑路径的当前有效行标为已被替代。
     *
     * @param sessionKey 归一化会话键
     * @param logicalPath 逻辑路径
     */
    void supersedeActive(String sessionKey, String logicalPath);

    /**
     * 只改状态，不动存储位置。冲突产生时把 ACTIVE 降为 CONFLICT。
     *
     * @param id 清单主键
     * @param status 新状态
     */
    void updateStatus(Long id, WorkspaceManifestEntry.Status status);

    /**
     * 改存储位置并落状态。用户指定正本时把旁路副本提升为正式路径。
     *
     * @param id 清单主键
     * @param storagePath 相对会话根的存储位置
     * @param status 新状态
     */
    void updateStoragePath(Long id, String storagePath, WorkspaceManifestEntry.Status status);

    /**
     * 同时改逻辑路径与存储位置。用于「两份都保留，分别改名」：改名后的每一份都成为
     * 独立正式文件，原短名不再有任何一份当正本。
     *
     * @param id          清单主键
     * @param logicalPath 新的逻辑路径（展示名与正式文件名）
     * @param storagePath 新的相对会话根存储位置
     * @param status      新状态
     */
    void updatePaths(Long id, String logicalPath, String storagePath, WorkspaceManifestEntry.Status status);

    /**
     * 只刷新内容指纹与体积，路径、主键、状态、版本都不动。
     *
     * <p>用于「已各自更名之后追加写」：写手仍写旧短名时，上交按更名证据覆盖他那份正式文件，
     * 这一行仍是同一条登记（下载继续按同一主键），只是大小与哈希换成这次追加后的结果。
     *
     * @param id          清单主键
     * @param contentHash 新内容 SHA-256
     * @param sizeBytes   新内容字节数
     */
    void updateContent(Long id, String contentHash, long sizeBytes);
}
