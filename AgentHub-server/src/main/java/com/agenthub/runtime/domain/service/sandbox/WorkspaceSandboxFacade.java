package com.agenthub.runtime.domain.service.sandbox;

import com.agenthub.runtime.domain.service.sandbox.WorkspaceAccessException;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

/**
 * 会话工作区沙箱门面。所属域：runtime 的 domain。
 *
 * <p>业务侧（文件工具、长工具结果落盘、车间工具、后续执行类工具）<b>只允许</b>打这个接口：
 * 参数是「会话 + 相对文件名」，语义是「在这个会话里读、写、列出、执行」，不出现 Docker、
 * 不出现容器创建/销毁。路径前缀、{@code ..}、盘符、符号链接越界与可执行后缀黑名单
 * 由门面统一完成后，再交给当前后端。
 *
 * <p>实现分两种后端：容器后端（独立执行环境）与目录后端（与改前目录隔离一致）。
 * Windows 与 Linux 共用本接口，差异只落在后端实现与挂载路径转换。
 */
public interface WorkspaceSandboxFacade {

    /** 默认单文件字节上限：4MB，与文件工具既有上限一致；配置覆盖后以门面返回值为准 */
    long DEFAULT_MAX_FILE_BYTES = 4L * 1024 * 1024;
    /** 默认单会话长期目录上限：256MB；与配置默认值同源 */
    long DEFAULT_MAX_SESSION_BYTES = 256L * 1024 * 1024;

    /**
     * @return true 表示宿主工作区根可用；false 时所有读写都应被拒绝
     */
    boolean available();

    /**
     * 单文件上限。播种 / 上传 / 工具读取都从这里取，避免各处各写一套硬编码。
     *
     * @return 生效的单文件字节上限
     */
    default long maxFileBytes() {
        return DEFAULT_MAX_FILE_BYTES;
    }

    /**
     * 单会话长期目录上限。上交、播种、上传、解压都从这里取；目录 / 容器后端按当前实现返回配置值。
     *
     * @return 生效的单会话字节上限
     */
    default long maxSessionBytes() {
        return DEFAULT_MAX_SESSION_BYTES;
    }

    /**
     * @return 当前进程实际选定的后端
     */
    SandboxMode activeMode();

    /**
     * @param normalizedSessionKey 已归一化的会话键，如 {@code trial-123}
     * @return 该会话最近一次实际使用的模式；未用过时是当前有效模式
     */
    SandboxMode modeOf(String normalizedSessionKey);

    /**
     * 只读：该会话是否已经显式落定过后端。未落定返回 null，不触发任何探活。
     *
     * @param normalizedSessionKey 已归一化的会话键
     * @return 已落定的模式；未落定为 null
     */
    default SandboxMode sessionModeOf(String normalizedSessionKey) {
        return modeOf(normalizedSessionKey);
    }

    /**
     * @return true 表示配置为强制目录；此时探活不得把任何会话升级成容器
     */
    default boolean configuredDirectory() {
        return false;
    }

    /**
     * @param rawSessionId 引擎注入的原始 sessionId
     * @return 归一化后的会话键
     * @throws WorkspaceAccessException 会话标识缺失或不可用
     */
    String sessionKey(String rawSessionId);

    /**
     * 在当前会话工作区写文件。
     *
     * @param rawSessionId 引擎注入的原始 sessionId
     * @param fileName     相对文件名（可带子目录，可带 /workspace/ 前缀）
     * @param content      写入内容
     * @param mode         覆盖 / 追加 / 仅新建
     * @param maxBytes     写入后文件允许的最大字节数；超过即拒绝
     * @return 写入结果（相对路径、本次字节、写完后的总字节）
     * @throws WorkspaceAccessException 会话缺失、路径越界、后缀被禁、文件已存在或超过上限
     */
    WorkspaceWriteResult write(String rawSessionId, String fileName, byte[] content,
                               WorkspaceWriteMode mode, long maxBytes);

    /**
     * 读取当前会话工作区的文件。
     *
     * @param rawSessionId 原始 sessionId
     * @param fileName     相对文件名
     * @param maxBytes     允许读取的最大字节数；超过即拒绝，避免把大文件读进堆
     * @return 文件原始字节
     * @throws WorkspaceAccessException 会话缺失、路径越界、文件不存在或超过上限
     */
    byte[] read(String rawSessionId, String fileName, long maxBytes);

    /**
     * 判断当前会话工作区里是否有这个文件（含目录）。
     *
     * @param rawSessionId 原始 sessionId
     * @param fileName     相对文件名
     * @return true 表示存在
     * @throws WorkspaceAccessException 会话缺失或路径越界
     */
    boolean exists(String rawSessionId, String fileName);

    /**
     * 列出当前会话工作区里的普通文件（不跟随符号链接）。
     *
     * @param rawSessionId 原始 sessionId
     * @param maxDepth     递归深度上限
     * @param maxEntries   最多返回条数（超过时调用方按截断处理）
     * @return 按相对路径排序的文件记录
     * @throws WorkspaceAccessException 会话缺失或目录不可读
     */
    List<WorkspaceFileEntry> list(String rawSessionId, int maxDepth, int maxEntries);

    /**
     * 面向模型 / 前端的 /workspace/ 文件列表。
     *
     * <p>默认与 {@link #list(String, int, int)} 相同；实现可把会话根上已补登记、
     * 尚未播种进当前运行沙箱的 LEGACY 旧文件一并列出。内部「线路是否已有文件」这类
     * 判空逻辑必须继续用 {@link #list(String, int, int)}，不能被旧根条目误判成已播种。
     *
     * @param rawSessionId 原始 sessionId
     * @param maxDepth     递归深度上限
     * @param maxEntries   最多返回条数
     * @return 按相对路径排序的文件记录
     * @throws WorkspaceAccessException 会话缺失或目录不可读
     */
    default List<WorkspaceFileEntry> listWithSessionRoot(String rawSessionId, int maxDepth, int maxEntries) {
        return list(rawSessionId, maxDepth, maxEntries);
    }

    /**
     * 在当前会话的沙箱内执行命令。
     *
     * <p>目录后端不支持执行，会抛出明确异常；容器后端在容器内执行，产物写进挂载工作区。
     * 本方法只给现有/后续执行类工具使用，不对用户直接暴露「任意脚本」入口。
     *
     * @param rawSessionId 原始 sessionId
     * @param command      命令与参数（不经过 shell，避免拼接注入）
     * @param timeout      单次执行时限
     * @return 退出码与输出
     * @throws WorkspaceAccessException 目录后端、沙箱不可用或执行环境失效
     */
    WorkspaceExecResult exec(String rawSessionId, List<String> command, Duration timeout);

    /**
     * 解析出宿主上已通过路径校验的文件路径，供 HTTP 下载使用。
     *
     * <p>这不是工具入口：容器后端的产物始终落在挂载的宿主工作区，因此下载仍读同一份目录。
     *
     * @param rawSessionId 原始 sessionId
     * @param fileName     相对文件名
     * @return 宿主绝对路径
     * @throws WorkspaceAccessException 会话缺失或路径越界
     */
    Path resolveHostPath(String rawSessionId, String fileName);

    /**
     * 当前运行 / 线路沙箱根。播种、上交、清单登记使用；没有作用域时即会话根。
     *
     * <p>只给平台内部服务使用，不向模型或前端透出。
     *
     * @param rawSessionId 原始 sessionId（可带运行作用域编码）
     * @return 当前沙箱根
     */
    Path sandboxRoot(String rawSessionId);

    /**
     * 会话长期根。上交目标与「运行前已有文件」扫描使用，绝不指向临时运行目录。
     *
     * @param rawSessionId 原始 sessionId（可带运行作用域编码）
     * @return 会话根
     */
    Path longTermSessionRoot(String rawSessionId);

    /**
     * 把相对文件名解析成当前沙箱内宿主路径。仍走同一套路径校验与后缀黑名单。
     *
     * @param rawSessionId 原始 sessionId
     * @param fileName     相对文件名
     * @return 已校验的宿主路径
     * @throws WorkspaceAccessException 会话缺失或路径越界
     */
    Path resolveInsideSandbox(String rawSessionId, String fileName);

    /**
     * 解析平台内部存储位置（含 {@code .ah-conflict} 冲突副本），供冲突裁决与候选下载使用。
     *
     * <p>只给已鉴权的平台服务使用，不向模型或前端透出；仍走同一套 {@code ..}、绝对路径
     * 与 canonicalPath 前缀校验，只是放行平台保留区。
     *
     * @param rawSessionId 原始 sessionId（作用域会被忽略，只看会话长期根）
     * @param storagePath  清单里的相对存储位置
     * @return 已校验的宿主路径
     * @throws WorkspaceAccessException 工作区不可用、路径越界
     */
    Path resolveStoredPath(String rawSessionId, String storagePath);

    /**
     * 本次调用真正落到的相对路径。
     *
     * <p>用于把「用户已选各自更名、写手仍写旧短名」的写入如实告诉模型：工具返回的路径
     * 必须是他那份正式文件，而不是他以为的旧短名。默认实现不改写，返回去掉虚拟前缀的入参；
     * 目录 / 容器门面会按会话与写手成员键再解析一次。
     *
     * @param rawSessionId 原始 sessionId（可带作用域编码）
     * @param fileName     相对文件名，可带 {@code /workspace/} 前缀
     * @return 相对会话根的实际路径（{@code /} 分隔，不含虚拟前缀）
     */
    default String actualPath(String rawSessionId, String fileName) {
        String value = fileName == null ? "" : fileName.trim().replace('\\', '/');
        if (value.startsWith("/workspace/")) {
            return value.substring("/workspace/".length());
        }
        if (value.startsWith("workspace/")) {
            return value.substring("workspace/".length());
        }
        return value.startsWith("/") ? value.substring(1) : value;
    }
}
