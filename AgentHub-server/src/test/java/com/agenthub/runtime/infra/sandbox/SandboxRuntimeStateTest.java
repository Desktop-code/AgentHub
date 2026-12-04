package com.agenthub.runtime.infra.sandbox;

import com.agenthub.runtime.domain.service.sandbox.SandboxMode;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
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

    /**
     * 启动探测失败不锁死进程：新会话懒启动时重新探活，旧目录会话保持目录。
     */
    @Test
    void autoNewSessionReProbesAfterStartupFailureAndOldSessionStaysDirectory() {
        FakeDockerEngine engine = new FakeDockerEngine();
        engine.probeAvailable = false;
        SandboxRuntimeState state = new SandboxRuntimeState(properties("auto"), engine);
        state.initialize();
        assertEquals(SandboxMode.DIRECTORY, state.effectiveMode());

        // 旧会话按目录开始：一次明确失败后固定为目录
        assertEquals(SandboxMode.DIRECTORY, state.resolveForTool("trial-old"));
        assertEquals(SandboxMode.DIRECTORY, state.sessionModeOf("trial-old"));

        // Docker 就绪后，新会话重新探活并拿到容器
        engine.probeAvailable = true;
        assertEquals(SandboxMode.CONTAINER, state.resolveForTool("trial-new"));
        assertEquals(SandboxMode.CONTAINER, state.sessionModeOf("trial-new"));
        assertEquals(SandboxMode.CONTAINER, state.effectiveMode());
        // 旧的已降级会话不被新会话成功探活改写
        assertEquals(SandboxMode.DIRECTORY, state.modeOf("trial-old"));
    }

    /**
     * 强制容器探活失败不写目录；下一次解析允许再探，成功后走容器。
     */
    @Test
    void forceContainerReProbesOnNextResolveAfterFailure() {
        FakeDockerEngine engine = new FakeDockerEngine();
        engine.probeAvailable = false;
        SandboxRuntimeState state = new SandboxRuntimeState(properties("container"), engine);
        state.initialize();

        assertEquals(SandboxMode.CONTAINER, state.resolveForTool("trial-1"));
        assertTrue(state.containerProbeFailed());
        assertNull(state.sessionModeOf("trial-1"), "强制容器失败不能把会话固定成目录");

        engine.probeAvailable = true;
        assertEquals(SandboxMode.CONTAINER, state.resolveForTool("trial-1"));
        assertFalse(state.containerProbeFailed());
        assertEquals(SandboxMode.CONTAINER, state.sessionModeOf("trial-1"));
    }

    /**
     * 强制目录不探活，也不允许升级成容器。
     */
    @Test
    void forceDirectoryResolveNeverProbes() {
        FakeDockerEngine engine = new FakeDockerEngine() {
            @Override
            public boolean probe(java.time.Duration timeout) {
                throw new AssertionError("强制目录模式不应探测 Docker");
            }
        };
        SandboxRuntimeState state = new SandboxRuntimeState(properties("directory"), engine);
        state.initialize();

        assertEquals(SandboxMode.DIRECTORY, state.resolveForTool("trial-1"));
        assertEquals(SandboxMode.DIRECTORY, state.sessionModeOf("trial-1"));
        assertEquals(0, engine.probeCount());
    }

    /**
     * 短暂失败最多 3 次（含首次），用尽后自动模式本会话固定目录。
     */
    @Test
    void lazyProbeRetriesTransientFailuresUpToThreeTimes() {
        FakeDockerEngine engine = new FakeDockerEngine();
        engine.probeAvailable = false;
        SandboxRuntimeState state = new SandboxRuntimeState(properties("auto"), engine);
        state.initialize();

        engine.probeFailureRetryable = true;
        engine.scriptProbes(false, false, false);
        assertEquals(SandboxMode.DIRECTORY, state.resolveForTool("trial-1"));
        // 启动 1 次 + 懒启动 3 次
        assertEquals(4, engine.probeCount());
        assertEquals(SandboxMode.DIRECTORY, state.sessionModeOf("trial-1"));
    }

    /**
     * 短暂失败后恢复：本次懒启动内重试成功即走容器。
     */
    @Test
    void lazyProbeRecoversAfterTransientFailures() {
        FakeDockerEngine engine = new FakeDockerEngine();
        engine.probeAvailable = false;
        SandboxRuntimeState state = new SandboxRuntimeState(properties("auto"), engine);
        state.initialize();

        engine.probeFailureRetryable = true;
        engine.scriptProbes(false, true);
        assertEquals(SandboxMode.CONTAINER, state.resolveForTool("trial-1"));
        assertEquals(3, engine.probeCount());
    }

    /**
     * 未安装、权限不足等明确失败不重试，直接按原规则处理。
     */
    @Test
    void lazyProbeDoesNotRetryExplicitFailure() {
        FakeDockerEngine engine = new FakeDockerEngine();
        engine.probeAvailable = false;
        SandboxRuntimeState state = new SandboxRuntimeState(properties("auto"), engine);
        state.initialize();

        engine.probeFailureRetryable = false;
        engine.scriptProbes(false, false, false);
        assertEquals(SandboxMode.DIRECTORY, state.resolveForTool("trial-1"));
        // 启动 1 次 + 懒启动 1 次；明确失败不再重试
        assertEquals(2, engine.probeCount());
    }

    /**
     * 只聊天不触发工具调用：除启动探测外不再探活，也不会解析出容器。
     */
    @Test
    void chatOnlySessionDoesNotProbeAgain() {
        FakeDockerEngine engine = new FakeDockerEngine();
        SandboxRuntimeState state = new SandboxRuntimeState(properties("auto"), engine);
        state.initialize();
        assertEquals(1, engine.probeCount());

        // 调试页 / 查询侧只读模式，不应触发懒启动探活
        state.modeOf("trial-chat");
        state.sessionModeOf("trial-chat");
        assertEquals(1, engine.probeCount());
    }

    private static SandboxProperties properties(String mode) {
        SandboxProperties properties = new SandboxProperties();
        properties.setMode(mode);
        // 单测缩短重试间隔与单次超时，避免用例变慢；假引擎不真正等待
        properties.setProbeRetryInterval(Duration.ofMillis(1));
        properties.setLazyProbeTimeout(Duration.ofMillis(50));
        return properties;
    }
}
