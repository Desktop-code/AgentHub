package com.agenthub.runtime.infra.sandbox;

import com.agenthub.runtime.domain.service.sandbox.WorkspaceSandboxFacade;
import com.agenthub.runtime.infra.agentscope.ToolResultOffloadStore;
import com.agenthub.runtime.infra.agentscope.builtin.WorkspaceFileTool;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 业务工具只能依赖沙箱门面的边界测试。所属域：runtime 的 infra 单测。
 *
 * <p>不启动 Spring、不连 Docker：直接看源码与构造器签名，证明文件工具与结果落盘
 * 没有把 docker 命令、容器池或引擎实现引进来（否则容器生命周期会被业务代码绕过）。
 */
class ToolSandboxBoundaryTest {

    /** 业务工具里出现即视为越界：这些类型只允许容器后端与容器池使用。 */
    private static final List<String> FORBIDDEN_TOKENS = List.of(
            "DockerEngine", "DockerCliEngine", "DockerCommandException", "SandboxContainers",
            "SandboxRuntimeState", "new ProcessBuilder", "docker.sock");

    @Test
    void workspaceAndOffloadToolsOnlyDependOnFacade() {
        List<Class<?>> tools = List.of(WorkspaceFileTool.class, ToolResultOffloadStore.class,
                com.agenthub.runtime.infra.agentscope.builtin.BrowserTool.class,
                com.agenthub.runtime.infra.agentscope.builtin.WorkspaceCommandTool.class);
        for (Class<?> type : tools) {
            List<String> parameterTypes = new ArrayList<>();
            for (Constructor<?> constructor : type.getDeclaredConstructors()) {
                for (Class<?> parameter : constructor.getParameterTypes()) {
                    parameterTypes.add(parameter.getName());
                }
            }
            assertTrue(parameterTypes.contains(WorkspaceSandboxFacade.class.getName()),
                    type.getSimpleName() + " 应依赖 WorkspaceSandboxFacade");
            for (String parameter : parameterTypes) {
                for (String forbidden : FORBIDDEN_TOKENS) {
                    assertFalse(parameter.contains(forbidden),
                            type.getSimpleName() + " 构造器不应依赖 " + forbidden);
                }
            }
        }
    }

    @Test
    void toolSourcesDoNotCallDockerDirectly() throws IOException {
        Path root = Path.of("src/main/java/com/agenthub/runtime/infra/agentscope");
        assertTrue(Files.isDirectory(root), "测试工作目录应是 AgentHub-server 模块根目录：" + root.toAbsolutePath());
        List<String> offenders = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path file : walk.filter(path -> path.toString().endsWith(".java")).toList()) {
                String source = Files.readString(file, StandardCharsets.UTF_8);
                for (String token : FORBIDDEN_TOKENS) {
                    if (source.contains(token)) {
                        offenders.add(root.relativize(file) + " → " + token);
                    }
                }
            }
        }
        assertTrue(offenders.isEmpty(), "业务工具不应直接调用 Docker：" + offenders);
    }

    @Test
    void legacySandboxConstructorStillBuildsDirectoryOnlyFacade() {
        // 兼容旧单测的构造器固定为目录后端，生产装配走门面注入
        WorkspaceFileTool tool = new WorkspaceFileTool(
                new com.agenthub.runtime.infra.agentscope.builtin.WorkspaceSandbox(
                        Path.of(System.getProperty("java.io.tmpdir"), "agenthub_boundary_test").toString()));
        assertEquals(com.agenthub.runtime.domain.service.sandbox.SandboxMode.DIRECTORY,
                tool.facade().activeMode());
    }
}
