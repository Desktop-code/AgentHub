package com.agenthub.runtime.infra.sandbox;

import com.agenthub.runtime.domain.service.sandbox.SandboxMode;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 启动时后端选择与降级可见性。所属域：runtime 的 infra 单测。
 *
 * <p>验收口径：
 * <ol>
 *   <li>auto 且 Docker 可用 → CONTAINER；不可用 → DIRECTORY + probeFailed；</li>
 *   <li>container 且 Docker 不可用 → 仍是 CONTAINER + probeFailed，调用方据此拒绝；</li>
 *   <li>directory 不探测 Docker，直接目录；</li>
 *   <li>运行中降级只打一次标记，强制容器模式拒绝降级。</li>
 * </ol>
 */
class SandboxRuntimeStateTest {

    @Test
    void autoModeUsesContainerWhenDockerReady() {
        FakeDockerEngine engine = new FakeDockerEngine();
        SandboxProperties properties = properties("auto");

        SandboxRuntimeState state = new SandboxRuntimeState(properties, engine);
        state.initialize();

        assertEquals(SandboxMode.CONTAINER, state.effectiveMode());
        assertFalse(state.containerProbeFailed());
    }

    @Test
    void autoModeDegradesToDirectoryWhenDockerMissing() {
        FakeDockerEngine engine = new FakeDockerEngine();
        engine.probeAvailable = false;
        SandboxProperties properties = properties("auto");

        SandboxRuntimeState state = new SandboxRuntimeState(properties, engine);
        state.initialize();

        assertEquals(SandboxMode.DIRECTORY, state.effectiveMode());
        assertTrue(state.containerProbeFailed());
        // 未用过的会话回落到当前有效模式，调试页据此显示「目录隔离」
        assertEquals(SandboxMode.DIRECTORY, state.modeOf("trial-1"));
    }

    @Test
    void forceContainerKeepsContainerAndMarksProbeFailure() {
        FakeDockerEngine engine = new FakeDockerEngine();
        engine.probeAvailable = false;
        SandboxProperties properties = properties("container");

        SandboxRuntimeState state = new SandboxRuntimeState(properties, engine);
        state.initialize();

        assertEquals(SandboxMode.CONTAINER, state.effectiveMode());
        assertTrue(state.containerProbeFailed());
    }

    @Test
    void forceDirectorySkipsDockerProbe() {
        FakeDockerEngine engine = new FakeDockerEngine() {
            @Override
            public boolean probe(java.time.Duration timeout) {
                throw new AssertionError("强制目录模式不应探测 Docker");
            }
        };
        SandboxProperties properties = properties("directory");

        SandboxRuntimeState state = new SandboxRuntimeState(properties, engine);
        state.initialize();

        assertEquals(SandboxMode.DIRECTORY, state.effectiveMode());
        assertFalse(state.containerProbeFailed());
    }

    @Test
    void unknownModeFallsBackToAuto() {
        FakeDockerEngine engine = new FakeDockerEngine();
        engine.probeAvailable = false;
        SandboxProperties properties = properties("nonsense");

        SandboxRuntimeState state = new SandboxRuntimeState(properties, engine);
        state.initialize();

        assertEquals(SandboxMode.DIRECTORY, state.effectiveMode());
    }

    @Test
    void degradeToDirectoryIsVisibleAndOneShot() {
        FakeDockerEngine engine = new FakeDockerEngine();
        SandboxProperties properties = properties("auto");
        SandboxRuntimeState state = new SandboxRuntimeState(properties, engine);
        state.initialize();
        assertEquals(SandboxMode.CONTAINER, state.effectiveMode());

        state.degradeToDirectory("docker 掉线");
        assertEquals(SandboxMode.DIRECTORY, state.effectiveMode());
        assertTrue(state.containerProbeFailed());
    }

    @Test
    void forceContainerRefusesRuntimeDegrade() {
        SandboxProperties properties = properties("container");
        FakeDockerEngine engine = new FakeDockerEngine();
        SandboxRuntimeState state = new SandboxRuntimeState(properties, engine);
        state.initialize();
        assertEquals(SandboxMode.CONTAINER, state.effectiveMode());

        state.degradeToDirectory("docker 掉线");

        // 强制容器：不允许把有效模式改成目录，工具调用必须继续失败
        assertEquals(SandboxMode.CONTAINER, state.effectiveMode());
    }

    @Test
    void markSessionKeepsPerSessionMode() {
        SandboxProperties properties = properties("auto");
        SandboxRuntimeState state = new SandboxRuntimeState(properties, new FakeDockerEngine());
        state.initialize();

        state.markSession("trial-2", SandboxMode.CONTAINER);

        assertEquals(SandboxMode.CONTAINER, state.modeOf("trial-2"));
        assertEquals(SandboxMode.CONTAINER, state.modeOf("trial-3"));
    }

    private static SandboxProperties properties(String mode) {
        SandboxProperties properties = new SandboxProperties();
        properties.setMode(mode);
        return properties;
    }
}
