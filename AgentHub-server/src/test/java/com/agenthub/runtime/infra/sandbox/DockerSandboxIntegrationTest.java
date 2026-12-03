package com.agenthub.runtime.infra.sandbox;

import com.agenthub.runtime.domain.service.sandbox.SandboxMode;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceExecResult;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceFileEntry;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceSandboxFacade;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceWriteMode;
import com.agenthub.runtime.infra.agentscope.builtin.WorkspaceSandbox;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真 Docker 下的容器沙箱集成测试。所属域：runtime 的 infra 测试。
 *
 * <p>本机没有 Docker 时整类跳过（{@link Assumptions#assumeTrue}），因此默认
 * {@code mvn test} 不依赖 Docker；有 Docker Desktop / Linux 引擎时会真正构建
 * 仓库内 {@code sandbox/} 镜像，验证：
 * <ol>
 *   <li>第一次文件调用才拉起一台带统一标签的会话容器；</li>
 *   <li>产物出现在宿主工作区；同一会话复用同一台容器；</li>
 *   <li>容器内执行命令的产物同样落到工作区；</li>
 *   <li>销毁容器后文件仍在，再次调用能挂回同一目录。</li>
 * </ol>
 */
class DockerSandboxIntegrationTest {

    private static final String SESSION = "trial-9001";
    private static final String IMAGE = "agenthub/sandbox:0.1.0";

    private static Path workspaceRoot;
    private static SandboxProperties properties;
    private static SandboxContainers containers;
    private static WorkspaceSandboxFacade facade;

    @BeforeAll
    static void prepare() throws IOException {
        Assumptions.assumeTrue(dockerAvailable(), "本机没有可用的 Docker，跳过容器沙箱集成测试");
        Assumptions.assumeTrue(ensureImage(), "无法准备沙箱镜像 " + IMAGE + "，跳过集成测试");

        workspaceRoot = Files.createTempDirectory("agenthub-sbx-it");
        properties = new SandboxProperties();
        properties.setMode(SandboxProperties.MODE_CONTAINER);
        properties.setStartupTimeout(Duration.ofSeconds(90));
        properties.setIdleTimeout(Duration.ofMinutes(20));

        DockerCliEngine engine = new DockerCliEngine();
        SandboxRuntimeState runtime = new SandboxRuntimeState(properties, engine);
        runtime.initialize();
        containers = new SandboxContainers(engine, properties, runtime);
        ContainerSandboxBackend container = new ContainerSandboxBackend(containers, new ObjectMapper());
        WorkspaceSandbox sandbox = new WorkspaceSandbox(workspaceRoot.toString());
        facade = new DefaultWorkspaceSandboxFacade(sandbox, new DirectorySandboxBackend(), container,
                runtime, properties);

        assertEquals(SandboxMode.CONTAINER, facade.activeMode(), "集成测试应走容器后端");
    }

    @AfterEach
    void tearDown() {
        // 只删本测试会话的容器，不按标签清理整台机器上的其它沙箱容器
        if (containers != null) {
            containers.destroy(SESSION);
        }
    }

    @AfterAll
    static void cleanup() throws IOException {
        if (workspaceRoot == null) {
            return;
        }
        try (Stream<Path> walk = Files.walk(workspaceRoot)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // 清理失败不影响测试结论
                }
            });
        }
    }

    @Test
    void firstUseStartsContainerAndFilesLandInHostWorkspace() throws IOException {
        Path sessionRoot = workspaceRoot.resolve(SESSION);
        // 与生产一致：会话工作区目录必须先存在再挂载；ensure 会明确拒绝不存在的挂载源
        Files.createDirectories(sessionRoot);

        String first = containers.ensure(SESSION, sessionRoot);
        assertNotNull(first);
        facade.write(SESSION, "notes/a.md", "hello".getBytes(StandardCharsets.UTF_8),
                WorkspaceWriteMode.OVERWRITE, 4096);

        assertTrue(Files.isRegularFile(sessionRoot.resolve("notes/a.md")));
        assertEquals("hello", new String(facade.read(SESSION, "notes/a.md", 4096), StandardCharsets.UTF_8));

        // 列出与读写走同一条代理协议：容器已就绪时必须在正常时限内返回并看到刚写的文件
        List<WorkspaceFileEntry> entries = facade.list(SESSION, 4, 200);
        assertTrue(entries.stream().anyMatch(entry -> "notes/a.md".equals(entry.relativePath())),
                "容器后端列出应包含刚写入的文件：" + entries);

        // 同一会话再写：复用同一台容器，不新建
        facade.write(SESSION, "b.md", "again".getBytes(StandardCharsets.UTF_8),
                WorkspaceWriteMode.OVERWRITE, 4096);
        assertEquals(first, containers.ensure(SESSION, sessionRoot));
    }

    @Test
    void execRunsInsideContainerAndArtifactsAppearOnHost() throws IOException {
        Path sessionRoot = workspaceRoot.resolve(SESSION);
        // 不依赖其它用例是否已建过目录：挂载源必须先存在
        Files.createDirectories(sessionRoot);
        containers.ensure(SESSION, sessionRoot);
        facade.write(SESSION, "seed.md", "seed".getBytes(StandardCharsets.UTF_8),
                WorkspaceWriteMode.OVERWRITE, 4096);

        WorkspaceExecResult result = facade.exec(SESSION,
                List.of("sh", "-c", "echo generated > exec.txt && cat seed.md"),
                Duration.ofSeconds(30));

        assertEquals(0, result.exitCode(), result.stderrText());
        assertTrue(result.stdoutText().contains("seed"), result.stdoutText());
        assertTrue(Files.isRegularFile(sessionRoot.resolve("exec.txt")));
    }

    @Test
    void destroyKeepsFilesAndNextUseMountsSameWorkspace() {
        Path sessionRoot = workspaceRoot.resolve(SESSION);
        facade.write(SESSION, "keep.md", "payload".getBytes(StandardCharsets.UTF_8),
                WorkspaceWriteMode.OVERWRITE, 4096);
        String first = containers.ensure(SESSION, sessionRoot);

        containers.destroy(SESSION);

        assertTrue(Files.isRegularFile(sessionRoot.resolve("keep.md")));
        String second = containers.ensure(SESSION, sessionRoot);
        assertNotNull(second);
        assertEquals(first, second, "容器名按会话固定，重建后仍能挂回同一目录");
        assertEquals("payload", new String(facade.read(SESSION, "keep.md", 4096), StandardCharsets.UTF_8));
    }

    private static boolean dockerAvailable() {
        return run(List.of("docker", "info", "--format", "{{.ServerVersion}}"), Duration.ofSeconds(20)).ok();
    }

    private static boolean ensureImage() {
        if (run(List.of("docker", "image", "inspect", IMAGE), Duration.ofSeconds(20)).ok()) {
            return true;
        }
        Path dockerContext = Path.of("..", "sandbox").toAbsolutePath().normalize();
        return run(List.of("docker", "build", "-t", IMAGE, dockerContext.toString()),
                Duration.ofMinutes(5)).ok();
    }

    private static CommandResult run(List<String> command, Duration timeout) {
        try {
            Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
            boolean finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (!finished) {
                process.destroyForcibly();
                return new CommandResult(false, "timeout");
            }
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            return new CommandResult(process.exitValue() == 0, output);
        } catch (IOException ex) {
            return new CommandResult(false, ex.getMessage());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new CommandResult(false, "interrupted");
        }
    }

    /**
     * 外部命令结果：只需成功与否与输出片段。
     */
    private record CommandResult(boolean ok, String output) {
    }
}
