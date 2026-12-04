package com.agenthub.runtime.infra.sandbox;

import com.agenthub.runtime.domain.service.sandbox.SandboxMode;
import com.agenthub.runtime.domain.service.sandbox.SandboxRuntime;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 沙箱运行态：启动时选定后端，运行中记录降级与会话实际模式。所属域：runtime 的 infra。
 *
 * <p>启动只探测一次并记日志，不创建任何容器；启动失败不再锁死整个进程：
 * 新会话第一次用到文件 / 执行类工具时由 {@link #resolveForTool(String)} 再探。
 * 自动模式探活失败只把该会话固定为目录；强制容器探活失败保持容器模式并可见拒绝，
 * 下一次调用允许再探。运行中降级仍沿用原口径。
 *
 * <p>线程安全：有效模式与会话模式都是 volatile / 并发 Map，可被多轮并发读取。
 */
@Component
public class SandboxRuntimeState implements SandboxRuntime {

    private static final Logger log = LoggerFactory.getLogger(SandboxRuntimeState.class);

    /** 一次懒启动最多尝试次数（含首次）；固定上限，禁止无限重试 */
    private static final int MAX_LAZY_PROBE_ATTEMPTS = 3;

    private final SandboxProperties properties;
    private final DockerEngine engine;
    /** 会话键 → 最近一次实际使用的后端；自动模式一旦写成 DIRECTORY 就不再改写 */
    private final Map<String, SandboxMode> sessionModes = new ConcurrentHashMap<>();

    /** 当前进程可见的 Docker 能力；启动后仍可被新会话的成功 / 失败探活刷新 */
    private volatile SandboxMode effectiveMode = SandboxMode.DIRECTORY;
    /** Docker 最近一次探测或调用是否失败；强制容器模式据此拒绝工具调用 */
    private volatile boolean containerProbeFailed;
    /** 是否已经因为运行中失败降过级，避免每轮重复刷日志；探活恢复后重置 */
    private volatile boolean degraded;

    /**
     * @param properties 平台沙箱配置
     * @param engine     Docker 客户端，只用于探测；无状态，可反复调用
     */
    public SandboxRuntimeState(SandboxProperties properties, DockerEngine engine) {
        this.properties = properties;
        this.engine = engine;
    }

    /**
     * 启动探测。只决定进程初始后端并记日志，不创建容器。
     *
     * <p>Spring 启动时调用一次；单测可直接调用，覆盖三种模式 × 可用/不可用。
     * 启动失败只设置可见状态，不阻止后续新会话在懒启动时重新探活。
     */
    @PostConstruct
    public void initialize() {
        if (properties.forceDirectory()) {
            effectiveMode = SandboxMode.DIRECTORY;
            containerProbeFailed = false;
            log.info("[Agent][sandbox] mode=DIRECTORY configured=directory image={}", properties.getImage());
            return;
        }
        DockerEngine.ProbeResult probe = engine.probeDetailed(properties.getProbeTimeout());
        if (probe.available()) {
            effectiveMode = SandboxMode.CONTAINER;
            containerProbeFailed = false;
            degraded = false;
            log.info("[Agent][sandbox] mode=CONTAINER configured={} image={}",
                    properties.normalizedMode(), properties.getImage());
            return;
        }
        containerProbeFailed = true;
        if (properties.forceContainer()) {
            // 强制容器：保持 CONTAINER，让每次文件/执行调用都明确失败；禁止静默降级。
            // 启动失败不锁死进程：下一次工具调用仍会走懒启动探活。
            effectiveMode = SandboxMode.CONTAINER;
            log.error("[Agent][sandbox] mode=CONTAINER configured=container probe=failed retryable={} "
                            + "action=reject-tool-calls next-call=reprobe reason={}",
                    probe.retryable(), safe(probe.detail()));
            return;
        }
        effectiveMode = SandboxMode.DIRECTORY;
        log.warn("[Agent][sandbox] mode=DIRECTORY configured=auto fallback=docker-unavailable retryable={} "
                        + "action=keep-file-tools-working lazy-reprobe-on-new-session reason={}",
                probe.retryable(), safe(probe.detail()));
    }

    /**
     * 为一次工具调用解析会话后端：未落定会话先探活，再把结果固定到会话。
     *
     * <p>只聊天的会话不会走到这里，因此不会探 Docker、也不会起容器。
     * 自动模式下已经落定为目录的会话直接返回目录；强制目录不探活。
     *
     * @param normalizedSessionKey 已归一化的会话键
     * @return 本次调用应使用的后端
     */
    @Override
    public SandboxMode resolveForTool(String normalizedSessionKey) {
        if (normalizedSessionKey == null) {
            return effectiveMode;
        }
        SandboxMode known = sessionModes.get(normalizedSessionKey);
        // 强制容器：上次探测 / 调用失败后，本次允许再探，不能沿用失败缓存；
        // 自动模式下已落定的目录会话必须固定，不能中途翻成容器。
        if (known != null && !(properties.forceContainer() && containerProbeFailed)) {
            return known;
        }
        if (properties.forceDirectory()) {
            sessionModes.put(normalizedSessionKey, SandboxMode.DIRECTORY);
            return SandboxMode.DIRECTORY;
        }
        DockerEngine.ProbeResult probe = probeLazily(normalizedSessionKey);
        if (probe.available()) {
            markContainerAvailable(normalizedSessionKey);
            return SandboxMode.CONTAINER;
        }
        markProbeFailed(normalizedSessionKey, probe);
        // 强制容器即使探活失败也保持 CONTAINER，让门面给出可见拒绝而不是改走目录
        return properties.forceContainer() ? SandboxMode.CONTAINER : SandboxMode.DIRECTORY;
    }

    /**
     * 本次懒启动的探活：只对短暂失败重试，明确失败立即返回；最多 3 次（含首次）。
     *
     * @param sessionKey 会话键，仅用于日志
     * @return 最后一次探测结果
     */
    private DockerEngine.ProbeResult probeLazily(String sessionKey) {
        DockerEngine.ProbeResult last = DockerEngine.ProbeResult.explicitFailure("未执行探测");
        for (int attempt = 1; attempt <= MAX_LAZY_PROBE_ATTEMPTS; attempt++) {
            last = engine.probeDetailed(lazyProbeTimeout());
            if (last.available()) {
                if (attempt > 1) {
                    log.info("[Agent][sandbox] lazy-probe=recovered session={} attempt={}",
                            sessionKey, attempt);
                }
                return last;
            }
            if (!last.retryable()) {
                // 未安装、权限不足等明确失败：重试不会改变结果，直接按原规则处理
                log.warn("[Agent][sandbox] lazy-probe=failed session={} attempt={} retryable=false reason={}",
                        sessionKey, attempt, safe(last.detail()));
                return last;
            }
            if (attempt < MAX_LAZY_PROBE_ATTEMPTS) {
                sleepQuietly(probeRetryInterval());
            }
        }
        log.warn("[Agent][sandbox] lazy-probe=exhausted session={} attempts={} reason={}",
                sessionKey, MAX_LAZY_PROBE_ATTEMPTS, safe(last.detail()));
        return last;
    }

    /**
     * 探活成功：刷新进程可见能力，并把本会话固定为容器。
     *
     * @param sessionKey 会话键
     */
    private void markContainerAvailable(String sessionKey) {
        containerProbeFailed = false;
        degraded = false;
        effectiveMode = SandboxMode.CONTAINER;
        sessionModes.put(sessionKey, SandboxMode.CONTAINER);
        log.info("[Agent][sandbox] lazy-probe=success session={} mode=CONTAINER", sessionKey);
    }

    /**
     * 探活失败：自动模式把会话固定为目录；强制容器保持容器并标记可见拒绝。
     *
     * @param sessionKey 会话键
     * @param probe      最后一次探测结果
     */
    private void markProbeFailed(String sessionKey, DockerEngine.ProbeResult probe) {
        containerProbeFailed = true;
        if (properties.autoMode()) {
            effectiveMode = SandboxMode.DIRECTORY;
            // 本会话一旦按目录开始就不再探活、不中途翻成容器
            sessionModes.put(sessionKey, SandboxMode.DIRECTORY);
            log.warn("[Agent][sandbox] lazy-probe=failed session={} mode=DIRECTORY fixed=true "
                            + "retryable={} reason={}",
                    sessionKey, probe.retryable(), safe(probe.detail()));
            return;
        }
        // 强制容器：不写会话目录、不降级；下一次调用因 containerProbeFailed 而重新探活
        effectiveMode = SandboxMode.CONTAINER;
        log.error("[Agent][sandbox] lazy-probe=failed session={} mode=CONTAINER action=reject "
                        + "next-call=reprobe retryable={} reason={}",
                sessionKey, probe.retryable(), safe(probe.detail()));
    }

    @Override
    public SandboxMode effectiveMode() {
        return effectiveMode;
    }

    @Override
    public boolean containerProbeFailed() {
        return containerProbeFailed;
    }

    @Override
    public SandboxMode modeOf(String normalizedSessionKey) {
        if (normalizedSessionKey == null) {
            return effectiveMode;
        }
        return sessionModes.getOrDefault(normalizedSessionKey, effectiveMode);
    }

    @Override
    public SandboxMode sessionModeOf(String normalizedSessionKey) {
        if (normalizedSessionKey == null) {
            return null;
        }
        // 只返回显式落定的会话模式；未落定时为 null，供调用方判断还能不能在懒启动时探活
        return sessionModes.get(normalizedSessionKey);
    }

    @Override
    public void onContainerFailure(String reason) {
        containerProbeFailed = true;
        if (properties.forceContainer()) {
            // 强制容器不降级；标记失败后下一次调用会重新探活
            log.error("[Agent][sandbox] container-call-failed configured=container action=reject "
                    + "next-call=reprobe reason={}", safe(reason));
            return;
        }
        degradeToDirectory(reason);
    }

    @Override
    public void degradeToDirectory(String reason) {
        // 强制容器模式不允许降级：门面会先抛出明确失败，不会走到这里
        if (properties.forceContainer()) {
            log.error("[Agent][sandbox] refuse-degrade configured=container reason={}", safe(reason));
            return;
        }
        containerProbeFailed = true;
        if (degraded) {
            return;
        }
        degraded = true;
        effectiveMode = SandboxMode.DIRECTORY;
        // 结构化关键字：模式、原因、动作，便于日志检索「本轮为什么变成目录隔离」
        log.warn("[Agent][sandbox] mode=DIRECTORY degraded=true reason={} action=continue-with-directory",
                safe(reason));
    }

    @Override
    public void markSession(String normalizedSessionKey, SandboxMode mode) {
        if (normalizedSessionKey == null || mode == null) {
            return;
        }
        // 自动模式下已固定为目录的会话不能中途翻成容器；运行中降级后必须保持目录
        if (properties.autoMode() && mode == SandboxMode.CONTAINER
                && sessionModes.get(normalizedSessionKey) == SandboxMode.DIRECTORY) {
            log.warn("[Agent][sandbox] refuse-session-upgrade session={} mode=DIRECTORY",
                    normalizedSessionKey);
            return;
        }
        // 首次使用时才记录，调试页据此显示「本轮实际是容器还是目录」
        sessionModes.put(normalizedSessionKey, mode);
    }

    /** @return 懒启动单次探测超时；配置缺失时用短超时兜底 */
    private Duration lazyProbeTimeout() {
        Duration configured = properties.getLazyProbeTimeout();
        return configured == null || configured.isNegative() || configured.isZero()
                ? Duration.ofSeconds(2) : configured;
    }

    /** @return 两次短暂失败重试之间的间隔；配置缺失时用短间隔兜底 */
    private Duration probeRetryInterval() {
        Duration configured = properties.getProbeRetryInterval();
        return configured == null || configured.isNegative()
                ? Duration.ofMillis(200) : configured;
    }

    private static void sleepQuietly(Duration interval) {
        long millis = Math.max(0L, interval.toMillis());
        if (millis == 0L) {
            return;
        }
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private static String safe(String reason) {
        if (reason == null || reason.isBlank()) {
            return "unknown";
        }
        String flat = reason.replace('\r', ' ').replace('\n', ' ').trim();
        return flat.length() <= 200 ? flat : flat.substring(0, 200) + "…";
    }
}
