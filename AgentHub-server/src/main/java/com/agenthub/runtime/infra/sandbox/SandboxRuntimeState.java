package com.agenthub.runtime.infra.sandbox;

import com.agenthub.runtime.domain.service.sandbox.SandboxMode;
import com.agenthub.runtime.domain.service.sandbox.SandboxRuntime;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 沙箱运行态：启动时选定后端，运行中记录降级与会话实际模式。所属域：runtime 的 infra。
 *
 * <p>启动只探测，不创建任何容器。自动模式探测失败降为目录并打结构化日志；
 * 强制容器探测失败仍然标记为容器模式 + {@code probeFailed=true}，让文件/执行调用
 * 明确失败而不是偷偷写到宿主盘。
 *
 * <p>线程安全：有效模式与会话模式都是 volatile / 并发 Map，可被多轮并发读取。
 */
@Component
public class SandboxRuntimeState implements SandboxRuntime {

    private static final Logger log = LoggerFactory.getLogger(SandboxRuntimeState.class);

    private final SandboxProperties properties;
    private final DockerEngine engine;
    /** 会话键 → 最近一次实际使用的后端 */
    private final Map<String, SandboxMode> sessionModes = new ConcurrentHashMap<>();

    /** 当前进程实际选定的后端；启动探测后固定，自动模式失败时运行中可再降 */
    private volatile SandboxMode effectiveMode = SandboxMode.DIRECTORY;
    /** Docker 探测或运行中调用是否已失败；强制容器模式据此拒绝工具调用 */
    private volatile boolean containerProbeFailed;
    /** 是否已经因为运行中失败降过级，避免每轮重复刷日志 */
    private volatile boolean degraded;

    /**
     * @param properties 平台沙箱配置
     * @param engine     Docker 客户端，只用于启动探测
     */
    public SandboxRuntimeState(SandboxProperties properties, DockerEngine engine) {
        this.properties = properties;
        this.engine = engine;
    }

    /**
     * 启动探测。只决定后端，不创建容器。
     *
     * <p>Spring 启动时调用一次；单测可直接调用，覆盖三种模式 × 可用/不可用。
     */
    @PostConstruct
    public void initialize() {
        if (properties.forceDirectory()) {
            effectiveMode = SandboxMode.DIRECTORY;
            log.info("[Agent][sandbox] mode=DIRECTORY configured=directory image={}", properties.getImage());
            return;
        }
        boolean ready = engine.probe(properties.getProbeTimeout());
        if (ready) {
            effectiveMode = SandboxMode.CONTAINER;
            log.info("[Agent][sandbox] mode=CONTAINER configured={} image={}",
                    properties.normalizedMode(), properties.getImage());
            return;
        }
        containerProbeFailed = true;
        if (properties.forceContainer()) {
            // 强制容器：保持 CONTAINER，让每次文件/执行调用都明确失败；禁止静默降级
            effectiveMode = SandboxMode.CONTAINER;
            log.error("[Agent][sandbox] mode=CONTAINER configured=container probe=failed "
                    + "action=reject-tool-calls reason=docker-unavailable");
            return;
        }
        effectiveMode = SandboxMode.DIRECTORY;
        log.warn("[Agent][sandbox] mode=DIRECTORY configured=auto fallback=docker-unavailable "
                + "action=keep-file-tools-working");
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
        // 首次使用时才记录，调试页据此显示「本轮实际是容器还是目录」
        sessionModes.put(normalizedSessionKey, mode);
    }

    private static String safe(String reason) {
        if (reason == null || reason.isBlank()) {
            return "unknown";
        }
        String flat = reason.replace('\r', ' ').replace('\n', ' ').trim();
        return flat.length() <= 200 ? flat : flat.substring(0, 200) + "…";
    }
}
