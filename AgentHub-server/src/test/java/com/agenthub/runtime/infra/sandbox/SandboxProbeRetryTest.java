package com.agenthub.runtime.infra.sandbox;

import com.agenthub.runtime.domain.service.sandbox.WorkspaceAccessException;
import com.agenthub.runtime.domain.service.sandbox.SandboxMode;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceSandboxFacade;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceWriteMode;
import com.agenthub.runtime.infra.agentscope.builtin.WorkspaceSandbox;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 沙箱探活重试：启动失败不锁死进程、懒启动再探、会话固定目录不翻。所属域：runtime 的 infra 单测。
 *
 * <p>默认不依赖本机 Docker：{@link FakeDockerEngine} 模拟探测结果与容器后端。验收口径：
 * <ol>
 *   <li>启动时 Docker 不可用、随后恢复：新会话得到容器，已降级旧会话仍是目录；</li>
 *   <li>只聊天不触发工具：除启动探测外不再探活，也不起容器；</li>
 *   <li>短暂失败最多重试 3 次（含首次），明确失败不重试；</li>
 *   <li>3 次用尽后自动模式本会话固定目录，强制容器保持可见拒绝且下一次调用可再探；</li>
 *   <li>强制目录永远不被探活升级；非法输入不触发外部探测。</li>
 * </ol>
 */
class SandboxProbeRetryTest {

    @TempDir
    Path tempDir;

    /**
     * 启动失败后 Docker 恢复：新会话走容器，旧的已降级会话保持目录且不再探活。
     */
    @Test
    void startupFailureThenRecoveryGivesNewSessionContainerButOldSessionStaysDirectory() {
        Fixture fixture = fixture("auto", false);
        fixture.facade.write("trial-old", "old.txt", text("old"),
                WorkspaceWriteMode.OVERWRITE, 1024);
        assertEquals(SandboxMode.DIRECTORY, fixture.facade.modeOf("trial-old"));

        // Docker 就绪后不重启后端，新会话懒启动时重新探活
        fixture.engine.probeAvailable = true;
        fixture.facade.write("trial-new", "new.txt", text("new"),
                WorkspaceWriteMode.OVERWRITE, 1024);

        assertEquals(SandboxMode.CONTAINER, fixture.facade.modeOf("trial-new"));
        assertEquals(SandboxMode.CONTAINER, fixture.facade.activeMode());
        assertEquals(1, fixture.engine.startCount());
        assertTrue(Files.isRegularFile(fixture.sandbox.sessionRoot("trial-new").resolve("new.txt")));

        // 旧会话仍固定目录：再写不再探活、不再起容器
        int probes = fixture.engine.probeCount();
        fixture.facade.write("trial-old", "old-again.txt", text("again"),
                WorkspaceWriteMode.OVERWRITE, 1024);
        assertEquals(SandboxMode.DIRECTORY, fixture.facade.modeOf("trial-old"));
        assertEquals(probes, fixture.engine.probeCount());
        assertEquals(1, fixture.engine.startCount());
        assertTrue(Files.isRegularFile(fixture.sandbox.sessionRoot("trial-old").resolve("old-again.txt")));
    }

    /**
     * 短暂失败在本次懒启动里重试，恢复成功后按容器走。
     */
    @Test
    void transientFailureThenSuccessUsesContainer() {
        Fixture fixture = fixture("auto", false);
        fixture.engine.probeFailureRetryable = true;
        fixture.engine.scriptProbes(false, true);

        fixture.facade.write("trial-42", "a.txt", text("a"), WorkspaceWriteMode.OVERWRITE, 1024);

        assertEquals(SandboxMode.CONTAINER, fixture.facade.modeOf("trial-42"));
        assertEquals(3, fixture.engine.probeCount(), "启动 1 次 + 懒启动 2 次");
        assertEquals(1, fixture.engine.startCount());
    }

    /**
     * 3 次短暂失败用尽：自动模式本会话固定目录且不再探活，文件仍可写。
     */
    @Test
    void exhaustedTransientFailuresFixAutoSessionToDirectory() {
        Fixture fixture = fixture("auto", false);
        fixture.engine.probeFailureRetryable = true;
        fixture.engine.scriptProbes(false, false, false);

        fixture.facade.write("trial-42", "a.txt", text("a"), WorkspaceWriteMode.OVERWRITE, 1024);

        assertEquals(SandboxMode.DIRECTORY, fixture.facade.modeOf("trial-42"));
        assertEquals(4, fixture.engine.probeCount(), "启动 1 次 + 懒启动 3 次");
        assertEquals(0, fixture.engine.startCount());
        assertTrue(Files.isRegularFile(fixture.sandbox.sessionRoot("trial-42").resolve("a.txt")));

        // 已固定目录：下一次调用不再探活，即使引擎随后恢复也不翻
        fixture.engine.probeAvailable = true;
        fixture.facade.write("trial-42", "b.txt", text("b"), WorkspaceWriteMode.OVERWRITE, 1024);
        assertEquals(4, fixture.engine.probeCount());
        assertEquals(0, fixture.engine.startCount());
        assertEquals(SandboxMode.DIRECTORY, fixture.facade.modeOf("trial-42"));
    }

    /**
     * 明确失败（未安装、权限不足等）不重试，直接按原规则降级。
     */
    @Test
    void explicitFailureIsNotRetried() {
        Fixture fixture = fixture("auto", false);
        fixture.engine.probeFailureRetryable = false;
        fixture.engine.scriptProbes(false, false, false);

        fixture.facade.write("trial-42", "a.txt", text("a"), WorkspaceWriteMode.OVERWRITE, 1024);

        assertEquals(SandboxMode.DIRECTORY, fixture.facade.modeOf("trial-42"));
        assertEquals(2, fixture.engine.probeCount(), "启动 1 次 + 懒启动 1 次");
    }

    /**
     * 强制容器先拒绝，下一次调用允许再探；恢复后走容器，绝不降成目录。
     */
    @Test
    void forceContainerReprobesNextCallAndRecovers() {
        Fixture fixture = fixture("container", false);
        assertThrows(WorkspaceAccessException.class, () -> fixture.facade.write(
                "trial-42", "a.txt", text("a"), WorkspaceWriteMode.OVERWRITE, 1024));

        assertEquals(SandboxMode.CONTAINER, fixture.facade.activeMode());
        assertEquals(0, fixture.engine.startCount());
        assertFalse(Files.exists(fixture.sandbox.sessionRoot("trial-42").resolve("a.txt")));

        // 同一会话下一次调用再探成功，按容器走
        fixture.engine.probeAvailable = true;
        fixture.facade.write("trial-42", "a.txt", text("a"), WorkspaceWriteMode.OVERWRITE, 1024);

        assertEquals(SandboxMode.CONTAINER, fixture.facade.modeOf("trial-42"));
        assertEquals(1, fixture.engine.startCount());
        assertTrue(Files.isRegularFile(fixture.sandbox.sessionRoot("trial-42").resolve("a.txt")));
    }

    /**
     * 强制容器 3 次短暂失败用尽：本次可见拒绝且不降目录；同一会话下一次调用允许再探。
     */
    @Test
    void forceContainerTransientExhaustionKeepsRejectingAndReprobesNextCall() {
        Fixture fixture = fixture("container", false);
        fixture.engine.probeFailureRetryable = true;
        fixture.engine.scriptProbes(false, false, false);

        assertThrows(WorkspaceAccessException.class, () -> fixture.facade.write(
                "trial-42", "a.txt", text("a"), WorkspaceWriteMode.OVERWRITE, 1024));

        // 启动 1 次 + 本次懒启动 3 次；失败不把会话固定成目录，也不写宿主文件
        assertEquals(4, fixture.engine.probeCount());
        assertEquals(SandboxMode.CONTAINER, fixture.facade.activeMode());
        assertNull(fixture.facade.sessionModeOf("trial-42"));
        assertFalse(Files.exists(fixture.sandbox.sessionRoot("trial-42").resolve("a.txt")));
        assertEquals(0, fixture.engine.startCount());

        // 同一会话下一次调用重新探活，成功即走容器
        fixture.engine.probeAvailable = true;
        fixture.facade.write("trial-42", "a.txt", text("a"), WorkspaceWriteMode.OVERWRITE, 1024);
        assertEquals(5, fixture.engine.probeCount());
        assertEquals(SandboxMode.CONTAINER, fixture.facade.sessionModeOf("trial-42"));
        assertEquals(1, fixture.engine.startCount());
        assertTrue(Files.isRegularFile(fixture.sandbox.sessionRoot("trial-42").resolve("a.txt")));
    }

    /**
     * 强制目录即使 Docker 已就绪也不探活、不升级。
     */
    @Test
    void forceDirectoryNeverUpgrades() {
        FakeDockerEngine engine = new FakeDockerEngine() {
            @Override
            public boolean probe(Duration timeout) {
                throw new AssertionError("强制目录模式不应探测 Docker");
            }

            @Override
            public String startContainer(java.util.List<String> runArgs, Duration timeout) {
                throw new AssertionError("强制目录模式不应创建容器");
            }
        };
        Fixture fixture = fixture("directory", engine);

        fixture.facade.write("trial-42", "a.txt", text("a"), WorkspaceWriteMode.OVERWRITE, 1024);

        assertEquals(SandboxMode.DIRECTORY, fixture.facade.modeOf("trial-42"));
        assertEquals(0, fixture.engine.startCount());
    }

    /**
     * 非法文件名在门面校验阶段就被拒绝，不触发 Docker 探测。
     */
    @Test
    void invalidInputDoesNotProbeDocker() {
        Fixture fixture = fixture("auto", false);

        assertThrows(WorkspaceAccessException.class, () -> fixture.facade.write(
                "trial-42", "../escape.md", text("x"), WorkspaceWriteMode.OVERWRITE, 1024));

        assertEquals(1, fixture.engine.probeCount(), "只保留启动探测，非法输入不应再探");
        assertEquals(0, fixture.engine.startCount());
    }

    /**
     * 只聊天时只读查询不触发懒启动探活，也不起容器。
     */
    @Test
    void chatOnlySessionDoesNotProbeAgain() {
        Fixture fixture = fixture("auto", true);
        assertEquals(1, fixture.engine.probeCount());

        fixture.facade.modeOf("trial-chat");
        fixture.facade.sessionModeOf("trial-chat");

        assertEquals(1, fixture.engine.probeCount());
        assertEquals(0, fixture.engine.startCount());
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
        // 单测缩短探测重试间隔与单次超时；假引擎不真正等待
        properties.setProbeRetryInterval(Duration.ofMillis(1));
        properties.setLazyProbeTimeout(Duration.ofMillis(50));
        WorkspaceSandbox sandbox = new WorkspaceSandbox(tempDir.toString());
        SandboxRuntimeState runtime = new SandboxRuntimeState(properties, engine);
        runtime.initialize();
        SandboxContainers containers = new SandboxContainers(engine, properties, runtime,
                System::currentTimeMillis, false);
        ContainerSandboxBackend container = new ContainerSandboxBackend(containers, new ObjectMapper());
        WorkspaceSandboxFacade facade = new DefaultWorkspaceSandboxFacade(
                sandbox, new DirectorySandboxBackend(), container, runtime, properties);
        return new Fixture(engine, facade, sandbox);
    }

    private static byte[] text(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * 一组假引擎 + 门面 + 工作区，避免每个用例重复装配。
     */
    private record Fixture(FakeDockerEngine engine, WorkspaceSandboxFacade facade, WorkspaceSandbox sandbox) {
    }
}
