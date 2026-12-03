package com.agenthub.runtime.infra.sandbox;

import com.agenthub.runtime.domain.service.sandbox.SandboxMode;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceExecResult;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceFileEntry;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceWriteMode;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceWriteResult;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

/**
 * 沙箱后端的内部契约。所属域：runtime 的 infra。
 *
 * <p>只被门面调用；路径校验已经在门面完成，因此实现可以假定
 * {@code root} 已存在且 {@code relative} 已通过越界与后缀检查。
 * 容器后端仍会由容器内执行代理再做一次同样的校验（纵深防御）。
 */
interface WorkspaceSandboxBackend {

    /**
     * @return 本后端对应的隔离形态
     */
    SandboxMode mode();

    /**
     * 写文件。
     *
     * @param sessionKey 会话键
     * @param root       宿主工作区根
     * @param relative   已校验的相对路径
     * @param content    内容
     * @param writeMode  覆盖 / 追加 / 仅新建
     * @param maxBytes   写入后允许的最大字节数；&le;0 表示不限制
     * @return 写入结果
     */
    WorkspaceWriteResult write(String sessionKey, Path root, String relative, byte[] content,
                               WorkspaceWriteMode writeMode, long maxBytes);

    /**
     * 读文件。
     *
     * @param sessionKey 会话键
     * @param root       宿主工作区根
     * @param relative   已校验的相对路径
     * @param maxBytes   允许读取的最大字节数；&le;0 表示不限制
     * @return 文件原始字节
     */
    byte[] read(String sessionKey, Path root, String relative, long maxBytes);

    /**
     * @param sessionKey 会话键
     * @param root       宿主工作区根
     * @param relative   已校验的相对路径
     * @return true 表示存在
     */
    boolean exists(String sessionKey, Path root, String relative);

    /**
     * 列普通文件。
     *
     * @param sessionKey 会话键
     * @param root       宿主工作区根
     * @param maxDepth   递归深度
     * @param maxEntries 最多返回条数
     * @return 按相对路径排序的条目
     */
    List<WorkspaceFileEntry> list(String sessionKey, Path root, int maxDepth, int maxEntries);

    /**
     * 执行命令。
     *
     * @param sessionKey 会话键
     * @param root       宿主工作区根
     * @param command    命令与参数
     * @param timeout    单次时限
     * @return 执行结果
     */
    WorkspaceExecResult exec(String sessionKey, Path root, List<String> command, Duration timeout);
}
