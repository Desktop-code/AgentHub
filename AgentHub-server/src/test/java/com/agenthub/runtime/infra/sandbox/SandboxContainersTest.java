package com.agenthub.runtime.infra.sandbox;

import com.agenthub.runtime.domain.service.sandbox.SandboxMode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 会话沙箱容器池的生命周期。所属域：runtime 的 infra 单测。
 *
 * <p>默认不依赖 Docker：{@link FakeDockerEngine} 记录创建/删除并对账遗留容器。
 * 覆盖懒启动、复用、并发只起一台、不健康重建、会话结束销毁、空闲销毁与进程退出对账。
 */
class SandboxContainersTest {

    @TempDir
    Path tempDir;

    @Test
    void containerStartsOnlyOnFirstUse() {
        Harness harness = harness();
        assertEquals(0, harness.containers.slotCount());
        assertEquals(0, harness.engine.startCount());

        String name = harness.containers.ensure("trial-7", harness.workspace);

        assertNotNull(name);
        assertEquals(1, harness.engine.startCount());
        assertEquals(1, harness.containers.slotCount());
    }

    /**
     * 就绪判定必须能吃下代理的真实输出格式：Python json.dumps 默认带 ": " 空格。
     * 旧实现按紧凑 JSON 做子串比对，会让每次调用空转到启动时限，表现为工具 30 秒超时。
     */
    @Test
    void readinessAcceptsAgentJsonWithSpaces() {
        Harness harness = harness();
        long started = System.nanoTime();

        String name = harness.containers.ensure("trial-7", harness.workspace);

        long elapsedMillis = (System.nanoTime() - started) / 1_000_000;
        assertNotNull(name);
        assertEquals(1, harness.engine.startCount());
        // 启动时限是 5 秒；误判时这里会抛「未在时限内就绪」，正常应在亚秒级返回
        assertTrue(elapsedMillis < 3_000, "就绪判定不应等到启动时限，实测 " + elapsedMillis + "ms");
    }

    /**
     * 兼容紧凑 JSON：判定不依赖某一方的序列化风格，压掉空白即可。
     */
    @Test
    void readinessAcceptsCompactJson() {
        Harness harness = harness();
        harness.engine.pingStdout = "{\"ok\":true}";

        assertNotNull(harness.containers.ensure("trial-7", harness.workspace));
    }

    /**
     * 代理明确返回 ok=false（还在启动）时不能当成就绪，超过启动时限要报不可用并拆容器。
     */
    @Test
    void readinessRejectsNonOkResponse() {
        Harness harness = harness();
        harness.properties.setStartupTimeout(Duration.ofSeconds(1));
        harness.engine.pingStdout = "{\"ok\": false, \"error\": \"booting\"}";

        assertThrows(SandboxUnavailableException.class,
                () -> harness.containers.ensure("trial-7", harness.workspace));
        assertTrue(harness.engine.runningContainers().isEmpty(), "未就绪的容器应被回滚删除");
    }

    @Test
    void sameSessionReusesOneContainer() {
        Harness harness = harness();

        String first = harness.containers.ensure("trial-7", harness.workspace);
        String second = harness.containers.ensure("trial-7", harness.workspace);

        assertEquals(first, second);
        assertEquals(1, harness.engine.startCount());
        assertEquals(Set.of(first), harness.engine.runningContainers());
    }

    @Test
    void concurrentFirstCallsStartOnlyOneContainer() throws Exception {
        Harness harness = harness();
        harness.engine.startDelayMillis = 40;
        int threads = 8;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<String>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await(5, TimeUnit.SECONDS);
                    return harness.containers.ensure("trial-7", harness.workspace);
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();
            String expected = futures.get(0).get(10, TimeUnit.SECONDS);
            for (Future<String> future : futures) {
                assertEquals(expected, future.get(10, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, harness.engine.startCount());
    }

    @Test
    void unhealthyContainerIsReplacedOnNextUse() {
        Harness harness = harness();
        String first = harness.containers.ensure("trial-7", harness.workspace);
        harness.engine.crash(first);

        String second = harness.containers.ensure("trial-7", harness.workspace);

        // 容器名按会话固定；重建看启动次数与 running 状态
        assertEquals(first, second);
        assertEquals(2, harness.engine.startCount());
        assertTrue(harness.engine.runningContainers().contains(second));
    }

    @Test
    void sessionCloseDestroysContainerButKeepsFiles() throws IOException {
        Harness harness = harness();
        String name = harness.containers.ensure("trial-7", harness.workspace);
        Files.writeString(harness.workspace.resolve("keep.md"), "payload", StandardCharsets.UTF_8);

        // 引擎注入的原始 sessionId 带 agentId 与纳秒尾巴，仍要归一到同一会话
        harness.containers.onSessionClosed("trial-7-agent-3-123456789");

        assertFalse(harness.containers.hasContainer("trial-7"));
        assertTrue(harness.engine.removedNames().contains(name));
        assertTrue(harness.engine.runningContainers().isEmpty());
        assertTrue(Files.isRegularFile(harness.workspace.resolve("keep.md")));
    }

    @Test
    void idleSweepDestroysContainerButKeepsFiles() throws IOException {
        Harness harness = harness();
        harness.properties.setIdleTimeout(Duration.ofMinutes(1));
        String name = harness.containers.ensure("trial-7", harness.workspace);
        Files.writeString(harness.workspace.resolve("keep.md"), "payload", StandardCharsets.UTF_8);

        harness.clock.addAndGet(Duration.ofSeconds(30).toMillis());
        harness.containers.sweep();
        assertTrue(harness.containers.hasContainer("trial-7"), "未到空闲阈值不应删容器");

        harness.clock.addAndGet(Duration.ofSeconds(40).toMillis());
        harness.containers.sweep();

        assertFalse(harness.containers.hasContainer("trial-7"));
        assertTrue(harness.engine.removedNames().contains(name));
        assertTrue(Files.isRegularFile(harness.workspace.resolve("keep.md")));

        // 超时后再次使用：懒启动并挂回同一目录
        String again = harness.containers.ensure("trial-7", harness.workspace);
        assertNotNull(again);
        assertEquals(2, harness.engine.startCount());
    }

    @Test
    void idleSweepKeepsRecentlyUsedContainer() {
        Harness harness = harness();
        harness.properties.setIdleTimeout(Duration.ofMinutes(10));
        String name = harness.containers.ensure("trial-7", harness.workspace);

        harness.clock.addAndGet(Duration.ofMinutes(5).toMillis());
        harness.containers.sweep();

        assertTrue(harness.containers.hasContainer("trial-7"));
        assertTrue(harness.engine.runningContainers().contains(name));
    }

    @Test
    void reconcileRemovesOrphanContainersByLabel() {
        Harness harness = harness();
        harness.engine.legacyContainerIds = List.of("orphan-a", "orphan-b");

        harness.containers.reconcileOrphans();

        assertTrue(harness.engine.removedNames().containsAll(List.of("orphan-a", "orphan-b")));
    }

    @Test
    void shutdownRemovesKnownContainersAndOrphans() {
        Harness harness = harness();
        String name = harness.containers.ensure("trial-7", harness.workspace);
        harness.engine.legacyContainerIds = List.of("orphan-a");

        harness.containers.shutdown();

        assertTrue(harness.engine.removedNames().contains(name));
        assertTrue(harness.engine.removedNames().contains("orphan-a"));
        assertTrue(harness.engine.runningContainers().isEmpty());
    }

    @Test
    void missingWorkspaceIsExplicitlyUnavailable() {
        Harness harness = harness();
        Path missing = tempDir.resolve("not-created");

        assertThrows(SandboxUnavailableException.class,
                () -> harness.containers.ensure("trial-7", missing));
        assertEquals(0, harness.engine.startCount());
    }

    /**
     * 每个用例独立的容器池 + 假引擎 + 可控时钟。
     */
    private Harness harness() {
        FakeDockerEngine engine = new FakeDockerEngine();
        SandboxProperties properties = new SandboxProperties();
        properties.setMode(SandboxProperties.MODE_CONTAINER);
        properties.setStartupTimeout(Duration.ofSeconds(5));
        SandboxRuntimeState runtime = new SandboxRuntimeState(properties, engine);
        runtime.initialize();
        assertEquals(SandboxMode.CONTAINER, runtime.effectiveMode());
        AtomicLong clock = new AtomicLong(1_000_000L);
        SandboxContainers containers = new SandboxContainers(engine, properties, runtime,
                clock::get, false);
        Path workspace = tempDir.resolve("trial-7");
        try {
            Files.createDirectories(workspace);
            return new Harness(engine, properties, containers, clock, workspace);
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /**
     * 装配好的测试夹具。
     */
    private record Harness(FakeDockerEngine engine, SandboxProperties properties,
                           SandboxContainers containers, AtomicLong clock, Path workspace) {
    }
}
