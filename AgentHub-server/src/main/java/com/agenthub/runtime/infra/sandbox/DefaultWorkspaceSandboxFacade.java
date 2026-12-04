package com.agenthub.runtime.infra.sandbox;

import com.agenthub.runtime.domain.service.WorkspaceAccessException;
import com.agenthub.runtime.domain.service.sandbox.SandboxMode;
import com.agenthub.runtime.domain.service.sandbox.SandboxRuntime;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceExecResult;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceFileEntry;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceSandboxFacade;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceWriteMode;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceWriteResult;
import com.agenthub.runtime.infra.agentscope.builtin.WorkspaceSandbox;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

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

    /**
     * @param sandbox    现有路径校验与宿主工作区根
     * @param directory  目录后端
     * @param container  容器后端；纯目录测试可为空
     * @param runtime    运行态（当前模式、降级、会话标记）
     * @param properties 模式配置
     */
    public DefaultWorkspaceSandboxFacade(WorkspaceSandbox sandbox, DirectorySandboxBackend directory,
                                         ContainerSandboxBackend container, SandboxRuntime runtime,
                                         SandboxProperties properties) {
        this.sandbox = sandbox;
        this.directory = directory;
        this.container = container;
        this.runtime = runtime;
        this.properties = properties;
    }

    /**
     * 纯目录门面工厂，供不启动 Spring、没有 Docker 的单元测试使用。
     *
     * @param sandbox 已配置好的路径校验器
     * @return 永远走目录后端的门面
     */
    public static WorkspaceSandboxFacade directoryOnly(WorkspaceSandbox sandbox) {
        SandboxProperties props = new SandboxProperties();
        props.setMode(SandboxProperties.MODE_DIRECTORY);
        return new DefaultWorkspaceSandboxFacade(sandbox, new DirectorySandboxBackend(), null,
                SandboxRuntime.directoryOnly(), props);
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

    @Override
    public WorkspaceWriteResult write(String rawSessionId, String fileName, byte[] content,
                                      WorkspaceWriteMode mode, long maxBytes) {
        Target target = target(rawSessionId, fileName);
        byte[] body = content == null ? new byte[0] : content;
        return call(target, "write",
                backend -> backend.write(target.sessionKey, target.root, target.relative, body, mode, maxBytes),
                backend -> backend.write(target.sessionKey, target.root, target.relative, body, mode, maxBytes));
    }

    @Override
    public byte[] read(String rawSessionId, String fileName, long maxBytes) {
        Target target = target(rawSessionId, fileName);
        return call(target, "read",
                backend -> backend.read(target.sessionKey, target.root, target.relative, maxBytes),
                backend -> backend.read(target.sessionKey, target.root, target.relative, maxBytes));
    }

    @Override
    public boolean exists(String rawSessionId, String fileName) {
        Target target = target(rawSessionId, fileName);
        return call(target, "exists",
                backend -> backend.exists(target.sessionKey, target.root, target.relative),
                backend -> backend.exists(target.sessionKey, target.root, target.relative));
    }

    @Override
    public List<WorkspaceFileEntry> list(String rawSessionId, int maxDepth, int maxEntries) {
        Target target = sessionTarget(rawSessionId);
        return call(target, "list",
                backend -> backend.list(target.sessionKey, target.root, maxDepth, maxEntries),
                backend -> backend.list(target.sessionKey, target.root, maxDepth, maxEntries));
    }

    @Override
    public WorkspaceExecResult exec(String rawSessionId, List<String> command, Duration timeout) {
        // 执行没有「根文件」可校验，只解析会话，确认工作区可用
        Target target = sessionTarget(rawSessionId);
        if (command == null || command.isEmpty()) {
            throw new WorkspaceAccessException("执行命令不能为空。");
        }
        // 参数校验完成后才解析后端；未落定会话在这里触发一次懒启动探活
        SandboxMode mode = runtime.resolveForTool(target.sessionKey);
        if (mode == SandboxMode.DIRECTORY) {
            throw new WorkspaceAccessException("当前为目录隔离，不能在沙箱内执行命令。需要执行请启用容器隔离。");
        }
        requireContainerReady();
        try {
            WorkspaceExecResult result = container.exec(target.sessionKey, target.root, command, timeout);
            runtime.markSession(target.sessionKey, SandboxMode.CONTAINER);
            return result;
        } catch (SandboxUnavailableException ex) {
            if (!properties.autoMode()) {
                // 强制容器：本次可见失败，标记后下一次调用仍可重新探活
                runtime.onContainerFailure(ex.getMessage());
                throw new WorkspaceAccessException("沙箱不可用：" + ex.getMessage());
            }
            // 自动模式运行中失效：可见降级，但执行本身没有目录版兜底，必须明确失败。
            // 本会话固定为目录，后续调用不再探活、不翻回容器。
            runtime.degradeToDirectory(ex.getMessage());
            runtime.markSession(target.sessionKey, SandboxMode.DIRECTORY);
            throw new WorkspaceAccessException("沙箱已降为目录隔离，本次命令无法执行。请重启 Docker 后重试。");
        }
    }

    @Override
    public Path resolveHostPath(String rawSessionId, String fileName) {
        return target(rawSessionId, fileName).hostPath;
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
        SandboxMode mode = runtime.resolveForTool(target.sessionKey);
        if (mode == SandboxMode.DIRECTORY) {
            return directoryCall(target, dirCall);
        }
        requireContainerReady();
        try {
            T value = containerCall.apply(container);
            runtime.markSession(target.sessionKey, SandboxMode.CONTAINER);
            return value;
        } catch (SandboxUnavailableException ex) {
            if (!properties.autoMode()) {
                // 强制容器：失败就是失败，不允许把文件写到宿主其它路径；
                // 标记后下一次调用仍可重新探活
                runtime.onContainerFailure(ex.getMessage());
                throw new WorkspaceAccessException("沙箱不可用：" + ex.getMessage());
            }
            // 自动模式：可见降级，并让本次调用走目录后端；工作区仍是同一份会话目录。
            // directoryCall 会把本会话固定为目录，之后不再探活、不翻回容器。
            runtime.degradeToDirectory(ex.getMessage());
            log.warn("[Agent][sandbox] operation={} session={} fallback=directory cause={}",
                    operation, target.sessionKey, brief(ex.getMessage()));
            if (dirCall == null) {
                runtime.markSession(target.sessionKey, SandboxMode.DIRECTORY);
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
        runtime.markSession(target.sessionKey, SandboxMode.DIRECTORY);
        return value;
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
     * @return 已校验目标
     */
    private Target target(String rawSessionId, String fileName) {
        if (!sandbox.available()) {
            throw new WorkspaceAccessException("工作区尚未配置可用目录，无法读写文件。");
        }
        if (fileName == null || fileName.isBlank()) {
            throw new WorkspaceAccessException("文件名不能为空。");
        }
        String key = sandbox.sessionKey(rawSessionId);
        Path root = sandbox.sessionRoot(rawSessionId);
        Path host = sandbox.resolveInside(root, fileName);
        sandbox.rejectExecutable(host.getFileName().toString());
        return new Target(key, root, host, WorkspaceSandbox.relativeOf(root, host));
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
        return new Target(key, root, root, "");
    }

    private static String brief(String text) {
        if (text == null) {
            return "";
        }
        String flat = text.replace('\r', ' ').replace('\n', ' ').trim();
        return flat.length() <= 200 ? flat : flat.substring(0, 200) + "…";
    }

    /**
     * 已校验、已归一的工作区目标。
     *
     * @param sessionKey 归一化会话键
     * @param root       宿主会话工作区根
     * @param hostPath   已通过越界校验的宿主路径
     * @param relative   相对会话根的 / 分隔路径
     */
    private record Target(String sessionKey, Path root, Path hostPath, String relative) {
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
