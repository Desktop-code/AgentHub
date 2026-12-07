package com.agenthub.runtime.infra.sandbox;

import com.agenthub.runtime.domain.service.sandbox.WorkspaceErrorTexts;
import com.agenthub.runtime.infra.agentscope.builtin.WorkspaceSandbox;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.stream.Stream;

/**
 * 工作区临时目录回收。所属域：runtime 的 infra。
 *
 * <p>只回收平台内部目录：会话根下的 {@code .run}（运行 / 线路临时沙箱）与
 * 上交暂存 {@code .ah-handover-*}。正式文件、冲突副本、历史版本都不在这里删。
 *
 * <p>为什么独立成一个组件：上交成功后的删除可能因为本机资源管理器占用而失败，
 * 不能因此把已经成功的上交打成失败；失败目录登记到重试队列，由会话关闭 / 下一次扫描再删。
 *
 * <p>线程安全：队列与失败集合都是并发容器；删除动作本身幂等。
 */
@Component
public class WorkspaceTempReclaimer {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceTempReclaimer.class);

    /** 上交暂存目录前缀；与 {@code WorkspaceHandoverService} 保持一致 */
    private static final String HANDOVER_PREFIX = ".ah-handover-";

    private final WorkspaceSandbox sandbox;
    private final WorkspaceLimitsProperties limits;
    /** 删除失败、等待重试的目录；只留在内存，进程重启后由会话关闭的全量扫描兜底 */
    private final ConcurrentLinkedQueue<Path> pending = new ConcurrentLinkedQueue<>();
    /** 已在队列里的目录，避免重复入队 */
    private final Set<String> queued = ConcurrentHashMap.newKeySet();

    /**
     * @param sandbox 工作区根与保留目录规则
     * @param limits  暂存 TTL 配置
     */
    public WorkspaceTempReclaimer(WorkspaceSandbox sandbox, WorkspaceLimitsProperties limits) {
        this.sandbox = sandbox;
        this.limits = limits == null ? new WorkspaceLimitsProperties() : limits;
    }

    /**
     * 会话关闭 / 删除时回收该会话的全部临时目录。
     *
     * <p>只删 {@code .run} 与 {@code .ah-handover-*}，会话根正式文件保留；
     * 删除失败只登记重试，不向调用方抛异常，避免会话关闭失败。
     *
     * @param rawSessionId 原始会话标识（可带作用域，按会话长期根回收）
     */
    public void reclaim(String rawSessionId) {
        try {
            Path sessionRoot = sandbox.longTermSessionRoot(rawSessionId);
            if (sessionRoot == null || !Files.isDirectory(sessionRoot)) {
                return;
            }
            deleteRecursively(sessionRoot.resolve(WorkspaceSandbox.RUN_DIR));
            // 半截暂存直接在会话根下，按前缀清理；正式冲突副本不在此列
            try (Stream<Path> children = Files.list(sessionRoot)) {
                for (Path child : children.toList()) {
                    if (String.valueOf(child.getFileName()).startsWith(HANDOVER_PREFIX)) {
                        deleteRecursively(child);
                    }
                }
            }
        } catch (RuntimeException | IOException ex) {
            // 回收是旁路：绝不能让会话关闭 / 删除接口因此失败
            log.warn("[Agent][workspace] 回收会话临时目录失败 type={} cause={}",
                    ex.getClass().getSimpleName(), brief(ex.getMessage()));
        }
    }

    /**
     * 重试之前删除失败的目录。会话关闭扫描每轮调用一次即可。
     */
    public void retryPending() {
        Path next;
        while ((next = pending.poll()) != null) {
            queued.remove(next.toString());
            if (!Files.exists(next)) {
                continue;
            }
            // 超过 TTL 的暂存才删；运行目录按 session close 的调用点处理，避免误删仍在跑的内层
            if (deleteRecursively(next)) {
                continue;
            }
            // 还是删不掉：留在队列里等下一轮，不无限重试同一轮
            if (queued.add(next.toString())) {
                pending.add(next);
            }
        }
    }

    /**
     * 扫描过期暂存目录并收尾；工作区根从沙箱读取。
     */
    public void sweepStale() {
        sweepStale(sandbox.workspaceRoot());
    }

    /**
     * 扫描过期暂存目录并收尾；只处理 {@code .ah-handover-*}。
     *
     * @param workspaceRoot 工作区根；为空表示工作区不可用
     */
    public void sweepStale(Path workspaceRoot) {
        if (workspaceRoot == null || !Files.isDirectory(workspaceRoot)) {
            return;
        }
        long ttl = limits.effectiveStagingTtlMinutes() * 60_000L;
        long deadline = System.currentTimeMillis() - ttl;
        try (Stream<Path> sessions = Files.list(workspaceRoot)) {
            for (Path sessionRoot : sessions.toList()) {
                if (!Files.isDirectory(sessionRoot)) {
                    continue;
                }
                try (Stream<Path> children = Files.list(sessionRoot)) {
                    for (Path child : children.toList()) {
                        if (!String.valueOf(child.getFileName()).startsWith(HANDOVER_PREFIX)) {
                            continue;
                        }
                        if (Files.getLastModifiedTime(child).toMillis() >= deadline) {
                            continue;
                        }
                        if (!deleteRecursively(child) && queued.add(child.toString())) {
                            pending.add(child);
                        }
                    }
                }
            }
        } catch (IOException ex) {
            log.warn("[Agent][workspace] 扫描过期暂存失败 cause={}", brief(ex.getMessage()));
        }
    }

    /**
     * 递归删除；失败时登记重试并返回 false，调用方不得据此判上交失败。
     *
     * @param root 要删除的目录
     * @return true 表示已删除或本来就不存在
     */
    public boolean deleteRecursively(Path root) {
        if (root == null || !Files.exists(root)) {
            return true;
        }
        try (Stream<Path> stream = Files.walk(root)) {
            for (Path path : stream.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
            return true;
        } catch (IOException | RuntimeException ex) {
            log.warn("[Agent][workspace] 删除临时目录失败已转回收 type={} cause={}",
                    ex.getClass().getSimpleName(), brief(ex.getMessage()));
            // 删除失败交给回收任务：不抛、不改本轮结论；同一目录只入队一次
            if (queued.add(root.toString())) {
                pending.add(root);
            }
            return false;
        }
    }

    /**
     * 日志用短摘要：不带主机路径与换行。
     */
    private static String brief(String text) {
        if (text == null) {
            return "";
        }
        String flat = WorkspaceErrorTexts.scrub(text).replace('\r', ' ').replace('\n', ' ').trim();
        return flat.length() <= 160 ? flat : flat.substring(0, 160) + "…";
    }
}
