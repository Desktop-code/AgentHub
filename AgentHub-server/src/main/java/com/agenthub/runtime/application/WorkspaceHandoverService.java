package com.agenthub.runtime.application;

import com.agenthub.runtime.domain.model.WorkspaceManifestEntry;
import com.agenthub.runtime.domain.repository.WorkspaceManifestRepository;
import com.agenthub.runtime.domain.service.WorkspaceAccessException;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceSandboxFacade;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceScope;
import com.agenthub.runtime.infra.agentscope.builtin.WorkspaceSandbox;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * 运行成功后的文件上交。所属域：runtime 的 application。
 *
 * <p>调用时机：整次运行到达终态之后，且只交成功结算的线路 / 成员。
 * 顺序固定为「先拷到父级暂存 → 清单提交 → 替换正式文件 → 删除成功临时目录」，
 * 失败 / 超时 / 中断一律不交；临时目录保留给会话关闭清理。
 *
 * <p>只交本次新建或内容变化的文件；播种基线里哈希未变的文件跳过。
 * 临时目录里被删除的文件不反删父级同名文件（本刀不做显式删除记录）。
 */
@Service
public class WorkspaceHandoverService {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceHandoverService.class);

    private final WorkspaceSandboxFacade facade;
    private final WorkspaceManifestRepository manifests;

    /**
     * @param facade    工作区门面
     * @param manifests 会话文件清单仓储
     */
    public WorkspaceHandoverService(WorkspaceSandboxFacade facade, WorkspaceManifestRepository manifests) {
        this.facade = facade;
        this.manifests = manifests;
    }

    /**
     * 上交一组已结算线路。每个作用域只把「自己的沙箱」交到父级或会话根。
     *
     * @param root     最外层运行作用域
     * @param settled  成功结算的线路 / 成员作用域
     * @return 实际上交的文件数
     */
    @Transactional
    public int handover(WorkspaceScope root, Set<WorkspaceScope> settled) {
        if (root == null || settled == null || settled.isEmpty()) {
            return 0;
        }
        String raw = root.scopedSessionId();
        Path longTerm = facade.longTermSessionRoot(raw);
        // 内层运行必须先交给父线路，再由父线路交给会话根；按链深倒序，避免父级先收口
        List<WorkspaceScope> ordered = settled.stream()
                .filter(scope -> scope != null && !scope.chain().isEmpty())
                .sorted(java.util.Comparator.comparingInt((WorkspaceScope scope) -> scope.chain().size()).reversed())
                .toList();
        int copied = 0;
        for (WorkspaceScope scope : ordered) {
            copied += handoverOne(scope, longTerm);
        }
        // 历史版本 / 上一次失败可能在会话根留下空的 .run：上交收口时顺手清掉，不把空目录当产物
        pruneEmptyRunDir(longTerm.resolve(WorkspaceSandbox.RUN_DIR));
        return copied;
    }

    /**
     * 运行成功且所有已结算线路上交完成后，删除本次最外层临时目录。
     * 失败 / 部分成功的临时目录不在这里删。
     *
     * @param root 最外层运行作用域
     */
    public void finish(WorkspaceScope root) {
        if (root == null || root.chain().isEmpty()) {
            return;
        }
        try {
            Path sandbox = facade.sandboxRoot(root.scopedSessionId());
            Path longTerm = facade.longTermSessionRoot(root.scopedSessionId());
            if (!sandbox.equals(longTerm)) {
                Path runParent = sandbox.getParent();
                deleteTree(sandbox);
                // 成功后不留空的运行容器目录：会话根的 .run 空了就一起收掉
                pruneEmptyRunDir(runParent);
            }
        } catch (RuntimeException ex) {
            log.warn("[Agent][workspace] 清理成功运行临时目录失败 cause={}", brief(ex.getMessage()));
        }
    }

    /**
     * 上交单条线路。目标为内层父沙箱时只搬文件；目标为会话根时同时提交清单。
     *
     * @param scope 已成功结算的线路 / 成员作用域
     * @param longTerm 会话长期根
     * @return 实际搬出的文件数
     */
    private int handoverOne(WorkspaceScope scope, Path longTerm) {
        String raw = scope.scopedSessionId();
        Path source;
        try {
            source = facade.sandboxRoot(raw);
        } catch (WorkspaceAccessException ex) {
            return 0;
        }
        if (!Files.isDirectory(source) || source.equals(longTerm)) {
            return 0;
        }
        // 最外层运行与它直接分出的并行线路都落在会话根；再往里的内层运行只交给父沙箱一层
        boolean direct = scope.chain().size() <= 1
                || (scope.chain().size() == 2 && scope.laneIndex() > 0);
        Path target = direct ? longTerm : facade.sandboxRoot(scope.parent().scopedSessionId());
        if (target.equals(source)) {
            return 0;
        }
        // 每条线只看自己的播种基线：兄弟线路改过的同名文件不能被当成「未改动」跳过
        Map<String, String> baseline = WorkspaceRunJournal.baseline(scope);
        Path staging = null;
        int copied = 0;
        try {
            Files.createDirectories(target);
            /*
             * 暂存放在目标根内的 .ah- 前缀目录：与正式文件同盘，替换是原子的；
             * 不再建 target/.run 暂存，避免会话根留下空的 .run。.ah- 前缀同时被列表 / 上交 / 路径校验当保留区忽略。
             */
            staging = Files.createTempDirectory(target, ".ah-handover-");
            Map<String, String> moved = new java.util.LinkedHashMap<>();
            try (Stream<Path> stream = Files.walk(source)) {
                for (Path path : stream.filter(Files::isRegularFile).toList()) {
                    Path relative = source.relativize(path);
                    if (reserved(relative)) {
                        continue;
                    }
                    String logical = slash(relative);
                    String hash = sha256(path);
                    // 未改动的播种文件不回交；内层交给父级时同样按基线跳过
                    if (hash.isBlank() || hash.equals(baseline.get(logical))) {
                        continue;
                    }
                    if (direct) {
                        // 会话根已有同内容文件：清单不重复记版本
                        WorkspaceManifestEntry active = manifests.activeByPath(scope.sessionKey(), logical).orElse(null);
                        if (active != null && hash.equals(active.getContentHash())) {
                            continue;
                        }
                    }
                    Path staged = staging.resolve(relative);
                    Files.createDirectories(staged.getParent());
                    Files.copy(path, staged, StandardCopyOption.REPLACE_EXISTING);
                    moved.put(logical, hash);
                }
            }
            if (moved.isEmpty()) {
                deleteTree(staging);
                return 0;
            }
            if (direct) {
                for (Map.Entry<String, String> item : moved.entrySet()) {
                    commitManifest(scope, item.getKey(), item.getValue(),
                            Files.size(staging.resolve(item.getKey().replace('/', java.io.File.separatorChar))));
                }
            }
            // 清单已提交后再替换正式文件；中途失败由事务回滚清单，文件仍留在暂存供人工恢复
            for (String logical : moved.keySet()) {
                Path staged = staging.resolve(logical.replace('/', java.io.File.separatorChar));
                Path formal = target.resolve(logical.replace('/', java.io.File.separatorChar)).normalize();
                if (!formal.startsWith(target)) {
                    continue;
                }
                Files.createDirectories(formal.getParent());
                Files.move(staged, formal, StandardCopyOption.REPLACE_EXISTING);
                copied++;
            }
            deleteTree(staging);
            return copied;
        } catch (IOException | RuntimeException ex) {
            log.warn("[Agent][workspace] 上交失败，保留临时目录 scope={} cause={}",
                    scope.chainKey(), brief(ex.getMessage()));
            if (staging != null) {
                deleteTree(staging);
            }
            return 0;
        }
    }

    /**
     * 清单推进：旧 ACTIVE 改 SUPERSEDED，新行版本 +1 后插入。
     */
    private void commitManifest(WorkspaceScope scope, String logical, String hash, long size) {
        WorkspaceManifestEntry previous = manifests.activeByPath(scope.sessionKey(), logical).orElse(null);
        manifests.supersedeActive(scope.sessionKey(), logical);
        WorkspaceManifestEntry entry = new WorkspaceManifestEntry();
        entry.setSessionKey(scope.sessionKey());
        entry.setSessionId(parseSessionId(scope));
        entry.setLogicalPath(logical);
        entry.setStoragePath(logical);
        entry.setContentHash(hash);
        entry.setSizeBytes(size);
        entry.setSourceRunKind(scope.kind().name());
        entry.setSourceRunCode(scope.runCode());
        entry.setSourceRunId(scope.runId());
        entry.setSourceLane(scope.laneIndex());
        entry.setSourceMember(scope.memberKey());
        entry.setVersion(previous == null ? 1 : previous.getVersion() + 1);
        entry.setStatus(WorkspaceManifestEntry.Status.ACTIVE);
        manifests.insert(entry);
    }

    /**
     * 平台保留区：运行临时目录、历史版本区、并行线路目录与上交暂存目录都不能当产物抬上去。
     * 口径与 {@link WorkspaceSandbox#isReservedRelative(Path)} 同源，避免这里漏挡 {@code lane-N}。
     */
    private static boolean reserved(Path relative) {
        return WorkspaceSandbox.isReservedRelative(relative);
    }

    /**
     * 只在目录确实为空、且名字是运行容器 {@code .run} 时删除；线路目录与正式子目录绝不删。
     */
    private static void pruneEmptyRunDir(Path runDir) {
        if (runDir == null || !WorkspaceSandbox.RUN_DIR.equals(String.valueOf(runDir.getFileName()))) {
            return;
        }
        try {
            if (!Files.isDirectory(runDir)) {
                return;
            }
            try (Stream<Path> children = Files.list(runDir)) {
                if (children.findAny().isPresent()) {
                    return;
                }
            }
            Files.deleteIfExists(runDir);
        } catch (IOException ex) {
            log.warn("[Agent][workspace] 清理空运行目录失败 cause={}", brief(ex.getMessage()));
        }
    }

    private static void deleteTree(Path root) {
        if (!Files.exists(root)) {
            return;
        }
        try (Stream<Path> stream = Files.walk(root)) {
            for (Path path : stream.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        } catch (IOException ex) {
            log.warn("[Agent][workspace] 删除临时目录失败 cause={}", brief(ex.getMessage()));
        }
    }

    private static String sha256(Path path) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return java.util.HexFormat.of().formatHex(digest.digest(Files.readAllBytes(path)));
        } catch (IOException | NoSuchAlgorithmException ex) {
            return "";
        }
    }

    private static String slash(Path relative) {
        return relative.toString().replace('\\', '/');
    }

    private static Long parseSessionId(WorkspaceScope scope) {
        String key = scope.sessionKey();
        if (key == null) {
            return null;
        }
        String digits = key.replaceAll("^[^0-9]*", "").replaceAll("[^0-9].*$", "");
        try {
            return digits.isBlank() ? null : Long.parseLong(digits);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static String brief(String text) {
        if (text == null) {
            return "";
        }
        String flat = text.replace('\r', ' ').replace('\n', ' ').trim();
        return flat.length() <= 200 ? flat : flat.substring(0, 200) + "…";
    }
}
