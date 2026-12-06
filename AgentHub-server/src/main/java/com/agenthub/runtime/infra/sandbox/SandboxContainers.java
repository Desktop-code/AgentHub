package com.agenthub.runtime.infra.sandbox;

import com.agenthub.runtime.domain.service.sandbox.SandboxMode;
import com.agenthub.runtime.domain.service.sandbox.SandboxRuntimeView;
import com.agenthub.runtime.domain.service.sandbox.SessionSandboxLifecycle;
import com.agenthub.runtime.infra.agentscope.builtin.WorkspaceSandbox;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * 会话沙箱容器池：懒启动、复用、空闲回收、进程退出对账。所属域：runtime 的 infra。
 *
 * <p><b>生命周期约定</b>：
 * <ul>
 *   <li>启动只探测，不创建容器；{@code ApplicationReadyEvent} 后按统一标签清理上次遗留；</li>
 *   <li>同一会话第一次文件/执行调用才创建，之后复用同一台；多智能体成员共用会话键；</li>
 *   <li>工具调用结束、一轮结束都不删；会话收口/删除走 {@link #onSessionClosed(String)}；</li>
 *   <li>空闲超过 {@code idle-timeout} 由后台清扫器删除，工作区文件保留；</li>
 *   <li>进程退出清理本平台标签容器，不留无主容器。</li>
 * </ul>
 *
 * <p><b>并发</b>：每个会话一个槽位锁，创建前双重检查，保证并发第一次调用只起一台。
 *
 * <p>本类是实现细节，只允许容器后端调用；业务工具不得注入它。
 */
@Component
public class SandboxContainers implements SessionSandboxLifecycle {

    private static final Logger log = LoggerFactory.getLogger(SandboxContainers.class);

    /** 统一标签：能识别本平台拉起的沙箱容器 */
    public static final String LABEL_MANAGED = "agenthub.sandbox=true";
    /** 统一标签：容器对应的会话键 */
    public static final String LABEL_SESSION = "agenthub.sandbox.session";
    /** 容器名前缀 */
    private static final String NAME_PREFIX = "agenthub-sbx-";
    /** 执行代理 ping 请求 */
    private static final String PING = "{\"op\":\"ping\"}";

    private final DockerEngine engine;
    private final SandboxProperties properties;
    private final SandboxRuntimeView runtime;
    private final LongSupplier clock;
    private final Map<String, Slot> slots = new ConcurrentHashMap<>();
    private final ScheduledExecutorService sweeper;

    /**
     * 生产构造：启动空闲清扫；启动对账在 {@link #onApplicationReady()} 中异步执行。
     *
     * @param engine     Docker 客户端
     * @param properties 沙箱配置
     * @param runtime    运行态，用于判断启动对账是否值得执行
     */
    @Autowired
    public SandboxContainers(DockerEngine engine, SandboxProperties properties, SandboxRuntimeView runtime) {
        this(engine, properties, runtime, System::currentTimeMillis, true);
    }

    /**
     * 测试构造：可注入时钟并关闭后台清扫，直接调用 sweep 验证空闲回收。
     *
     * @param engine     Docker 客户端
     * @param properties 沙箱配置
     * @param runtime    运行态，可为空
     * @param clock      当前毫秒时钟
     * @param sweep      true 时启动后台清扫
     */
    SandboxContainers(DockerEngine engine, SandboxProperties properties, SandboxRuntimeView runtime,
                      LongSupplier clock, boolean sweep) {
        this.engine = engine;
        this.properties = properties;
        this.runtime = runtime;
        this.clock = clock == null ? System::currentTimeMillis : clock;
        if (!sweep) {
            this.sweeper = null;
            return;
        }
        this.sweeper = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "sandbox-container-sweep");
            thread.setDaemon(true);
            return thread;
        });
        long period = Math.max(1000L, properties.getIdleSweepInterval().toMillis());
        this.sweeper.scheduleWithFixedDelay(this::sweepQuietly, period, period, TimeUnit.MILLISECONDS);
    }

    /**
     * 应用启动完成后对账：只在当前有效后端是容器时清理其它进程遗留的沙箱容器。
     * 放异步线程里做，避免 docker 慢时拖住启动。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        if (runtime == null || runtime.effectiveMode() != SandboxMode.CONTAINER) {
            return;
        }
        Thread thread = new Thread(this::reconcileQuietly, "sandbox-container-reconcile");
        thread.setDaemon(true);
        thread.start();
    }

    /**
     * 确保会话有一台可用容器；没有则创建，已有则复用。
     *
     * @param sessionKey   已归一化的会话键
     * @param workspaceRoot 宿主工作区目录（挂进容器固定路径）
     * @return 容器名
     * @throws SandboxUnavailableException 镜像/容器/执行代理不可用
     */
    public String ensure(String sessionKey, Path workspaceRoot) {
        if (workspaceRoot == null || !Files.isDirectory(workspaceRoot)) {
            // 挂载源不存在时 Docker 会静默建一个 root 属主的空目录，之后平台写不进去；
            // 这里明确失败，让门面走「不可用」分支而不是产生一份假工作区。
            throw new SandboxUnavailableException("会话工作区目录不存在，无法挂载到沙箱容器");
        }
        Slot slot = slots.computeIfAbsent(sessionKey, Slot::new);
        synchronized (slot.lock) {
            String current = slot.name;
            if (current != null && engine.isRunning(current, shortTimeout())) {
                slot.lastUsed = clock.getAsLong();
                return current;
            }
            if (current != null) {
                // 容器不健康或已崩溃：先拆掉，下一次用到再重建，工作区文件不受影响
                log.warn("[Agent][sandbox] container-unhealthy name={} action=recreate", current);
                engine.remove(current, shortTimeout());
                slot.name = null;
            }
            ensureImage();
            String name = containerName(sessionKey);
            // 同名残留（上次进程异常退出）先删，避免 docker run 因 --name 冲突失败
            engine.remove(name, shortTimeout());
            List<String> args = runArgs(name, sessionKey, workspaceRoot);
            String id;
            try {
                id = engine.startContainer(args, startTimeout());
            } catch (DockerCommandException first) {
                if (!hasStorageOpt(args)) {
                    throw new SandboxUnavailableException("无法创建沙箱容器：" + first.getMessage(), first);
                }
                // 某些存储驱动不支持 --storage-opt size；去掉磁盘上限参数重试一次，
                // 仍然失败才判为不可用。工作区本身仍由平台卷配额约束。
                log.warn("[Agent][sandbox] storage-opt unsupported, retry without it session={}", sessionKey);
                args = withoutStorageOpt(args);
                try {
                    id = engine.startContainer(args, startTimeout());
                } catch (DockerCommandException second) {
                    throw new SandboxUnavailableException("无法创建沙箱容器：" + second.getMessage(), second);
                }
            }
            waitUntilReady(name);
            slot.name = name;
            slot.containerId = id;
            slot.lastUsed = clock.getAsLong();
            log.info("[Agent][sandbox] container-started session={} name={} image={}",
                    sessionKey, name, properties.getImage());
            return name;
        }
    }

    /**
     * 在会话容器里执行一次执行代理请求。
     *
     * @param sessionKey   会话键
     * @param workspaceRoot 宿主工作区目录
     * @param payload      发给执行代理的 JSON
     * @param timeout      单次请求上限
     * @return docker 进程结果
     * @throws SandboxUnavailableException 容器不可用或请求超时
     */
    public DockerEngine.ProcessResult execInContainer(String sessionKey, Path workspaceRoot,
                                                      String payload, Duration timeout) {
        String name = ensure(sessionKey, workspaceRoot);
        Slot slot = slots.get(sessionKey);
        DockerEngine.ProcessResult result;
        try {
            // 多留 3 秒给 docker exec 启停；容器内真正执行时限由代理按 timeoutMs 控制
            result = engine.exec(name, payload, timeout.plusSeconds(3));
        } catch (RuntimeException ex) {
            drop(sessionKey);
            throw new SandboxUnavailableException("沙箱执行请求失败：" + brief(ex.getMessage()), ex);
        }
        if (result.timedOut()) {
            // 连 docker exec 都超时，说明容器卡死：直接拆掉，下次重建
            drop(sessionKey);
            throw new SandboxUnavailableException("沙箱执行请求超时");
        }
        if (result.stdout().isBlank() && result.exitCode() != 0) {
            drop(sessionKey);
            throw new SandboxUnavailableException("沙箱执行代理无响应：" + brief(result.stderr()));
        }
        if (slot != null) {
            slot.lastUsed = clock.getAsLong();
        }
        return result;
    }

    @Override
    public void onSessionClosed(String rawSessionId) {
        String key = normalize(rawSessionId);
        if (key == null) {
            return;
        }
        destroy(key);
    }

    /**
     * 删除某个会话的容器；工作区文件保持不动。幂等。
     *
     * @param sessionKey 已归一化的会话键
     */
    public void destroy(String sessionKey) {
        Slot slot = slots.remove(sessionKey);
        if (slot == null) {
            return;
        }
        synchronized (slot.lock) {
            if (slot.name != null) {
                engine.remove(slot.name, shortTimeout());
                log.info("[Agent][sandbox] container-removed session={} reason=session-closed", sessionKey);
                slot.name = null;
            }
        }
    }

    /**
     * 清扫空闲容器：只删容器，不删工作区。
     */
    public void sweep() {
        long now = clock.getAsLong();
        long idleMillis = Math.max(1000L, properties.getIdleTimeout().toMillis());
        for (Slot slot : slots.values()) {
            if (slot.name == null || now - slot.lastUsed < idleMillis) {
                continue;
            }
            if (!slots.remove(slot.key, slot)) {
                continue;
            }
            synchronized (slot.lock) {
                if (slot.name != null) {
                    engine.remove(slot.name, shortTimeout());
                    log.info("[Agent][sandbox] container-removed session={} reason=idle-timeout idleMs={}",
                            slot.key, idleMillis);
                    slot.name = null;
                }
            }
        }
    }

    /**
     * 按统一标签清理本平台遗留的沙箱容器（启动对账 / 进程退出）。
     */
    public void reconcileOrphans() {
        List<String> ids;
        try {
            ids = engine.listSandboxContainerIds(shortTimeout());
        } catch (RuntimeException ex) {
            log.warn("[Agent][sandbox] 对账列出容器失败 err={}", brief(ex.getMessage()));
            return;
        }
        for (String id : ids) {
            engine.remove(id, shortTimeout());
        }
        if (!ids.isEmpty()) {
            log.info("[Agent][sandbox] orphan-containers-removed count={}", ids.size());
        }
    }

    /**
     * 进程退出：先删所有已知槽位，再按标签兜底清理。全部 best-effort，不阻塞退出太久。
     */
    @PreDestroy
    public void shutdown() {
        for (Slot slot : slots.values()) {
            synchronized (slot.lock) {
                if (slot.name != null) {
                    engine.remove(slot.name, shortTimeout());
                    slot.name = null;
                }
            }
        }
        slots.clear();
        reconcileOrphans();
        if (sweeper != null) {
            sweeper.shutdownNow();
        }
    }

    /**
     * @return 当前保留的容器槽位数（含正在创建中的），供测试与诊断
     */
    int slotCount() {
        return slots.size();
    }

    /**
     * @param sessionKey 会话键
     * @return true 表示该会话当前登记了容器
     */
    boolean hasContainer(String sessionKey) {
        Slot slot = slots.get(sessionKey);
        return slot != null && slot.name != null;
    }

    private void sweepQuietly() {
        try {
            sweep();
        } catch (RuntimeException ex) {
            // 清扫失败不能影响下一次工具调用
            log.warn("[Agent][sandbox] 空闲清扫失败 err={}", brief(ex.getMessage()));
        }
    }

    private void reconcileQuietly() {
        try {
            reconcileOrphans();
        } catch (RuntimeException ex) {
            log.warn("[Agent][sandbox] 启动对账失败 err={}", brief(ex.getMessage()));
        }
    }

    private void ensureImage() {
        if (engine.imageExists(properties.getImage(), shortTimeout())) {
            return;
        }
        log.info("[Agent][sandbox] image-missing image={} action=pull", properties.getImage());
        try {
            engine.pullImage(properties.getImage(), properties.getPullTimeout());
        } catch (RuntimeException ex) {
            throw new SandboxUnavailableException("沙箱镜像不可用：" + brief(ex.getMessage()), ex);
        }
    }

    private void waitUntilReady(String name) {
        long deadline = System.nanoTime() + startTimeout().toNanos();
        while (System.nanoTime() < deadline) {
            try {
                if (isAgentReady(engine.exec(name, PING, Duration.ofSeconds(3)))) {
                    return;
                }
            } catch (RuntimeException ignored) {
                // 容器刚起，exec 可能暂时连不上；继续等到达时限
            }
            sleepQuietly(250L);
        }
        engine.remove(name, shortTimeout());
        throw new SandboxUnavailableException("沙箱执行代理未在时限内就绪");
    }

    /**
     * 判定容器内常驻代理是否已应答 ping。
     *
     * <p><b>不要直接比对紧凑 JSON</b>：代理是 Python，用 {@code json.dumps} 输出，默认分隔符是
     * {@code ": "} 与 {@code ", "}，实际返回形如 {@code {"ok": true, "workspace": "/workspace"}}。
     * 曾经按 {@code "ok":true} 做子串比对，导致「容器起来了、ping 也回了」仍被判为未就绪，
     * 每次调用都空转到启动时限（超过工具 30 秒时限后表现为工具超时）。
     * 这里先抹掉所有空白再比对键值，既兼容带空格/换行/缩进的输出，也不依赖某一方的序列化风格。
     *
     * @param result 一次 ping 的 docker exec 结果
     * @return true 表示代理已在线
     */
    private static boolean isAgentReady(DockerEngine.ProcessResult result) {
        if (result == null || !result.succeeded()) {
            return false;
        }
        // 只认 ok=true；抹掉空白避免 Python json.dumps 的 ": " 风格再次导致误判
        return result.stdout().replaceAll("\\s+", "").contains("\"ok\":true");
    }

    private List<String> runArgs(String name, String sessionKey, Path workspaceRoot) {
        List<String> args = new ArrayList<>();
        args.add("run");
        args.add("-d");
        args.add("--name");
        args.add(name);
        args.add("--label");
        args.add(LABEL_MANAGED);
        args.add("--label");
        args.add(LABEL_SESSION + "=" + sessionKey);
        args.add("--label");
        args.add("agenthub.sandbox.managed=agenthub");
        // 根文件系统只读；可写区只剩 tmpfs 与挂载工作区
        args.add("--read-only");
        // 默认断网；本刀不做按工具声明放行出站
        args.add("--network");
        args.add("none");
        // 非特权 + 去掉全部权能 + 禁止提权
        args.add("--cap-drop");
        args.add("ALL");
        args.add("--security-opt");
        args.add("no-new-privileges");
        args.add("--pids-limit");
        args.add(String.valueOf(Math.max(16, properties.getPidsLimit())));
        args.add("--cpus");
        args.add(properties.getCpus());
        args.add("--memory");
        args.add(properties.getMemory());
        args.add("--memory-swap");
        args.add(properties.getMemory());
        args.add("--tmpfs");
        args.add("/tmp:rw,noexec,nosuid,size=" + properties.getTmpfsSize());
        args.add("--stop-timeout");
        args.add("10");
        // Linux/macOS：容器用户必须能写挂载的会话工作区。取宿主工作区属主的 uid:gid，
        // 避免「容器是 root、宿主目录属于 1000」的授权错位；Windows（Docker Desktop）
        // 由文件共享层处理权限，保持镜像默认非 root 用户即可。
        String owner = workspaceOwner(workspaceRoot);
        if (owner != null) {
            args.add("--user");
            args.add(owner);
        }
        if (properties.getDiskLimit() != null && !properties.getDiskLimit().isBlank()) {
            args.add("--storage-opt");
            args.add("size=" + properties.getDiskLimit().trim());
        }
        // 只挂该会话工作区到容器内固定路径；禁止挂宿主其它目录与 docker.sock
        args.add("-v");
        args.add(workspaceRoot.toAbsolutePath().normalize() + ":" + properties.getContainerWorkdir() + ":rw");
        args.add("--workdir");
        args.add(properties.getContainerWorkdir());
        args.add(properties.getImage());
        return args;
    }

    /**
     * 会话键 → 容器名。Docker 容器名没有 63 字符硬限，但过长的名字不利于排障；
     * 截断时保留一段摘要，避免「两条并行线路的会话键只差尾部摘要」被截成同一个容器名
     * （同名会先删掉另一条线正在用的容器，直接击穿线路隔离）。
     *
     * @param sessionKey 已归一化、可能带作用域摘要的会话键
     * @return 合法且在同一会话内唯一的容器名
     */
    private String containerName(String sessionKey) {
        String safe = sessionKey.replaceAll("[^A-Za-z0-9_.-]", "_");
        String name = NAME_PREFIX + safe;
        int limit = 80;
        if (name.length() <= limit) {
            return name;
        }
        // 保留前缀 + 前段可读标识 + 全键短摘要，确保不同线路不会撞名
        int keep = Math.max(1, limit - NAME_PREFIX.length() - 9);
        return NAME_PREFIX + safe.substring(0, keep) + "-" + digestOf(safe);
    }

    /**
     * 会话键的稳定短摘要，只用于容器名去重，不写进任何用户可见文案。
     */
    private static String digestOf(String value) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest, 0, 4);
        } catch (java.security.NoSuchAlgorithmException ex) {
            // JDK 17 必带 SHA-256；真取不到时退回 hashCode，仅影响容器名去重强度
            return Integer.toHexString(value.hashCode());
        }
    }

    private Duration shortTimeout() {
        return Duration.ofSeconds(5);
    }

    /**
     * 解析宿主工作区目录的属主 uid:gid，供 Linux/macOS 启动容器时对齐权限。
     *
     * <p>只读文件属性、不修改宿主权限；Windows 或非 POSIX 文件系统取不到时返回 null，
     * 由镜像默认用户运行（Docker Desktop 的挂载本身可写）。
     *
     * @param workspaceRoot 已创建的会话工作区目录
     * @return {@code uid:gid}；取不到时 null
     */
    private static String workspaceOwner(Path workspaceRoot) {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("win")) {
            return null;
        }
        try {
            Object uid = Files.getAttribute(workspaceRoot, "unix:uid");
            Object gid = Files.getAttribute(workspaceRoot, "unix:gid");
            if (uid instanceof Integer && gid instanceof Integer) {
                return uid + ":" + gid;
            }
        } catch (IOException | UnsupportedOperationException ignored) {
            // 非 POSIX 文件系统：保持镜像默认用户
        }
        return null;
    }

    private Duration startTimeout() {
        return properties.getStartupTimeout() == null ? Duration.ofSeconds(60) : properties.getStartupTimeout();
    }

    private void drop(String sessionKey) {
        Slot slot = slots.remove(sessionKey);
        if (slot == null) {
            return;
        }
        synchronized (slot.lock) {
            if (slot.name != null) {
                engine.remove(slot.name, shortTimeout());
                slot.name = null;
            }
        }
    }

    private static String normalize(String rawSessionId) {
        if (rawSessionId == null || rawSessionId.isBlank()) {
            return null;
        }
        try {
            return WorkspaceSandbox.normalizeSessionKey(rawSessionId.trim());
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static boolean hasStorageOpt(List<String> args) {
        return args.contains("--storage-opt");
    }

    private static List<String> withoutStorageOpt(List<String> args) {
        List<String> copy = new ArrayList<>(args.size());
        for (int i = 0; i < args.size(); i++) {
            if ("--storage-opt".equals(args.get(i))) {
                i++;
                continue;
            }
            copy.add(args.get(i));
        }
        return copy;
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private static String brief(String text) {
        if (text == null) {
            return "";
        }
        String flat = text.replace('\r', ' ').replace('\n', ' ').trim();
        return flat.length() <= 200 ? flat : flat.substring(0, 200) + "…";
    }

    /**
     * 单个会话的容器槽位。锁只保护创建/删除，不保护读写路径。
     */
    private static final class Slot {

        private final String key;
        private final Object lock = new Object();
        /** 容器名；为空表示当前没有容器 */
        private volatile String name;
        /** 容器 ID，仅用于日志/诊断 */
        private volatile String containerId;
        private volatile long lastUsed;

        private Slot(String key) {
            this.key = key;
        }
    }
}
