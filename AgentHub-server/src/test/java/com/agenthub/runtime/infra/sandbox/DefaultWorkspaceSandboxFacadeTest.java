package com.agenthub.runtime.infra.sandbox;

import com.agenthub.runtime.domain.service.sandbox.WorkspaceAccessException;
import com.agenthub.runtime.domain.service.sandbox.SandboxMode;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceExecResult;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceFileEntry;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceSandboxFacade;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceWriteMode;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceWriteResult;
import com.agenthub.runtime.infra.agentscope.builtin.WorkspaceSandbox;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 沙箱门面：模式选择、降级可见性、路径校验与两种后端。所属域：runtime 的 infra 单测。
 *
 * <p>默认不依赖本机 Docker：容器后端由 {@link FakeDockerEngine} 模拟，
 * 目录后端直接读写临时目录。验收口径：
 * <ol>
 *   <li>auto 且 Docker 不可用 → 目录隔离可用，运行上能读到 DIRECTORY 标记；</li>
 *   <li>强制容器且 Docker 不可用 → 读写与执行都明确失败，不落宿主别的路径；</li>
 *   <li>容器可用时读写经代理落到同一份宿主工作区；</li>
 *   <li>auto 运行中容器掉线 → 降为目录且文件工具仍可用；强制容器 → 本次调用失败；</li>
 *   <li>路径穿越、可执行后缀在门面统一拦截，两种后端一致。</li>
 * </ol>
 */
class DefaultWorkspaceSandboxFacadeTest {

    @TempDir
    Path tempDir;

    @Test
    void autoModeWithoutDockerKeepsFileToolsWorkingInDirectoryMode() {
        Fixture fixture = fixture("auto", false);

        byte[] body = "hello".getBytes(StandardCharsets.UTF_8);
        WorkspaceWriteResult result = fixture.facade.write("trial-42", "notes/a.md", body,
                WorkspaceWriteMode.OVERWRITE, 1024);

        assertEquals("notes/a.md", result.relativePath());
        assertTrue(Files.isRegularFile(fixture.sessionRoot.resolve("notes/a.md")));
        assertEquals("hello", new String(fixture.facade.read("trial-42", "notes/a.md", 1024),
                StandardCharsets.UTF_8));
        // 运行上可见：有效模式与会话模式都是目录隔离
        assertEquals(SandboxMode.DIRECTORY, fixture.facade.activeMode());
        assertEquals(SandboxMode.DIRECTORY, fixture.facade.modeOf("trial-42"));
        assertTrue(fixture.facade.available());
        // 没有 Docker 时绝不尝试起容器
        assertEquals(0, fixture.engine.startCount());
    }

    @Test
    void forceContainerWithoutDockerRejectsWriteAndExec() {
        Fixture fixture = fixture("container", false);

        assertThrows(WorkspaceAccessException.class, () -> fixture.facade.write(
                "trial-42", "notes/a.md", "hello".getBytes(StandardCharsets.UTF_8),
                WorkspaceWriteMode.OVERWRITE, 1024));
        assertThrows(WorkspaceAccessException.class, () -> fixture.facade.exec(
                "trial-42", List.of("echo", "hi"), Duration.ofSeconds(2)));

        // 不会悄悄写到宿主盘，也不会尝试创建容器
        assertFalse(Files.exists(fixture.sessionRoot.resolve("notes/a.md")));
        assertEquals(0, fixture.engine.startCount());
        assertEquals(SandboxMode.CONTAINER, fixture.facade.activeMode());
    }

    @Test
    void forceDirectoryNeverTouchesDocker() {
        FakeDockerEngine engine = new FakeDockerEngine() {
            @Override
            public boolean probe(Duration timeout) {
                throw new AssertionError("强制目录模式不应探测 Docker");
            }

            @Override
            public String startContainer(List<String> runArgs, Duration timeout) {
                throw new AssertionError("强制目录模式不应创建容器");
            }
        };
        Fixture fixture = fixture("directory", engine);

        fixture.facade.write("trial-42", "a.txt", "x".getBytes(StandardCharsets.UTF_8),
                WorkspaceWriteMode.OVERWRITE, 1024);

        assertTrue(Files.isRegularFile(fixture.sessionRoot.resolve("a.txt")));
        assertEquals(SandboxMode.DIRECTORY, fixture.facade.modeOf("trial-42"));
    }

    @Test
    void containerModeWritesThroughSandboxWithLockedDownRunArgs() {
        Fixture fixture = fixture("auto", true);

        fixture.facade.write("trial-42", "a.txt", "first".getBytes(StandardCharsets.UTF_8),
                WorkspaceWriteMode.OVERWRITE, 1024);
        fixture.facade.write("trial-42", "a.txt", "-second".getBytes(StandardCharsets.UTF_8),
                WorkspaceWriteMode.APPEND, 1024);
        byte[] read = fixture.facade.read("trial-42", "a.txt", 1024);

        assertEquals("first-second", new String(read, StandardCharsets.UTF_8));
        assertTrue(Files.isRegularFile(fixture.sessionRoot.resolve("a.txt")));
        assertEquals(SandboxMode.CONTAINER, fixture.facade.modeOf("trial-42"));
        // 同会话两次写入复用同一台容器
        assertEquals(1, fixture.engine.startCount());

        // 创建参数必须满足平台沙箱约束
        assertTrue(fixture.engine.anyStartArgContains("--read-only"));
        assertEquals("none", fixture.engine.startArgValue("--network"));
        assertEquals("ALL", fixture.engine.startArgValue("--cap-drop"));
        assertEquals("no-new-privileges", fixture.engine.startArgValue("--security-opt"));
        assertEquals("512m", fixture.engine.startArgValue("--memory"));
        assertFalse(fixture.engine.anyStartArgContains("docker.sock"));
        // 只挂当前会话工作区
        assertTrue(fixture.engine.startArgs().get(0).stream()
                .anyMatch(arg -> arg.contains(fixture.sessionRoot.toAbsolutePath().toString())));
    }

    @Test
    void autoModeFallsBackWhenContainerDiesMidRun() {
        Fixture fixture = fixture("auto", true);
        fixture.facade.write("trial-42", "before.txt", "1".getBytes(StandardCharsets.UTF_8),
                WorkspaceWriteMode.OVERWRITE, 1024);
        assertEquals(SandboxMode.CONTAINER, fixture.facade.activeMode());
        String container = fixture.engine.containerOf("trial-42");
        assertTrue(container != null);

        // 运行中 Docker 掉线：本次调用降级到目录，文件仍然写进同一份会话工作区
        fixture.engine.execFails = true;
        fixture.facade.write("trial-42", "after.txt", "2".getBytes(StandardCharsets.UTF_8),
                WorkspaceWriteMode.OVERWRITE, 1024);

        assertEquals(SandboxMode.DIRECTORY, fixture.facade.activeMode());
        assertEquals(SandboxMode.DIRECTORY, fixture.facade.modeOf("trial-42"));
        assertTrue(Files.isRegularFile(fixture.sessionRoot.resolve("after.txt")));
        assertTrue(fixture.engine.removedNames().contains(container));

        // 已降级：后续文件调用不再打 Docker
        int errors = fixture.engine.execErrorCount();
        fixture.facade.write("trial-42", "later.txt", "3".getBytes(StandardCharsets.UTF_8),
                WorkspaceWriteMode.OVERWRITE, 1024);
        assertEquals(errors, fixture.engine.execErrorCount());
        assertEquals(1, fixture.engine.startCount());
    }

    @Test
    void forceContainerFailsInsteadOfSilentlyWritingToHost() {
        Fixture fixture = fixture("container", true);
        fixture.facade.write("trial-42", "a.txt", "1".getBytes(StandardCharsets.UTF_8),
                WorkspaceWriteMode.OVERWRITE, 1024);

        // 运行中 Docker 掉线：强制容器必须让本次调用失败，且不改写宿主路径
        fixture.engine.execFails = true;
        assertThrows(WorkspaceAccessException.class, () -> fixture.facade.write(
                "trial-42", "b.txt", "2".getBytes(StandardCharsets.UTF_8),
                WorkspaceWriteMode.OVERWRITE, 1024));

        assertEquals(SandboxMode.CONTAINER, fixture.facade.activeMode());
        assertFalse(Files.exists(fixture.sessionRoot.resolve("b.txt")));
    }

    @Test
    void execInContainerReturnsOutputAndDirectoryModeRejectsIt() {
        Fixture container = fixture("auto", true);
        container.engine.execStdout = "done";
        WorkspaceExecResult result = container.facade.exec(
                "trial-42", List.of("echo", "hi"), Duration.ofSeconds(5));
        assertEquals(0, result.exitCode());
        assertEquals("done", result.stdoutText());
        assertFalse(result.timedOut());

        Fixture directory = fixture("directory", true);
        assertThrows(WorkspaceAccessException.class, () -> directory.facade.exec(
                "trial-42", List.of("echo", "hi"), Duration.ofSeconds(5)));
    }

    @Test
    void pathTraversalAndAbsolutePathsAreRejected() {
        Fixture fixture = fixture("directory", false);
        List<String> illegal = List.of(
                "../escape.md",
                "a/../../escape.md",
                "/etc/passwd",
                "C:/Windows/win.ini",
                "C:\\Windows\\win.ini",
                "a\\..\\..\\escape.md",
                "notes/../../../escape.md");
        for (String name : illegal) {
            assertThrows(WorkspaceAccessException.class, () -> fixture.facade.write(
                    "trial-42", name, "x".getBytes(StandardCharsets.UTF_8),
                    WorkspaceWriteMode.OVERWRITE, 1024), name);
        }
        assertFalse(Files.exists(tempDir.resolve("escape.md")));
    }

    @Test
    void executableSuffixesAreRejectedInBothBackends() {
        Fixture directory = fixture("directory", false);
        for (String name : List.of("run.sh", "RUN.BAT", "tool.ps1", "payload.exe", "a.cmd.")) {
            assertThrows(WorkspaceAccessException.class, () -> directory.facade.write(
                    "trial-42", name, "echo".getBytes(StandardCharsets.UTF_8),
                    WorkspaceWriteMode.OVERWRITE, 1024), name);
        }
        assertTrue(directory.engine.startCount() == 0);

        Fixture container = fixture("auto", true);
        assertThrows(WorkspaceAccessException.class, () -> container.facade.write(
                "trial-42", "run.sh", "echo".getBytes(StandardCharsets.UTF_8),
                WorkspaceWriteMode.OVERWRITE, 1024));
        // 校验在门面完成：被拒绝的写不会去打 Docker
        assertEquals(0, container.engine.startCount());
    }

    @Test
    void listAndExistsReflectWorkspace() {
        Fixture fixture = fixture("auto", true);
        fixture.facade.write("trial-42", "a.txt", "1".getBytes(StandardCharsets.UTF_8),
                WorkspaceWriteMode.OVERWRITE, 1024);
        fixture.facade.write("trial-42", "sub/b.txt", "22".getBytes(StandardCharsets.UTF_8),
                WorkspaceWriteMode.OVERWRITE, 1024);

        assertTrue(fixture.facade.exists("trial-42", "a.txt"));
        assertFalse(fixture.facade.exists("trial-42", "missing.txt"));
        List<WorkspaceFileEntry> entries = fixture.facade.list("trial-42", 3, 10);
        assertEquals(List.of("a.txt", "sub/b.txt"),
                entries.stream().map(WorkspaceFileEntry::relativePath).sorted().toList());
        // 复用同一台容器，不因 list/exists 再起一台
        assertEquals(1, fixture.engine.startCount());
    }

    @Test
    void resolveHostPathStaysInsideSessionWorkspace() {
        Fixture fixture = fixture("directory", false);
        Path path = fixture.facade.resolveHostPath("trial-42", "/workspace/a/b.md");
        assertEquals(fixture.sessionRoot.resolve("a/b.md").toAbsolutePath().normalize(), path);
    }

    private Fixture fixture(String mode, boolean dockerReady) {
        FakeDockerEngine engine = new FakeDockerEngine();
        engine.probeAvailable = dockerReady;
        return fixture(mode, engine);
    }

    private Fixture fixture(String mode, FakeDockerEngine engine) {
        SandboxProperties properties = new SandboxProperties();
        properties.setMode(mode);
        properties.setStartupTimeout(Duration.ofSeconds(2));
        WorkspaceSandbox sandbox = new WorkspaceSandbox(tempDir.toString());
        SandboxRuntimeState runtime = new SandboxRuntimeState(properties, engine);
        runtime.initialize();
        SandboxContainers containers = new SandboxContainers(engine, properties, runtime,
                System::currentTimeMillis, false);
        ContainerSandboxBackend container = new ContainerSandboxBackend(containers, new ObjectMapper());
        WorkspaceSandboxFacade facade = new DefaultWorkspaceSandboxFacade(
                sandbox, new DirectorySandboxBackend(), container, runtime, properties);
        return new Fixture(engine, facade, sandbox.sessionRoot("trial-42"));
    }

    /**
     * 一组门面 + 假引擎 + 会话工作区根，避免每个用例重复装配。
     */
    private record Fixture(FakeDockerEngine engine, WorkspaceSandboxFacade facade, Path sessionRoot) {
    }
}
