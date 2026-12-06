package com.agenthub.runtime.application;

import com.agenthub.runtime.domain.model.WorkspaceManifestEntry;
import com.agenthub.runtime.domain.repository.WorkspaceManifestRepository;
import com.agenthub.runtime.domain.service.UserMessageFiles;
import com.agenthub.runtime.domain.service.WorkspaceAccessException;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceFileEntry;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceSandboxFacade;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceScope;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceWriteMode;
import com.agenthub.runtime.infra.agentscope.builtin.WorkspaceSandbox;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * 运行前的沙箱播种。所属域：runtime 的 application。
 *
 * <p>只由平台在运行开始时调用：按本轮用户原话、附件名与会话清单，把「确实需要看见」的文件
 * 整组拷进当前运行沙箱。成员没有回会话根自己翻的入口；模型也拿不到主机路径。
 *
 * <p>边界：只在当前沙箱为空时播种；停等续跑 / 主纠错打回不重新播种。
 * 播种文件哈希记进 {@link WorkspaceRunJournal}，上交时据此跳过未改动文件。
 */
@Service
public class WorkspaceSeedService {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceSeedService.class);

    private final WorkspaceSandboxFacade facade;
    private final WorkspaceManifestRepository manifests;

    /**
     * @param facade    工作区门面（路径校验、限额、目录/容器后端）
     * @param manifests 会话文件清单仓储
     */
    public WorkspaceSeedService(WorkspaceSandboxFacade facade, WorkspaceManifestRepository manifests) {
        this.facade = facade;
        this.manifests = manifests;
    }

    /**
     * 为当前运行播种。调用方必须是运行开始处，且一次运行只调一次。
     *
     * @param scope       当前运行作用域
     * @param hints       用户原话、子任务与附件名拼成的匹配文本；用于只拷相关文件
     * @param attachments 本轮用户上传的非图片文件；可空
     */
    public void seed(WorkspaceScope scope, String hints, List<UserMessageFiles.Draft> attachments) {
        if (scope == null || scope.chain().isEmpty()) {
            return;
        }
        String raw = scope.scopedSessionId();
        Path root = facade.sandboxRoot(raw);
        Path longTerm = facade.longTermSessionRoot(raw);
        if (root.equals(longTerm)) {
            // 没有作用域（老调用）不播种，避免把会话根当成临时沙箱清掉
            return;
        }
        // 同一次运行只播种一次：停等续跑 / 主纠错打回沿用原临时目录，不再从会话根灌一遍
        if (WorkspaceRunJournal.seeded(scope)) {
            return;
        }
        // 运行开始先清本层临时目录：上一次失败留下的半成品不能混进这一次
        clearDirectory(root);
        registerExisting(scope, longTerm);

        Map<String, String> baseline = new LinkedHashMap<>();
        List<WorkspaceManifestEntry> active = manifests.activeBySession(scope.sessionKey());
        Set<String> selected = selectByHints(active, hints);
        // 以同一次成功产出的文件集为单位：选中一个 html，就把同一来源的配套 css/js/资源一起拷
        Set<String> bundles = new LinkedHashSet<>();
        for (WorkspaceManifestEntry entry : active) {
            if (selected.contains(entry.getLogicalPath())) {
                bundles.add(bundleKey(entry));
            }
        }
        for (WorkspaceManifestEntry entry : active) {
            if (!bundles.contains(bundleKey(entry))) {
                continue;
            }
            Path source = longTerm.resolve(entry.getStoragePath()).normalize();
            if (!source.startsWith(longTerm) || !Files.isRegularFile(source)) {
                continue;
            }
            try {
                inject(raw, entry.getStoragePath(), Files.readAllBytes(source), baseline);
            } catch (IOException | WorkspaceAccessException ex) {
                log.warn("[Agent][workspace] 播种文件跳过 path={} cause={}",
                        entry.getLogicalPath(), brief(ex.getMessage()));
            }
        }
        if (attachments != null) {
            for (UserMessageFiles.Draft attachment : attachments) {
                if (attachment == null || attachment.dataUrl() == null) {
                    continue;
                }
                // 附件是本轮输入：只要文件名出现在提示词或任务里就拷，未命中不静默拷到所有线
                if (!mentions(hints, attachment.name())) {
                    continue;
                }
                byte[] body = decode(attachment.dataUrl());
                if (body == null || body.length == 0) {
                    continue;
                }
                inject(raw, attachment.name(), body, baseline);
            }
        }
        WorkspaceRunJournal.baseline(scope, baseline);
        WorkspaceRunJournal.markSeeded(scope);
    }

    /**
     * 为一条并行线路播种：成员上场前，把提示词点名的会话文件与父级已播种的输入
     * （含本轮附件）拷进该线路自己的沙箱。方案在本轮计划确定后才调到这里。
     *
     * <p>只按提示词命中拷贝：对不上就不拷，绝不把无关文件静默灌进每条线。
     * 同一条线只播一次；停等续跑 / 打回沿用原临时目录，不重新从会话根灌。
     *
     * @param lane     线路作用域（laneIndex &gt; 0）
     * @param hints    用户原话 + 成员任务 + 入口素材拼成的匹配文本
     * @param upstream 本成员直接依赖的上游线路；可空。用于依赖满足后把上游产物拷给下游
     */
    public void seedLane(WorkspaceScope lane, String hints, List<WorkspaceScope> upstream) {
        if (lane == null || lane.chain().isEmpty() || lane.laneIndex() <= 0) {
            return;
        }
        try {
            seedLaneInputs(lane, hints);
        } catch (RuntimeException ex) {
            // 播种失败不能让运行直接挂掉：成员照常上场，缺少输入时由它显式说明
            log.warn("[Agent][workspace] 线路播种失败 lane={} cause={}",
                    lane.chainKey(), brief(ex.getMessage()));
        }
        copyUpstream(lane, upstream);
    }

    /**
     * 线路输入播种：来源是会话清单（已成功交付的文件）与父级运行已播种的输入。
     */
    private void seedLaneInputs(WorkspaceScope lane, String hints) {
        if (WorkspaceRunJournal.seeded(lane) || hints == null || hints.isBlank()) {
            return;
        }
        // 续跑 / 打回沿用原临时目录：线路里已有文件就说明这名成员已经动过手，不能再用会话根覆盖
        if (laneHasFiles(lane)) {
            WorkspaceRunJournal.markSeeded(lane);
            return;
        }
        String raw = lane.scopedSessionId();
        Path longTerm = facade.longTermSessionRoot(raw);
        Map<String, String> baseline = new LinkedHashMap<>();
        List<WorkspaceManifestEntry> active = manifests.activeBySession(lane.sessionKey());
        Set<String> selected = selectByHints(active, hints);
        Set<String> bundles = new LinkedHashSet<>();
        for (WorkspaceManifestEntry entry : active) {
            if (selected.contains(entry.getLogicalPath())) {
                bundles.add(bundleKey(entry));
            }
        }
        for (WorkspaceManifestEntry entry : active) {
            if (!bundles.contains(bundleKey(entry))) {
                continue;
            }
            Path source = longTerm.resolve(entry.getStoragePath()).normalize();
            if (!source.startsWith(longTerm) || !Files.isRegularFile(source)) {
                continue;
            }
            try {
                inject(raw, entry.getStoragePath(), Files.readAllBytes(source), baseline);
            } catch (IOException | WorkspaceAccessException ex) {
                log.warn("[Agent][workspace] 线路播种跳过 path={} cause={}",
                        entry.getLogicalPath(), brief(ex.getMessage()));
            }
        }
        copyParentInputs(lane, hints, baseline);
        WorkspaceRunJournal.baseline(lane, baseline);
        WorkspaceRunJournal.markSeeded(lane);
    }

    /**
     * 线路沙箱里是否已经有文件（不看保留区）。用于区分「新线路」与「续跑 / 打回沿用」。
     */
    private boolean laneHasFiles(WorkspaceScope lane) {
        try {
            return !facade.list(lane.scopedSessionId(), 2, 1).isEmpty();
        } catch (RuntimeException ex) {
            // 读不出目录时按「已存在」处理，宁可少播一次也不覆盖成员已写的进度
            return true;
        }
    }

    /**
     * 父级运行在同一轮开始处已播种的输入（用户附件等）里，把线路提示词点名的拷进来。
     * 只扫父级根的第一层文件，不进入 .run 兄弟目录，也不跨线路。
     */
    private void copyParentInputs(WorkspaceScope lane, String hints, Map<String, String> baseline) {
        Path parent;
        try {
            parent = facade.sandboxRoot(lane.parent().scopedSessionId());
        } catch (RuntimeException ex) {
            return;
        }
        if (!Files.isDirectory(parent)) {
            return;
        }
        String raw = lane.scopedSessionId();
        try (Stream<Path> stream = Files.walk(parent, 4)) {
            for (Path path : stream.filter(Files::isRegularFile).toList()) {
                Path relative = parent.relativize(path);
                if (isReservedRelative(relative)) {
                    continue;
                }
                String logical = slash(relative);
                // 提示词没点名的输入不拷；已由清单播种过的同路径也不重复写
                if (!mentions(hints, logical) || baseline.containsKey(logical)) {
                    continue;
                }
                try {
                    inject(raw, logical, Files.readAllBytes(path), baseline);
                } catch (IOException | WorkspaceAccessException ex) {
                    log.warn("[Agent][workspace] 线路继承输入跳过 path={} cause={}",
                            logical, brief(ex.getMessage()));
                }
            }
        } catch (IOException ex) {
            log.warn("[Agent][workspace] 扫描父级输入失败 lane={} cause={}",
                    lane.chainKey(), brief(ex.getMessage()));
        }
    }

    /**
     * 依赖满足后把上游线路的产物拷进下游线路，串行依赖不再靠共享目录暗中传递。
     * 只拷文件，不把上游的临时目录结构带过来；同内容已存在时跳过。
     *
     * @param lane     下游线路
     * @param upstream 直接依赖的上游线路；可空
     */
    private void copyUpstream(WorkspaceScope lane, List<WorkspaceScope> upstream) {
        if (upstream == null || upstream.isEmpty()) {
            return;
        }
        for (WorkspaceScope source : upstream) {
            if (source == null || source.chain().isEmpty()
                    || source.chainKey().equals(lane.chainKey())) {
                continue;
            }
            copyLaneFiles(source, lane);
        }
    }

    /**
     * 单向拷贝一个上游线路沙箱里的普通文件；路径已由门面校验，越界与保留区在这里再挡一道。
     */
    private void copyLaneFiles(WorkspaceScope source, WorkspaceScope target) {
        List<WorkspaceFileEntry> entries;
        try {
            entries = facade.list(source.scopedSessionId(), 6, 200);
        } catch (RuntimeException ex) {
            return;
        }
        long maxBytes = facade.maxFileBytes();
        for (WorkspaceFileEntry entry : entries) {
            String logical = entry.relativePath();
            if (logical == null || logical.isBlank() || logical.startsWith("/") || logical.contains("..")) {
                continue;
            }
            try {
                byte[] body = facade.read(source.scopedSessionId(), logical, maxBytes);
                byte[] current = null;
                try {
                    current = facade.read(target.scopedSessionId(), logical, maxBytes);
                } catch (WorkspaceAccessException ignored) {
                    // 下游还没有这个文件，按新建写入
                }
                if (current != null && Arrays.equals(current, body)) {
                    continue;
                }
                facade.write(target.scopedSessionId(), logical, body, WorkspaceWriteMode.OVERWRITE, 0);
            } catch (WorkspaceAccessException ex) {
                log.warn("[Agent][workspace] 上游产物拷贝跳过 path={} cause={}",
                        logical, brief(ex.getMessage()));
            }
        }
    }

    /**
     * 首次按新规则运行前，把会话根里已经存在的文件补登记进清单；不做物理搬迁。
     *
     * @param scope    当前作用域
     * @param longTerm 会话长期根
     */
    private void registerExisting(WorkspaceScope scope, Path longTerm) {
        if (manifests.hasAny(scope.sessionKey()) || !Files.isDirectory(longTerm)) {
            return;
        }
        try (Stream<Path> stream = Files.walk(longTerm)) {
            stream.filter(Files::isRegularFile)
                    .filter(path -> !isReservedRelative(longTerm.relativize(path)))
                    .forEach(path -> {
                        String relative = slash(longTerm.relativize(path));
                        WorkspaceManifestEntry entry = new WorkspaceManifestEntry();
                        entry.setSessionKey(scope.sessionKey());
                        entry.setSessionId(parseSessionId(scope));
                        entry.setLogicalPath(relative);
                        entry.setStoragePath(relative);
                        entry.setContentHash(hash(path));
                        entry.setSizeBytes(sizeOf(path));
                        entry.setSourceRunKind("LEGACY");
                        entry.setSourceRunCode("");
                        entry.setSourceRunId("");
                        entry.setSourceLane(0);
                        entry.setSourceMember("");
                        entry.setVersion(1);
                        entry.setStatus(WorkspaceManifestEntry.Status.ACTIVE);
                        manifests.insert(entry);
                    });
        } catch (IOException ex) {
            log.warn("[Agent][workspace] 扫描会话已有文件失败 session={} cause={}",
                    scope.sessionKey(), brief(ex.getMessage()));
        }
    }

    /**
     * 把字节写进当前沙箱并记录基线；写入走门面，单文件 / 单沙箱配额同时生效。
     */
    private void inject(String raw, String relative, byte[] body, Map<String, String> baseline) {
        String safeRelative = relative.replace('\\', '/');
        if (safeRelative.startsWith("/") || safeRelative.contains("..")) {
            return;
        }
        facade.write(raw, safeRelative, body, WorkspaceWriteMode.OVERWRITE, 0);
        baseline.put(safeRelative, sha256(body));
    }

    /**
     * 只选中提示词里点名的文件；对不上就不拷，避免把无关文件静默灌进每条线。
     */
    private static Set<String> selectByHints(List<WorkspaceManifestEntry> active, String hints) {
        Set<String> selected = new LinkedHashSet<>();
        if (hints == null || hints.isBlank()) {
            return selected;
        }
        for (WorkspaceManifestEntry entry : active) {
            if (mentions(hints, entry.getLogicalPath()) || mentions(hints, fileNameOf(entry.getLogicalPath()))) {
                selected.add(entry.getLogicalPath());
            }
        }
        return selected;
    }

    /**
     * 文件名 / 逻辑路径是否出现在提示词里。忽略大小写，支持中文名。
     */
    private static boolean mentions(String hints, String name) {
        if (hints == null || name == null || name.isBlank()) {
            return false;
        }
        String haystack = hints.toLowerCase(Locale.ROOT);
        String needle = name.toLowerCase(Locale.ROOT);
        if (haystack.contains(needle)) {
            return true;
        }
        // Windows / 前端可能带目录，只按最后一段再比一次
        String tail = fileNameOf(needle);
        return !tail.isBlank() && haystack.contains(tail);
    }

    /**
     * 同一次产出的文件集键：来源运行 + 线路 + 成员。
     *
     * <p>不按目录拆：一次产出常把 html 与配套 css / js / 资源放在不同子目录，
     * 只拷中点名的 html 会留下打不开的页面。升级前遗留文件没有来源信息，退回按目录分组。
     */
    private static String bundleKey(WorkspaceManifestEntry entry) {
        String kind = entry.getSourceRunKind() == null ? "" : entry.getSourceRunKind();
        if ("LEGACY".equalsIgnoreCase(kind)) {
            return kind + "|" + directoryOf(entry.getLogicalPath());
        }
        return kind + "|" + entry.getSourceRunCode() + "|" + entry.getSourceRunId()
                + "|" + entry.getSourceLane() + "|" + entry.getSourceMember();
    }

    private static String directoryOf(String logicalPath) {
        int slash = logicalPath == null ? -1 : logicalPath.lastIndexOf('/');
        return slash < 0 ? "" : logicalPath.substring(0, slash);
    }

    private static String fileNameOf(String path) {
        if (path == null) {
            return "";
        }
        String normalized = path.replace('\\', '/');
        int slash = normalized.lastIndexOf('/');
        return slash < 0 ? normalized : normalized.substring(slash + 1);
    }

    /**
     * 平台保留区不登记、不播种；并行线路目录也算保留区，父级扫描不能把它当输入。
     */
    private static boolean isReservedRelative(Path relative) {
        return WorkspaceSandbox.isReservedRelative(relative);
    }

    private static void clearDirectory(Path root) {
        if (!Files.isDirectory(root)) {
            return;
        }
        try (Stream<Path> stream = Files.walk(root)) {
            List<Path> paths = new ArrayList<>(stream.sorted((a, b) -> b.getNameCount() - a.getNameCount()).toList());
            for (Path path : paths) {
                if (!path.equals(root)) {
                    Files.deleteIfExists(path);
                }
            }
        } catch (IOException ex) {
            log.warn("[Agent][workspace] 清理临时沙箱失败 cause={}", brief(ex.getMessage()));
        }
    }

    private static byte[] decode(String dataUrl) {
        int at = dataUrl.indexOf(";base64,");
        if (at < 0) {
            return null;
        }
        try {
            return Base64.getDecoder().decode(dataUrl.substring(at + ";base64,".length()));
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static String sha256(byte[] body) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return java.util.HexFormat.of().formatHex(digest.digest(body));
        } catch (NoSuchAlgorithmException ex) {
            return "";
        }
    }

    private static String hash(Path path) {
        try {
            return sha256(Files.readAllBytes(path));
        } catch (IOException ex) {
            return "";
        }
    }

    private static long sizeOf(Path path) {
        try {
            return Files.size(path);
        } catch (IOException ex) {
            return 0L;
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
