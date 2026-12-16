package com.agenthub.runtime.infra.sandbox;

import com.agenthub.runtime.domain.service.sandbox.WorkspaceAccessException;
import com.agenthub.runtime.domain.service.sandbox.SandboxMode;
import com.agenthub.runtime.domain.service.sandbox.SandboxRuntime;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceErrorTexts;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceExecResult;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceFileEntry;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceRenameAliases;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceRunGuard;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceSandboxFacade;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceScope;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceScopeCodec;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceWriteMode;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceWriteResult;
import com.agenthub.runtime.infra.agentscope.builtin.WorkspaceSandbox;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 沙箱门面的默认实现：先统一校验，再按运行态选择目录/容器后端。所属域：runtime 的 infra。
 *
 * <p>校验职责与原 {@link WorkspaceSandbox} 完全一致：绝对路径、盘符、{@code ..}、
 * 符号链接越界与可执行后缀都在这里拦下，然后再交给当前后端。这样容器后端和目录后端
 * 不需要各写一套路径规则，也不会出现「一侧禁了脚本后缀、另一侧忘了禁」。
 *
 * <p>降级规则：
 * <ul>
 *   <li>auto：容器后端运行中失败 → 记运行态降级 + 本次调用改走目录；</li>
 *   <li>container：探测失败或运行中失败 → 抛可读异常，绝不静默写宿主盘；</li>
 *   <li>directory：始终目录，执行接口明确拒绝。</li>
 * </ul>
 */
@Component
public class DefaultWorkspaceSandboxFacade implements WorkspaceSandboxFacade {

    private static final Logger log = LoggerFactory.getLogger(DefaultWorkspaceSandboxFacade.class);

    private final WorkspaceSandbox sandbox;
    private final WorkspaceSandboxBackend directory;
    private final WorkspaceSandboxBackend container;
    private final SandboxRuntime runtime;
    private final SandboxProperties properties;
    private final WorkspaceLimitsProperties limits;
    private final WorkspaceRenameAliases renameAliases;

    /**
     * 兼容旧调用（测试与少量手工装配）：配额使用默认值。
     *
     * @param sandbox    现有路径校验与宿主工作区根
     * @param directory  目录后端
     * @param container  容器后端；纯目录测试可为空
     * @param runtime    运行态（当前模式、降级、会话标记）
     * @param properties 模式配置
     */
    public DefaultWorkspaceSandboxFacade(WorkspaceSandbox sandbox, DirectorySandboxBackend directory,
                                         ContainerSandboxBackend container, SandboxRuntime runtime,
                                         SandboxProperties properties) {
        this(sandbox, directory, container, runtime, properties, new WorkspaceLimitsProperties());
    }

    /**
     * @param sandbox    现有路径校验与宿主工作区根
     * @param directory  目录后端
     * @param container  容器后端；纯目录测试可为空
     * @param runtime    运行态（当前模式、降级、会话标记）
     * @param properties 模式配置
     * @param limits     单文件 / 单沙箱配额
     */
    public DefaultWorkspaceSandboxFacade(WorkspaceSandbox sandbox, DirectorySandboxBackend directory,
                                         ContainerSandboxBackend container, SandboxRuntime runtime,
                                         SandboxProperties properties, WorkspaceLimitsProperties limits) {
        this(sandbox, directory, container, runtime, properties, limits, WorkspaceRenameAliases.NONE);
    }

    /**
     * 生产装配：多一个「旧短名落点改写」证据源，工具写入的直接落点与上交一致。
     *
     * @param sandbox       现有路径校验与宿主工作区根
     * @param directory     目录后端
     * @param container     容器后端；纯目录测试可为空
     * @param runtime       运行态（当前模式、降级、会话标记）
     * @param properties    模式配置
     * @param limits        单文件 / 单沙箱配额
     * @param renameAliases 已各自更名文件的落点改写；空按不改写处理
     */
    @Autowired
    public DefaultWorkspaceSandboxFacade(WorkspaceSandbox sandbox, DirectorySandboxBackend directory,
                                         ContainerSandboxBackend container, SandboxRuntime runtime,
                                         SandboxProperties properties, WorkspaceLimitsProperties limits,
                                         WorkspaceRenameAliases renameAliases) {
        this.sandbox = sandbox;
        this.directory = directory;
        this.container = container;
        this.runtime = runtime;
        this.properties = properties;
        this.limits = limits == null ? new WorkspaceLimitsProperties() : limits;
        this.renameAliases = renameAliases == null ? WorkspaceRenameAliases.NONE : renameAliases;
    }

    /**
     * 纯目录门面工厂，供不启动 Spring、没有 Docker 的单元测试使用。
     *
     * @param sandbox 已配置好的路径校验器
     * @return 永远走目录后端的门面
     */
    public static WorkspaceSandboxFacade directoryOnly(WorkspaceSandbox sandbox) {
        return directoryOnly(sandbox, WorkspaceRenameAliases.NONE);
    }

    /**
     * 纯目录门面工厂，带旧短名落点改写，供不启动 Spring 的单测覆盖工具侧路径。
     *
     * @param sandbox       已配置好的路径校验器
     * @param renameAliases 落点改写证据源；空按不改写处理
     * @return 永远走目录后端的门面
     */
    public static WorkspaceSandboxFacade directoryOnly(WorkspaceSandbox sandbox,
                                                       WorkspaceRenameAliases renameAliases) {
        SandboxProperties props = new SandboxProperties();
        props.setMode(SandboxProperties.MODE_DIRECTORY);
        return new DefaultWorkspaceSandboxFacade(sandbox, new DirectorySandboxBackend(), null,
                SandboxRuntime.directoryOnly(), props, new WorkspaceLimitsProperties(), renameAliases);
    }

    @Override
    public boolean available() {
        return sandbox.available();
    }

    @Override
    public SandboxMode activeMode() {
        return runtime.effectiveMode();
    }

    @Override
    public SandboxMode modeOf(String normalizedSessionKey) {
        return runtime.modeOf(normalizedSessionKey);
    }

    @Override
    public SandboxMode sessionModeOf(String normalizedSessionKey) {
        return runtime.sessionModeOf(normalizedSessionKey);
    }

    @Override
    public boolean configuredDirectory() {
        return properties.forceDirectory();
    }

    @Override
    public String sessionKey(String rawSessionId) {
        return sandbox.sessionKey(rawSessionId);
    }

    /**
     * @return 生效的单文件字节上限；播种 / 上传读大文件时与写入配额同源
     */
    @Override
    public long maxFileBytes() {
        return limits.effectiveMaxFileBytes();
    }

    @Override
    public long maxSessionBytes() {
        return limits.effectiveMaxSessionBytes();
    }

    @Override
    public WorkspaceWriteResult write(String rawSessionId, String fileName, byte[] content,
                                      WorkspaceWriteMode mode, long maxBytes) {
        requireWritable(rawSessionId);
        // 工具写入直接落到正式文件：返回的相对路径也就是模型看到的那份正式名
        Target target = fileTarget(rawSessionId, fileName, true);
        byte[] body = content == null ? new byte[0] : content;
        // 单文件、单沙箱两道配额都在门面一次做完，工具与播种 / 上传入口不再各自硬编码
        enforceQuota(target, body.length, mode, maxBytes);
        return call(target, "write",
                backend -> backend.write(target.sessionKey, target.root, target.relative, body, mode, maxBytes),
                backend -> backend.write(target.sessionKey, target.root, target.relative, body, mode, maxBytes));
    }

    @Override
    public byte[] read(String rawSessionId, String fileName, long maxBytes) {
        Target target = fileTarget(rawSessionId, fileName, true);
        try {
            return call(target, "read",
                    backend -> backend.read(target.sessionKey, target.root, target.relative, maxBytes),
                    backend -> backend.read(target.sessionKey, target.root, target.relative, maxBytes));
        } catch (WorkspaceAccessException ex) {
            // 旧会话升级前落在会话根、尚未登记清单的文件：补登记前仍要能读。
            // 只在「当前作用域根没有」时回落，且只读会话长期根，不做物理搬迁、不进 /workspace 列表。
            byte[] legacy = readLegacy(target, maxBytes);
            if (legacy != null) {
                return legacy;
            }
            throw ex;
        }
    }

    /**
     * 读取旧会话根上的未登记文件（双读）。
     *
     * <p>作用域根与会话根相同时没有旧布局，直接返回 {@code null}；文件不存在、过大或路径不合法
     * 也返回 {@code null}，让调用方抛出原始错误，避免把「缺文件」伪装成其它失败。
     *
     * @param target   已校验的当前作用域目标
     * @param maxBytes 允许读取的最大字节数
     * @return 旧根文件内容；没有可读旧文件时为 null
     */
    private byte[] readLegacy(Target target, long maxBytes) {
        if (!target.scoped || target.sessionRoot == null) {
            return null;
        }
        try {
            java.nio.file.Path legacy = sandbox.resolveStored(target.sessionRoot, target.relative);
            if (!java.nio.file.Files.isRegularFile(legacy)) {
                return null;
            }
            long size = java.nio.file.Files.size(legacy);
            if (maxBytes > 0 && size > maxBytes) {
                return null;
            }
            return java.nio.file.Files.readAllBytes(legacy);
        } catch (WorkspaceAccessException | java.io.IOException ex) {
            // 双读是兼容路径，失败不能盖住当前作用域的原始错误
            return null;
        }
    }

    @Override
    public boolean exists(String rawSessionId, String fileName) {
        Target target = fileTarget(rawSessionId, fileName, true);
        boolean exists = call(target, "exists",
                backend -> backend.exists(target.sessionKey, target.root, target.relative),
                backend -> backend.exists(target.sessionKey, target.root, target.relative));
        if (exists || !target.scoped) {
            return exists;
        }
        // 与读取同一口径：补登记完成前，旧根上的文件也算存在，避免老会话工具误判
        try {
            return java.nio.file.Files.isRegularFile(
                    sandbox.resolveStored(target.sessionRoot, target.relative));
        } catch (WorkspaceAccessException ex) {
            return false;
        }
    }

    @Override
    public List<WorkspaceFileEntry> list(String rawSessionId, int maxDepth, int maxEntries) {
        Target target = sessionTarget(rawSessionId);
        List<WorkspaceFileEntry> entries = call(target, "list",
                backend -> backend.list(target.sessionKey, target.root, maxDepth, maxEntries),
                backend -> backend.list(target.sessionKey, target.root, maxDepth, maxEntries));
        // 运行临时区只在平台内部使用；列目录绝不把 .run / 版本区漏给模型或前端
        return entries.stream()
                .filter(entry -> !isReservedPath(entry.relativePath()))
                .toList();
    }

    /**
     * 面向模型 / 前端的 /workspace/ 列表：在当前沙箱之外补上会话根的 LEGACY 旧文件。
     *
     * <p>与 {@link #list} 分开的原因：内部判空（线路是否已有文件、父级输入是否已存在）
     * 只看当前沙箱；若把会话根条目混进去，新线路会被误判成「已播种」而跳过输入拷贝。
     */
    @Override
    public List<WorkspaceFileEntry> listWithSessionRoot(String rawSessionId, int maxDepth, int maxEntries) {
        Target target = sessionTarget(rawSessionId);
        /*
         * 运行沙箱可能还没落任何文件（只读本轮、尚未写入）：把不存在的 scoped 根当空表，
         * 才能继续合并会话根上的 LEGACY 旧文件；非 scoped 会话根仍按原错误如实抛出。
         */
        List<WorkspaceFileEntry> entries = target.scoped && !java.nio.file.Files.isDirectory(target.root)
                ? List.of()
                : call(target, "list",
                        backend -> backend.list(target.sessionKey, target.root, maxDepth, maxEntries),
                        backend -> backend.list(target.sessionKey, target.root, maxDepth, maxEntries));
        /*
         * 运行态只列当前沙箱会漏掉「会话根上已有、尚未播种进来」的旧文件：
         * 它们已被补登记为 LEGACY，读取也走旧根双读，列目录必须同口径可见。
         * 同路径以当前沙箱为准，避免用旧大小 / 旧时间覆盖本轮的改动。
         */
        if (target.scoped && target.sessionRoot != null && !target.sessionRoot.equals(target.root)) {
            entries = mergeSessionRoot(target, entries, maxDepth, maxEntries);
        }
        return entries.stream()
                .filter(entry -> !isReservedPath(entry.relativePath()))
                .toList();
    }

    /**
     * 合并会话长期根与当前运行沙箱的文件列表。
     *
     * <p>只做只读枚举：不搬文件、不改清单。当前沙箱里已有的同路径条目优先；
     * 会话根的 {@code .run} / {@code .ah-*} / 历史区 / 线路目录仍由统一保留区规则挡掉。
     *
     * @param target       已解析的当前作用域
     * @param scopedEntries 当前沙箱列出的条目
     * @param maxDepth     递归深度上限
     * @param maxEntries   最多返回条数
     * @return 合并并按路径排序后的条目
     */
    private List<WorkspaceFileEntry> mergeSessionRoot(Target target, List<WorkspaceFileEntry> scopedEntries,
                                                      int maxDepth, int maxEntries) {
        Map<String, WorkspaceFileEntry> merged = new LinkedHashMap<>();
        for (WorkspaceFileEntry entry : scopedEntries) {
            if (!isReservedPath(entry.relativePath())) {
                merged.put(entry.relativePath(), entry);
            }
        }
        if (directory == null) {
            return new ArrayList<>(merged.values());
        }
        try {
            for (WorkspaceFileEntry entry : directory.list(target.sessionKey, target.sessionRoot,
                    Math.max(1, maxDepth), Math.max(1, maxEntries))) {
                if (!isReservedPath(entry.relativePath())) {
                    merged.putIfAbsent(entry.relativePath(), entry);
                }
            }
        } catch (RuntimeException ex) {
            // 旧根枚举失败只影响兼容可见性，不能把当前沙箱的列目录一起打断
            log.warn("[Agent][workspace] 列出会话根旧文件失败 session={} cause={}",
                    target.sessionKey, brief(ex.getMessage()));
        }
        return merged.values().stream()
                .sorted(Comparator.comparing(entry -> entry.relativePath().toLowerCase(Locale.ROOT)))
                .limit(Math.max(1, maxEntries))
                .toList();
    }

    /**
     * 判断相对路径是否落在平台保留区。只按首段判断，避免误伤普通文件名；
     * 具体口径与路径校验共用 {@link WorkspaceSandbox#isReservedSegment(String)}，
     * 因此 {@code lane-N} / {@code .run} / {@code .history} 都不会出现在虚拟列表里。
     */
    private static boolean isReservedPath(String relativePath) {
        if (relativePath == null || relativePath.isBlank()) {
            return false;
        }
        String normalized = relativePath.replace('\\', '/');
        int slash = normalized.indexOf('/');
        String first = slash < 0 ? normalized : normalized.substring(0, slash);
        return WorkspaceSandbox.isReservedSegment(first);
    }

    @Override
    public WorkspaceExecResult exec(String rawSessionId, List<String> command, Duration timeout) {
        // 执行没有「根文件」可校验，只解析会话，确认工作区可用
        Target target = sessionTarget(rawSessionId);
        if (command == null || command.isEmpty()) {
            throw new WorkspaceAccessException("执行命令不能为空。");
        }
        // 参数校验完成后才解析后端；未落定会话在这里触发一次懒启动探活
        // 按会话级键解析：同一会话的并行线路共用一次 Docker 懒探测，不在每条线上重复卡 4~6 秒
        SandboxMode mode = runtime.resolveForTool(target.modeKey);
        if (mode == SandboxMode.DIRECTORY) {
            throw new WorkspaceAccessException("当前为目录隔离，不能在沙箱内执行命令。需要执行请启用容器隔离。");
        }
        requireContainerReady();
        try {
            WorkspaceExecResult result = container.exec(target.sessionKey, target.root, command, timeout);
            markMode(target, SandboxMode.CONTAINER);
            return result;
        } catch (SandboxUnavailableException ex) {
            if (!properties.autoMode()) {
                // 强制容器：本次可见失败，标记后下一次调用仍可重新探活
                runtime.onContainerFailure(ex.getMessage());
                throw new WorkspaceAccessException("沙箱不可用：" + WorkspaceErrorTexts.scrub(ex.getMessage()));
            }
            // 自动模式运行中失效：可见降级，但执行本身没有目录版兜底，必须明确失败。
            // 本会话固定为目录，后续调用不再探活、不翻回容器。
            runtime.degradeToDirectory(ex.getMessage());
            markMode(target, SandboxMode.DIRECTORY);
            throw new WorkspaceAccessException("沙箱已降为目录隔离，本次命令无法执行。请重启 Docker 后重试。");
        }
    }

    @Override
    public Path resolveHostPath(String rawSessionId, String fileName) {
        return fileTarget(rawSessionId, fileName, false).hostPath;
    }

    @Override
    public Path sandboxRoot(String rawSessionId) {
        return sessionTarget(rawSessionId).root;
    }

    @Override
    public Path longTermSessionRoot(String rawSessionId) {
        if (!sandbox.available()) {
            throw new WorkspaceAccessException("工作区尚未配置可用目录，无法读写文件。");
        }
        return sandbox.longTermSessionRoot(rawSessionId);
    }

    @Override
    public Path resolveInsideSandbox(String rawSessionId, String fileName) {
        return fileTarget(rawSessionId, fileName, false).hostPath;
    }

    /**
     * 本次调用实际落到的相对路径；工具据此如实告诉模型正式文件名。
     *
     * <p>只做路径解析与证据查询，不触发配额、不搬文件；解析异常时退回入参，
     * 由真正的读写调用给出可读失败文案。
     */
    @Override
    public String actualPath(String rawSessionId, String fileName) {
        if (fileName == null || fileName.isBlank() || !sandbox.available()) {
            return WorkspaceSandboxFacade.super.actualPath(rawSessionId, fileName);
        }
        try {
            return fileTarget(rawSessionId, fileName, true).relative;
        } catch (RuntimeException ex) {
            return WorkspaceSandboxFacade.super.actualPath(rawSessionId, fileName);
        }
    }

    @Override
    public Path resolveStoredPath(String rawSessionId, String storagePath) {
        if (!sandbox.available()) {
            throw new WorkspaceAccessException("工作区尚未配置可用目录，无法读写文件。");
        }
        // 存储位置只可能落在会话长期根：冲突副本、历史版本都不在运行临时目录里
        Path root = sandbox.longTermSessionRoot(rawSessionId);
        return sandbox.resolveStored(root, storagePath);
    }

    /**
     * 运行进入失败 / 超时 / 中断后拒绝再写该沙箱；读与下载不受影响。
     *
     * @param rawSessionId 原始 sessionId（可带作用域）
     */
    private static void requireWritable(String rawSessionId) {
        WorkspaceScopeCodec.Decoded decoded = WorkspaceScopeCodec.decode(rawSessionId);
        if (decoded.chain().isEmpty()) {
            return;
        }
        WorkspaceScope scope = new WorkspaceScope(decoded.base(), "", decoded.chain());
        // 单条线路失败按本线路链键关闭；整次运行超时 / 取消按最外层运行键关闭
        String chainKey = WorkspaceScopeCodec.encode("", decoded.chain());
        if (WorkspaceRunGuard.rejects(chainKey) || WorkspaceRunGuard.rejects(scope.runKey())) {
            throw new WorkspaceAccessException("本次运行已结束，不能再写入工作区；请重新发起一次运行。");
        }
    }

    /**
     * 单文件 + 单沙箱配额。检查发生在真正落盘之前，错误文案只说明上限，不带任何主机路径。
     *
     * @param target  已校验目标
     * @param incoming 本次写入字节数
     * @param mode    覆盖 / 追加 / 仅新建
     * @param callerMax 调用方（工具）给的单文件上限；≤0 表示不额外限制
     */
    private void enforceQuota(Target target, long incoming, WorkspaceWriteMode mode, long callerMax) {
        long effectiveFileLimit = limits.effectiveMaxFileBytes();
        if (callerMax > 0) {
            effectiveFileLimit = Math.min(effectiveFileLimit, callerMax);
        }
        long existing = sizeOf(target.hostPath);
        // 追加按已有 + 新增算最终大小；覆盖按新内容算；仅新建在文件已存在时交给后端报错
        long resulting = mode == WorkspaceWriteMode.APPEND ? existing + incoming : incoming;
        if (resulting > effectiveFileLimit) {
            throw new WorkspaceAccessException("文件超过单文件上限（" + humanBytes(effectiveFileLimit)
                    + "），请拆分或压缩后再写入。");
        }
        long used = usedBytes(target.root, false);
        long delta = Math.max(0L, resulting - existing);
        long sandboxLimit = limits.effectiveMaxSandboxBytes();
        if (used + delta > sandboxLimit) {
            throw new WorkspaceAccessException("当前工作区已超过单沙箱上限（" + humanBytes(sandboxLimit)
                    + "），请清理不再需要的临时文件后再写入。");
        }
        // 会话总容量只在「直接落会话根」时同步卡住；运行 / 线路临时沙箱的产物最终要上交，
        // 由上交入口按同一上限统一校验，避免写临时目录时把尚未定稿的体积重复算进会话。
        if (!target.scoped) {
            long sessionUsed = usedBytes(target.sessionRoot, true);
            long sessionLimit = limits.effectiveMaxSessionBytes();
            if (sessionUsed + delta > sessionLimit) {
                throw new WorkspaceAccessException("会话工作区空间不足（上限 " + humanBytes(sessionLimit)
                        + "），请清理旧文件或拆分后再写入。");
            }
        }
    }

    /**
     * 取已有文件大小；目录或不存在按 0 处理。
     */
    private static long sizeOf(Path path) {
        try {
            return java.nio.file.Files.isRegularFile(path) ? java.nio.file.Files.size(path) : 0L;
        } catch (java.io.IOException ex) {
            return 0L;
        }
    }

    /**
     * 统计沙箱内普通文件总字节。
     *
     * @param root            要统计的根
     * @param excludeReserved true 表示跳过 {@code .run} / {@code lane-N} / {@code .ah-*} 等平台保留区，
     *                        用于会话总容量口径：临时产物尚未上交，不能先算进正式配额
     */
    private static long usedBytes(Path root, boolean excludeReserved) {
        if (root == null || !java.nio.file.Files.isDirectory(root)) {
            return 0L;
        }
        try (java.util.stream.Stream<Path> stream = java.nio.file.Files.walk(root)) {
            return stream.filter(java.nio.file.Files::isRegularFile)
                    .filter(path -> !excludeReserved
                            || !isReservedPath(WorkspaceSandbox.relativeOf(root, path)))
                    .mapToLong(DefaultWorkspaceSandboxFacade::sizeOf)
                    .sum();
        } catch (java.io.IOException ex) {
            // 统计失败不放行也不误伤：按已用为 0 继续，由后端磁盘错误兜底
            log.warn("[Agent][sandbox] 统计沙箱占用失败 cause={}", brief(ex.getMessage()));
            return 0L;
        }
    }

    /**
     * 把字节数转成模型可读的中文上限说明，不带主机路径。
     */
    private static String humanBytes(long bytes) {
        if (bytes >= 1024 * 1024) {
            long mb = bytes / (1024 * 1024);
            return mb + " MB";
        }
        if (bytes >= 1024) {
            return (bytes / 1024) + " KB";
        }
        return bytes + " 字节";
    }

    /**
     * 统一执行「校验 → 选择后端 → 失败降级」。
     *
     * @param target      已校验的目标
     * @param operation   操作名（日志用）
     * @param dirCall     目录后端调用；执行类操作传 null 表示没有目录兜底
     * @param containerCall 容器后端调用；纯目录测试可为 null
     * @param <T>         返回类型
     * @return 后端结果
     */
    private <T> T call(Target target, String operation,
                       BackendCall<T> dirCall, BackendCall<T> containerCall) {
        // 路径校验已在 target() 完成；这里才解析后端，未落定会话会触发一次懒启动探活
        // 按会话级键解析：并行线路的沙箱键各自带作用域摘要，若直接拿来探测，
        // 每条线 / 每位成员都会重新探一次 Docker；Docker 未起时运行线程会串行卡住数秒
        SandboxMode mode = runtime.resolveForTool(target.modeKey);
        if (mode == SandboxMode.DIRECTORY) {
            return directoryCall(target, dirCall);
        }
        requireContainerReady();
        try {
            T value = containerCall.apply(container);
            markMode(target, SandboxMode.CONTAINER);
            return value;
        } catch (SandboxUnavailableException ex) {
            if (!properties.autoMode()) {
                // 强制容器：失败就是失败，不允许把文件写到宿主其它路径；
                // 标记后下一次调用仍可重新探活
                runtime.onContainerFailure(ex.getMessage());
                throw new WorkspaceAccessException("沙箱不可用：" + WorkspaceErrorTexts.scrub(ex.getMessage()));
            }
            // 自动模式：可见降级，并让本次调用走目录后端；工作区仍是同一份会话目录。
            // directoryCall 会把本会话固定为目录，之后不再探活、不翻回容器。
            runtime.degradeToDirectory(ex.getMessage());
            log.warn("[Agent][sandbox] operation={} session={} fallback=directory cause={}",
                    operation, target.sessionKey, brief(ex.getMessage()));
            if (dirCall == null) {
                markMode(target, SandboxMode.DIRECTORY);
                throw new WorkspaceAccessException("沙箱不可用：" + ex.getMessage());
            }
            return directoryCall(target, dirCall);
        }
    }

    private <T> T directoryCall(Target target, BackendCall<T> dirCall) {
        if (dirCall == null) {
            throw new WorkspaceAccessException("当前操作不支持目录隔离。");
        }
        T value = dirCall.apply(directory);
        markMode(target, SandboxMode.DIRECTORY);
        return value;
    }

    /**
     * 同时落下会话级与作用域级模式。
     *
     * <p>会话级键用于后续所有线路的探测缓存（一次探测，全线路共享）；
     * 作用域级键保留给 {@code WorkspaceCommandTool#sessionModeOf} 等既有读取方，
     * 避免它们读到 null 后又触发一次探测。
     *
     * @param target 已解析目标
     * @param mode   本次实际使用的后端
     */
    private void markMode(Target target, SandboxMode mode) {
        runtime.markSession(target.modeKey, mode);
        runtime.markSession(target.sessionKey, mode);
    }

    /**
     * 强制容器探测失败 / 自动模式已降级但门面仍看到容器模式时的统一拒绝。
     */
    private void requireContainerReady() {
        if (container == null) {
            throw new WorkspaceAccessException("沙箱不可用：容器后端未装配。");
        }
        if (runtime.containerProbeFailed() && properties.forceContainer()) {
            throw new WorkspaceAccessException(
                    "沙箱不可用：当前为强制容器模式，但本机 Docker 未就绪。请启动 Docker 或改为自动/目录模式。");
        }
    }

    /**
     * 校验并解析出「会话键 + 宿主根 + 宿主目标 + 相对路径」。
     *
     * @param rawSessionId 原始 sessionId
     * @param fileName     相对文件名；空串按非法参数拒绝，避免把目录本身当文件读写
     * @param applyAliases 是否按「已各自更名」证据改写落点；只对工具读写生效，平台内部解析不动
     * @return 已校验目标
     */
    private Target fileTarget(String rawSessionId, String fileName, boolean applyAliases) {
        if (!sandbox.available()) {
            throw new WorkspaceAccessException("工作区尚未配置可用目录，无法读写文件。");
        }
        if (fileName == null || fileName.isBlank()) {
            throw new WorkspaceAccessException("文件名不能为空。");
        }
        String key = sandbox.sessionKey(rawSessionId);
        String modeKey = sandbox.baseSessionKey(rawSessionId);
        Path root = sandbox.sessionRoot(rawSessionId);
        Path sessionRoot = sandbox.longTermSessionRoot(rawSessionId);
        Path host = sandbox.resolveInside(root, fileName);
        sandbox.rejectExecutable(host.getFileName().toString());
        String relative = WorkspaceSandbox.relativeOf(root, host);
        if (applyAliases) {
            // 写手仍写旧短名时改落到他那份正式文件：工具看到的路径、实际写入、后续上交同一口径
            String actual = aliasOf(rawSessionId, modeKey, relative);
            if (actual != null && !actual.equals(relative)) {
                host = sandbox.resolveInside(root, actual);
                sandbox.rejectExecutable(host.getFileName().toString());
                relative = WorkspaceSandbox.relativeOf(root, host);
            }
        }
        return new Target(key, modeKey, root, sessionRoot, host, relative, !root.equals(sessionRoot));
    }

    /**
     * 按写手成员键查旧短名的实际落点。
     *
     * <p>成员键从作用域编码里取，模型不可见、不可改；本层没有成员键时沿父链向上找
     * （内层运行沿用所属线路的成员）。对不上成员、或没有更名证据时返回 {@code null}，
     * 调用方沿用原路径，交给新文件 / 冲突的既有规则。
     *
     * @param rawSessionId 原始 sessionId
     * @param sessionKey   去掉作用域摘要的会话键，与清单同一口径
     * @param relative     原相对会话根路径
     * @return 改写后的相对路径；不需要改写时 null
     */
    private String aliasOf(String rawSessionId, String sessionKey, String relative) {
        WorkspaceScopeCodec.Decoded decoded = WorkspaceScopeCodec.decode(rawSessionId);
        if (decoded.chain().isEmpty()) {
            return null;
        }
        WorkspaceScope scope = new WorkspaceScope(decoded.base(), sessionKey, decoded.chain());
        WorkspaceScope.Segment writer = scope.writerSegment().orElse(null);
        if (writer == null) {
            return null;
        }
        WorkspaceRenameAliases.Landing landing =
                renameAliases.landing(sessionKey, writer.runCode(), writer.memberKey(), relative);
        return landing == null ? null : landing.path();
    }

    /**
     * 只解析会话根，供列目录与执行这类没有单个文件路径的操作使用。
     *
     * @param rawSessionId 原始 sessionId
     * @return 已校验的会话目标（hostPath 为会话根）
     */
    private Target sessionTarget(String rawSessionId) {
        if (!sandbox.available()) {
            throw new WorkspaceAccessException("工作区尚未配置可用目录，无法读写文件。");
        }
        String key = sandbox.sessionKey(rawSessionId);
        Path root = sandbox.sessionRoot(rawSessionId);
        Path sessionRoot = sandbox.longTermSessionRoot(rawSessionId);
        return new Target(key, sandbox.baseSessionKey(rawSessionId), root, sessionRoot, root, "",
                !root.equals(sessionRoot));
    }

    private static String brief(String text) {
        if (text == null) {
            return "";
        }
        // 日志与异常摘要都不得带出主机绝对路径 / .run 实路径
        String safe = WorkspaceErrorTexts.scrub(text);
        String flat = safe.replace('\r', ' ').replace('\n', ' ').trim();
        return flat.length() <= 200 ? flat : flat.substring(0, 200) + "…";
    }

    /**
     * 已校验、已归一的工作区目标。
     *
     * @param sessionKey 归一化会话键（含作用域摘要，用于容器槽位与日志）
     * @param modeKey    会话级沙箱键（不含作用域摘要）；同一会话的并行线路共用一次探测结果
     * @param root       当前沙箱根
     * @param sessionRoot 会话长期根：旧文件双读与会话总容量的真源
     * @param hostPath   已通过越界校验的宿主路径
     * @param relative   相对当前沙箱根的 / 分隔路径
     * @param scoped     true 表示当前在运行 / 线路临时沙箱内，文件最终要上交
     */
    private record Target(String sessionKey, String modeKey, Path root, Path sessionRoot,
                          Path hostPath, String relative, boolean scoped) {
    }

    /**
     * 后端调用函数式接口，避免为每个操作复制一遍降级分支。
     *
     * @param <T> 返回类型
     */
    @FunctionalInterface
    private interface BackendCall<T> {
        T apply(WorkspaceSandboxBackend backend);
    }
}
