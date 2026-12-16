package com.agenthub.runtime.application.workspace;

import com.agenthub.runtime.domain.model.WorkspaceManifestEntry;
import com.agenthub.runtime.domain.repository.WorkspaceManifestRepository;
import com.agenthub.runtime.domain.service.UserMessageFiles;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceAccessException;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceFileEntry;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceSandboxFacade;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceScope;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceWriteMode;
import com.agenthub.runtime.infra.agentscope.builtin.WorkspaceSandbox;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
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
    private final WorkspaceMemberNames memberNames;
    private final WorkspaceRenameAliasResolver renameAliases;

    /**
     * Spring 装配：显示名用于识别「各自更名」后的正式文件，让下一轮仍能被旧短名命中；
     * 同一份证据还用于按成员身份只把本人那份正式文件交给对应写手。
     *
     * @param facade       工作区门面（路径校验、限额、目录/容器后端）
     * @param manifests    会话文件清单仓储
     * @param memberNames  成员显示名解析，只用于把新文件名反推回原短名
     * @param renameAliases 更名证据；按成员键区分两个人各自的正式文件
     */
    @Autowired
    public WorkspaceSeedService(WorkspaceSandboxFacade facade, WorkspaceManifestRepository manifests,
                                WorkspaceMemberNames memberNames, WorkspaceRenameAliasResolver renameAliases) {
        this.facade = facade;
        this.manifests = manifests;
        this.memberNames = memberNames == null ? WorkspaceMemberNames.NONE : memberNames;
        this.renameAliases = renameAliases == null
                ? new WorkspaceRenameAliasResolver(manifests, this.memberNames) : renameAliases;
    }

    /**
     * 兼容旧装配：不解析成员显示名，仅按新文件名本身命中。仅供不连数据库的旧单测构造。
     *
     * @param facade    工作区门面
     * @param manifests 会话文件清单仓储
     */
    public WorkspaceSeedService(WorkspaceSandboxFacade facade, WorkspaceManifestRepository manifests) {
        this(facade, manifests, WorkspaceMemberNames.NONE);
    }

    /**
     * 兼容旧装配：带显示名，更名证据按同一份清单与显示名自建。
     *
     * @param facade      工作区门面
     * @param manifests   会话文件清单仓储
     * @param memberNames 成员显示名解析
     */
    public WorkspaceSeedService(WorkspaceSandboxFacade facade, WorkspaceManifestRepository manifests,
                                WorkspaceMemberNames memberNames) {
        this(facade, manifests, memberNames,
                new WorkspaceRenameAliasResolver(manifests, memberNames));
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
        // 冲突路径不得当成唯一正本播种；这里只记日志，真正的过滤在 activeBySession 已排除 CONFLICT
        warnConflicts(scope.sessionKey(), hints);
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
            Path source;
            try {
                source = facade.resolveStoredPath(raw, entry.getStoragePath());
            } catch (WorkspaceAccessException ex) {
                log.warn("[Agent][workspace] 播种路径不合法，跳过 path={}", entry.getLogicalPath());
                continue;
            }
            if (!Files.isRegularFile(source) || sizeOf(source) > facade.maxFileBytes()) {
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
        // 冲突路径在这条线路上也不能冒充唯一正本：清单播种与父级扫描都按它过滤
        Set<String> conflictKeys = conflictKeys(lane.sessionKey());
        warnConflicts(lane.sessionKey(), hints);
        try {
            seedLaneInputs(lane, hints, conflictKeys);
        } catch (RuntimeException ex) {
            // 播种失败不能让运行直接挂掉：成员照常上场，缺少输入时由它显式说明
            log.warn("[Agent][workspace] 线路播种失败 lane={} cause={}",
                    lane.chainKey(), brief(ex.getMessage()));
        }
        copyUpstream(lane, upstream, conflictKeys);
    }

    /**
     * 线路输入播种：来源是会话清单（已成功交付的文件）与父级运行已播种的输入。
     */
    private void seedLaneInputs(WorkspaceScope lane, String hints, Set<String> conflictKeys) {
        if (WorkspaceRunJournal.seeded(lane) || hints == null || hints.isBlank()) {
            return;
        }
        // 续跑 / 打回沿用原临时目录：线路里已有文件就说明这名成员已经动过手，不能再用会话根覆盖
        if (laneHasFiles(lane)) {
            WorkspaceRunJournal.markSeeded(lane);
            return;
        }
        String raw = lane.scopedSessionId();
        Map<String, String> baseline = new LinkedHashMap<>();
        List<WorkspaceManifestEntry> active = manifests.activeBySession(lane.sessionKey());
        // 已各自更名：只把本人那份正式文件交给这位写手，别把另一位写手的正式文件也灌进来
        Map<String, String> owners = renamedOwners(lane.sessionKey());
        String writer = lane.memberKey();
        Set<String> selected = selectByHints(active, hints);
        Set<String> bundles = new LinkedHashSet<>();
        for (WorkspaceManifestEntry entry : active) {
            if (!selected.contains(entry.getLogicalPath())) {
                continue;
            }
            // 别人那份正式文件不属于本写手的输入：命中旧短名也不能拷进来
            if (ownedByOther(owners, writer, entry.getLogicalPath())) {
                continue;
            }
            bundles.add(bundleKey(entry));
        }
        for (WorkspaceManifestEntry entry : active) {
            if (!bundles.contains(bundleKey(entry))) {
                continue;
            }
            Path source;
            try {
                source = facade.resolveStoredPath(raw, entry.getStoragePath());
            } catch (WorkspaceAccessException ex) {
                log.warn("[Agent][workspace] 线路播种路径不合法，跳过 path={}", entry.getLogicalPath());
                continue;
            }
            if (!Files.isRegularFile(source) || sizeOf(source) > facade.maxFileBytes()) {
                continue;
            }
            try {
                inject(raw, entry.getStoragePath(), Files.readAllBytes(source), baseline);
            } catch (IOException | WorkspaceAccessException ex) {
                log.warn("[Agent][workspace] 线路播种跳过 path={} cause={}",
                        entry.getLogicalPath(), brief(ex.getMessage()));
            }
        }
        copyParentInputs(lane, hints, baseline, conflictKeys, owners, writer);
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
     *
     * <p>父级根上可能有两位写手各自的正式文件（已各自更名）；这里按成员键只拷本人那份，
     * 不能因为提示词还写着旧短名就把别人的正式文件也拷进来。
     */
    private void copyParentInputs(WorkspaceScope lane, String hints, Map<String, String> baseline,
                                  Set<String> conflictKeys, Map<String, String> owners, String writer) {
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
                // 冲突路径在解除前不能从父级物理文件里挑一份当唯一正本
                if (conflictKeys.contains(nameKey(logical))) {
                    log.info("[Agent][workspace] 冲突路径不继承未解除的父级副本 path={}", logical);
                    continue;
                }
                // 父级根上另一位写手的正式文件不是本写手的输入
                if (ownedByOther(owners, writer, logical)) {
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
    private void copyUpstream(WorkspaceScope lane, List<WorkspaceScope> upstream, Set<String> conflictKeys) {
        if (upstream == null || upstream.isEmpty()) {
            return;
        }
        for (WorkspaceScope source : upstream) {
            if (source == null || source.chain().isEmpty()
                    || source.chainKey().equals(lane.chainKey())) {
                continue;
            }
            copyLaneFiles(source, lane, conflictKeys);
        }
    }

    /**
     * 单向拷贝一个上游线路沙箱里的普通文件；路径已由门面校验，越界与保留区在这里再挡一道。
     */
    private void copyLaneFiles(WorkspaceScope source, WorkspaceScope target, Set<String> conflictKeys) {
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
            // 单文件超限 / 大小未知的条目不整包读进堆
            if (entry.size() < 0 || entry.size() > maxBytes) {
                continue;
            }
            // 会话里该路径仍冲突：上游这一份也不能被下游当成唯一正本
            if (conflictKeys.contains(nameKey(logical))) {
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
     * 当前处于冲突的逻辑路径集合（大小写不敏感）。播种与上游拷贝都按它拦截。
     */
    private Set<String> conflictKeys(String sessionKey) {
        Set<String> keys = new LinkedHashSet<>();
        for (WorkspaceManifestEntry entry : manifests.conflictsBySession(sessionKey)) {
            keys.add(nameKey(entry.getLogicalPath()));
        }
        return keys;
    }

    /**
     * 本会话「已各自更名」的正式文件归属：正式文件路径 → 该写手的成员键。
     *
     * <p>只收能反推出旧短名、且旧短名已被腾空的行（与历史产物行展示名同一份证据）。
     * 成员键为空的行不进表：对不上写手时按普通输入处理，不能凭空认领。
     */
    private Map<String, String> renamedOwners(String sessionKey) {
        Map<String, String> owners = new LinkedHashMap<>();
        for (WorkspaceConflictService.ResolvedRename rename : renameAliases.renames(sessionKey)) {
            String member = rename.memberKey() == null ? "" : rename.memberKey().trim();
            if (!member.isEmpty() && rename.toPath() != null && !rename.toPath().isBlank()) {
                owners.put(nameKey(rename.toPath()), member);
            }
        }
        return owners;
    }

    /**
     * 这份正式文件是不是另一位写手的：是则本写手不该把它当输入。
     *
     * <p>本写手成员键为空（单 Agent / 没有成员身份的运行）时不拦：那些运行没有「各自更名」，
     * 按原口径把命中的文件都播进去。
     *
     * @param owners     正式文件路径 → 归属成员键
     * @param writer     本线路成员键
     * @param logicalPath 候选文件逻辑路径
     * @return true 表示属于别人、应跳过
     */
    private static boolean ownedByOther(Map<String, String> owners, String writer, String logicalPath) {
        String member = writer == null ? "" : writer.trim();
        if (member.isEmpty() || owners.isEmpty()) {
            return false;
        }
        String owner = owners.get(nameKey(logicalPath));
        return owner != null && !owner.equals(member);
    }

    /**
     * 提示词点名了冲突路径时留一条可排查日志；不把候选内容悄悄塞给模型。
     */
    private void warnConflicts(String sessionKey, String hints) {
        if (hints == null || hints.isBlank()) {
            return;
        }
        for (WorkspaceManifestEntry entry : manifests.conflictsBySession(sessionKey)) {
            String path = entry.getLogicalPath();
            if (mentions(hints, path) || mentions(hints, fileNameOf(path))) {
                log.info("[Agent][workspace] 冲突未解除，跳过该路径播种 path={}", path);
            }
        }
    }

    /**
     * 逻辑路径大小写归一；与清单库列的 CI 排序保持同一口径。
     */
    private static String nameKey(String logicalPath) {
        return logicalPath == null ? "" : logicalPath.replace('\\', '/').toLowerCase(Locale.ROOT);
    }

    /**
     * 首次按新规则运行前，把会话根里已经存在的文件补登记进清单；不做物理搬迁。
     *
     * @param scope    当前作用域
     * @param longTerm 会话长期根
     */
    private void registerExisting(WorkspaceScope scope, Path longTerm) {
        if (!Files.isDirectory(longTerm)) {
            return;
        }
        // 不再用「清单为空才扫」：升级过程中可能已有部分行，漏登记的旧文件仍要补；
        // 已登记过的逻辑路径（含 SUPERSEDED）跳过，避免每次运行重复插入。
        Set<String> known = new LinkedHashSet<>();
        for (WorkspaceManifestEntry entry : manifests.allBySession(scope.sessionKey())) {
            if (entry.getLogicalPath() != null) {
                known.add(nameKey(entry.getLogicalPath()));
            }
        }
        try (Stream<Path> stream = Files.walk(longTerm)) {
            stream.filter(Files::isRegularFile)
                    .filter(path -> !isReservedRelative(longTerm.relativize(path)))
                    .forEach(path -> {
                        String relative = slash(longTerm.relativize(path));
                        if (!known.add(nameKey(relative))) {
                            return;
                        }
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
     *
     * <p>「各自更名」之后清单里只剩新文件名，而下一轮的提示词 / 会话前文往往还写着
     * 原短名。这里按同一套显示名规则把新名反推回原短名，让两个正式文件仍能被命中；
     * 不会重新播种已腾空的旧短名，因为清单里根本没有那一行。
     */
    private Set<String> selectByHints(List<WorkspaceManifestEntry> active, String hints) {
        Set<String> selected = new LinkedHashSet<>();
        if (hints == null || hints.isBlank()) {
            return selected;
        }
        // 同一次选择里同一成员只解析一次显示名，避免逐行重复查方案候选
        Map<String, String> nameCache = new HashMap<>();
        for (WorkspaceManifestEntry entry : active) {
            if (mentionsEntry(entry, hints, nameCache)) {
                selected.add(entry.getLogicalPath());
            }
        }
        return selected;
    }

    /**
     * 逻辑路径、末段文件名或「各自更名」前的原短名被提示词命中。
     *
     * @param entry     清单行
     * @param hints     用户原话 + 成员任务等命中文本
     * @param nameCache 本次选择内的显示名缓存
     * @return true 表示这一份与提示词有关
     */
    private boolean mentionsEntry(WorkspaceManifestEntry entry, String hints, Map<String, String> nameCache) {
        String path = entry.getLogicalPath();
        if (mentions(hints, path) || mentions(hints, fileNameOf(path))) {
            return true;
        }
        String displayName = nameCache.computeIfAbsent(memberKeyOf(entry),
                key -> memberNames.displayName(entry.getSourceRunKind(), entry.getSourceRunCode(),
                        entry.getSourceMember()));
        String original = WorkspaceConflictService.originalLogicalPath(path, displayName);
        return original != null && mentions(hints, original);
    }

    /**
     * 显示名缓存键：运行类型 + 运行编码 + 成员键。
     *
     * @param entry 清单行
     * @return 同一来源成员稳定相同的键
     */
    private static String memberKeyOf(WorkspaceManifestEntry entry) {
        return entry.getSourceRunKind() + "|" + entry.getSourceRunCode() + "|" + entry.getSourceMember();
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
