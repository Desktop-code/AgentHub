package com.agenthub.runtime.application.workspace;

import com.agenthub.common.error.BizException;
import com.agenthub.common.error.ErrorCode;
import com.agenthub.runtime.domain.model.WorkspaceManifestEntry;
import com.agenthub.runtime.domain.model.WorkspaceRunKind;
import com.agenthub.runtime.domain.repository.WorkspaceManifestRepository;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceAccessException;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceParentLock;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceSandboxFacade;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceScope;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 同一父级下同名文件的冲突裁决。所属域：runtime 的 application。
 *
 * <p>上游只通过 {@link #planArrival} 拿「这一份该落正式路径还是旁路副本」，
 * 物理搬运仍由 {@code WorkspaceHandoverService} 在目标根内完成；本类不碰运行临时目录。
 *
 * <p>分界（硬性）：
 * <ul>
 *   <li>同一波（{@code source_wave} 相同）：同名同哈希保留一份；同名不同哈希两份都留，
 *       标记 {@code CONFLICT}，后到者不得覆盖先到的正式文件；</li>
 *   <li>后一轮（新的 {@code source_wave}）：新结果覆盖并解除冲突，旧候选全部转
 *       {@code SUPERSEDED}，不提供时光机；</li>
 *   <li>同名按大小写不敏感归并：库列使用 {@code utf8mb4_general_ci}，与 Windows 存储约定一致，
 *       不让 {@code Report.md} 与 {@code report.md} 漏判成两个无关路径。</li>
 * </ul>
 *
 * <p>冲突解除后，被选中的候选成为唯一 {@code ACTIVE}，该路径才重新可播种。
 */
@Service
public class WorkspaceConflictService {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceConflictService.class);

    /** 冲突副本在会话根下的旁路目录；前缀命中平台保留区，不向模型 / 前端暴露 */
    static final String CONFLICT_DIR = ".ah-conflict";

    /** 「各自更名」兜底后缀：显示名缺失时落成 {@code -第N份}，反推原短名时也要认。 */
    private static final java.util.regex.Pattern ORDINAL_SUFFIX =
            java.util.regex.Pattern.compile("^(.*)-第\\d+份(-\\d+)?$");

    /** 撞名时追加的版本号后缀（{@code -2}、{@code -3}）；反推原短名时先去它再认显示名。 */
    private static final java.util.regex.Pattern VERSION_SUFFIX =
            java.util.regex.Pattern.compile("^(.+)-(\\d+)$");

    private final WorkspaceSandboxFacade facade;
    private final WorkspaceManifestRepository manifests;
    private final WorkspaceParentLock parentLock;
    private final WorkspaceMemberNames memberNames;
    private final WorkspaceRenameAliasResolver renameAliases;

    /**
     * Spring 装配：与上交共用父级排队锁，冲突裁决的清单更新和文件搬动都受同一把锁保护。
     *
     * @param facade        工作区门面；冲突副本提升正本时用它解析已校验的宿主路径
     * @param manifests     会话文件清单
     * @param parentLock    与上交共用的父级排队锁，避免用户指定正本时与并发上交交错
     * @param memberNames   来源成员的显示名解析；只用于选项卡文案与「各自更名」的文件名
     * @param renameAliases 更名证据；历史产物行展示名与后续写入落点共用同一份口径
     */
    @Autowired
    public WorkspaceConflictService(WorkspaceSandboxFacade facade, WorkspaceManifestRepository manifests,
                                    WorkspaceParentLock parentLock, WorkspaceMemberNames memberNames,
                                    WorkspaceRenameAliasResolver renameAliases) {
        this.facade = facade;
        this.manifests = manifests;
        this.parentLock = parentLock;
        this.memberNames = memberNames == null ? WorkspaceMemberNames.NONE : memberNames;
        this.renameAliases = renameAliases == null
                ? new WorkspaceRenameAliasResolver(manifests, this.memberNames) : renameAliases;
    }

    /**
     * 兼容旧装配：不排队、不解析显示名，仅供不连数据库的单元测试构造。
     *
     * @param facade    工作区门面
     * @param manifests 会话文件清单
     */
    public WorkspaceConflictService(WorkspaceSandboxFacade facade, WorkspaceManifestRepository manifests) {
        this(facade, manifests, WorkspaceParentLock.noop(), WorkspaceMemberNames.NONE,
                new WorkspaceRenameAliasResolver(manifests, WorkspaceMemberNames.NONE));
    }

    /**
     * 兼容旧装配：带锁但不解析显示名。
     *
     * @param facade     工作区门面
     * @param manifests  会话文件清单
     * @param parentLock 父级排队锁
     */
    public WorkspaceConflictService(WorkspaceSandboxFacade facade, WorkspaceManifestRepository manifests,
                                    WorkspaceParentLock parentLock) {
        this(facade, manifests, parentLock, WorkspaceMemberNames.NONE,
                new WorkspaceRenameAliasResolver(manifests, WorkspaceMemberNames.NONE));
    }

    /**
     * 兼容旧装配：带锁、带显示名，无外部更名证据源时按本类清单自建一份。
     *
     * @param facade      工作区门面
     * @param manifests   会话文件清单
     * @param parentLock  父级排队锁
     * @param memberNames 成员显示名解析
     */
    public WorkspaceConflictService(WorkspaceSandboxFacade facade, WorkspaceManifestRepository manifests,
                                    WorkspaceParentLock parentLock, WorkspaceMemberNames memberNames) {
        this(facade, manifests, parentLock, memberNames,
                new WorkspaceRenameAliasResolver(manifests, memberNames));
    }

    /**
     * 决定本次上交的一份文件如何落盘。只写清单，不搬文件。
     *
     * @param scope       产生文件的运行 / 线路
     * @param logical     相对会话根的逻辑路径
     * @param hash        内容 SHA-256
     * @param size        字节数
     * @param waveKey     本轮并发波稳定键
     * @return 落盘决定；{@code KEEP} 表示已有同内容，暂存副本可直接丢弃
     */
    public Arrival planArrival(WorkspaceScope scope, String logical, String hash, long size, String waveKey) {
        String sessionKey = scope.sessionKey();
        List<WorkspaceManifestEntry> current = currentOf(sessionKey, logical);
        if (current.isEmpty()) {
            return commitActive(scope, logical, canonicalLogical(current, logical), hash, size, waveKey);
        }
        boolean sameWave = current.stream().anyMatch(entry -> waveKey.equals(entry.getSourceWave()));
        boolean sameHash = current.stream().anyMatch(entry -> hash.equals(entry.getContentHash()));
        if (sameWave && sameHash) {
            // 同一波里另一个运行已经交过同一份内容：保留一份，不新增版本、不报冲突
            return Arrival.keep();
        }
        if (sameWave) {
            // 同一波不同内容：先到的那份继续占正式路径，后到的进旁路副本并标冲突
            return createConflict(scope, logical, hash, size, waveKey, current);
        }
        // 新的一轮：新的成功结果覆盖旧正本，同时解除该路径此前的冲突
        return commitActive(scope, canonicalLogical(current, logical), canonicalLogical(current, logical),
                hash, size, waveKey);
    }

    /**
     * 列出某会话仍需用户裁决的冲突组。每组按逻辑路径归并，候选带来源标签。
     *
     * @param sessionKey 归一化会话键
     * @return 冲突组；没有时为空表
     */
    public List<ConflictGroup> conflicts(String sessionKey) {
        List<WorkspaceManifestEntry> current = manifests.currentBySession(sessionKey);
        if (current.isEmpty()) {
            return List.of();
        }
        Map<String, List<WorkspaceManifestEntry>> groups = new LinkedHashMap<>();
        for (WorkspaceManifestEntry entry : current) {
            groups.computeIfAbsent(nameKey(entry.getLogicalPath()), key -> new ArrayList<>()).add(entry);
        }
        WorkspaceScope scope = rootScope(sessionKey);
        List<ConflictGroup> result = new ArrayList<>();
        for (List<WorkspaceManifestEntry> rows : groups.values()) {
            boolean conflicted = rows.stream()
                    .anyMatch(entry -> entry.getStatus() == WorkspaceManifestEntry.Status.CONFLICT);
            if (!conflicted) {
                continue;
            }
            rows.sort((left, right) -> Long.compare(
                    left.getId() == null ? 0L : left.getId(), right.getId() == null ? 0L : right.getId()));
            String displayPath = canonicalLogical(rows, rows.get(0).getLogicalPath());
            // 显示名先按运行类型 + 主键 + 路由键解析；解析不到时退回不含编码的中性来源文案
            Map<Long, String> displayNames = new LinkedHashMap<>();
            for (WorkspaceManifestEntry row : rows) {
                displayNames.put(row.getId(), memberNames.displayName(
                        row.getSourceRunKind(), row.getSourceRunCode(), row.getSourceMember()));
            }
            List<String> renameNames = keepBothNames(sessionKey, displayPath, rows, displayNames, scope);
            List<Candidate> candidates = new ArrayList<>();
            for (int index = 0; index < rows.size(); index++) {
                WorkspaceManifestEntry row = rows.get(index);
                candidates.add(candidate(row, displayNames.get(row.getId()), renameNames.get(index)));
            }
            result.add(new ConflictGroup(displayPath, candidates));
        }
        return result;
    }

    /**
     * 已按「两份都保留，分别改名」落盘的文件映射。
     *
     * <p>只列当前 ACTIVE、且能反推出一个「已腾空的旧短名」的行：例如
     * {@code 周末市集方案-家庭类文案写手.md} 反推回 {@code 周末市集方案.md}。
     * 前端据此把历史产物行的展示名刷新成改名后的正式名，并继续按清单主键下载。
     *
     * <p>旧短名重新被写入（无论是 ACTIVE 还是同波冲突的 CONFLICT 行）后，这条映射就不再返回：
     * 那是新一轮产物，不能再套上一轮的改名。
     *
     * <p>证据由 {@link WorkspaceRenameAliasResolver} 统一计算，与后续写入的落点改写共用一份口径，
     * 避免「历史行显示正式名、下一笔写入又落回短名」两套说法。
     *
     * @param sessionKey 归一化会话键
     * @return 旧短名 → 新正式名映射；没有时为空表
     */
    public List<ResolvedRename> resolvedRenames(String sessionKey) {
        return renameAliases.renames(sessionKey);
    }

    /**
     * 反推「各自更名」前的原短路径：主干以 {@code -<成员显示名>} 或 {@code -第N份} 结尾时，
     * 去掉该后缀并保留父级目录与扩展名；撞名追加的 {@code -2}、{@code -3} 一并去掉。
     *
     * <p>只做字符串反推，不查磁盘、不碰清单；播种命中与已改名产物行识别共用这一份口径。
     *
     * @param logicalPath 改名后的逻辑路径
     * @param displayName 该行的成员显示名；可空
     * @return 原短逻辑路径；看不出改名痕迹时 null
     */
    static String originalLogicalPath(String logicalPath, String displayName) {
        String path = logicalPath == null ? "" : logicalPath.replace('\\', '/');
        int slash = path.lastIndexOf('/');
        String dir = slash >= 0 ? path.substring(0, slash + 1) : "";
        String fileName = slash >= 0 ? path.substring(slash + 1) : path;
        int dot = fileName.lastIndexOf('.');
        String stem = dot > 0 ? fileName.substring(0, dot) : fileName;
        String extension = dot > 0 ? fileName.substring(dot) : "";
        if (stem.isEmpty()) {
            return null;
        }
        String suffix = sanitizeSegment(displayName);
        if (!suffix.isEmpty()) {
            // 正常形状是「原主干-显示名」；撞名时版本号追加在显示名之后（原主干-显示名-2）
            String marker = "-" + suffix;
            String base = stem;
            if (!base.endsWith(marker)) {
                java.util.regex.Matcher version = VERSION_SUFFIX.matcher(stem);
                if (version.matches()) {
                    base = version.group(1);
                }
            }
            if (base.endsWith(marker)) {
                String prefix = base.substring(0, base.length() - marker.length());
                // 只去掉显示名与撞名版本号，原主干里本来就有的数字（如「报告-2024」）要留着
                if (!prefix.isEmpty()) {
                    return dir + prefix + extension;
                }
            }
        }
        // 显示名缺失的历史改名为「第N份」；只认明确的份数后缀，不猜其它连字符
        java.util.regex.Matcher ordinal = ORDINAL_SUFFIX.matcher(stem);
        if (ordinal.matches()) {
            return dir + ordinal.group(1) + extension;
        }
        return null;
    }

    /**
     * 会话根作用域：列表阶段的「新名是否已被占用」检查也走同一套已校验路径解析。
     *
     * @param sessionKey 归一化会话键
     * @return 只带会话键的根作用域
     */
    private static WorkspaceScope rootScope(String sessionKey) {
        return WorkspaceScope.root(sessionKey, sessionKey, WorkspaceRunKind.AGENT, "", "");
    }

    /**
     * 用户明确指定一份候选为正本。所属事务提交后，该路径恢复为可播种的唯一正本。
     *
     * <p>先拿父级排队锁，确保不会与同一会话的并发上交交错；旁路副本在目标根内
     * 原子地提升到正式路径，失败时清单更新随事务回滚。
     *
     * @param scope       会话根作用域（只用会话键与原始标识）
     * @param logicalPath 冲突组展示路径
     * @param candidateId 选中的清单主键
     * @throws BizException 文件当前没有冲突、候选不属于该组，或候选已被替代
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void resolveSelection(WorkspaceScope scope, String logicalPath, Long candidateId) {
        if (scope == null || candidateId == null || logicalPath == null || logicalPath.isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "请选择要作为正本的那一份文件。");
        }
        String sessionKey = scope.sessionKey();
        try (WorkspaceParentLock.Lease ignored = parentLock.acquire(Set.of(sessionLockKey(sessionKey)))) {
            List<WorkspaceManifestEntry> group = currentOf(sessionKey, logicalPath);
            WorkspaceManifestEntry chosen = group.stream()
                    .filter(entry -> candidateId.equals(entry.getId()))
                    .findFirst()
                    .orElseThrow(() -> new BizException(ErrorCode.BAD_REQUEST,
                            "该候选不属于这个文件，请刷新后重试。"));
            if (chosen.getStatus() == WorkspaceManifestEntry.Status.SUPERSEDED) {
                throw new BizException(ErrorCode.BAD_REQUEST, "这份候选已被替代，请刷新后重新选择。");
            }
            if (group.size() <= 1 && chosen.getStatus() == WorkspaceManifestEntry.Status.ACTIVE) {
                // 已经只剩这一份正本：重复点击按成功处理，不制造无意义的新版本
                return;
            }
            Path source = resolveStored(scope, chosen.getStoragePath());
            Path target = resolveStored(scope, chosen.getLogicalPath());
            if (!Files.isRegularFile(source)) {
                throw new BizException(ErrorCode.BAD_REQUEST, "候选文件已不存在，请刷新后重新选择。");
            }
            // 清单先落：被选中的那份提升为 ACTIVE，其余候选退出正本
            for (WorkspaceManifestEntry entry : group) {
                if (!entry.getId().equals(chosen.getId())) {
                    manifests.updateStatus(entry.getId(), WorkspaceManifestEntry.Status.SUPERSEDED);
                }
            }
            manifests.updateStoragePath(chosen.getId(), chosen.getLogicalPath(),
                    WorkspaceManifestEntry.Status.ACTIVE);
            // 旁路副本才需要搬运；已经在正式路径上的候选保持原地
            if (!source.equals(target)) {
                try {
                    Files.createDirectories(target.getParent());
                    Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException ex) {
                    log.warn("[Agent][workspace] 冲突候选提升正本失败 session={} candidate={} cause={}",
                            sessionKey, candidateId, ex.getClass().getSimpleName());
                    throw new WorkspaceAccessException("冲突文件提升为正本失败，请稍后重试。");
                }
            }
        }
    }

    /**
     * 用户选择「两份都保留，分别改名」：把冲突组里的每一份都搬到父级下的新文件名，
     * 成为互不覆盖的正式文件；原短名不再留任何一份当正本。
     *
     * <p>不新开存储、不改上交排队与父级锁：仍复用同一把会话根锁、同一张清单、
     * 同一套已校验路径解析。父级目录不变，只改文件名；下一轮播种会看到两个不同文件名。
     *
     * @param scope       会话根作用域（只用会话键与原始标识）
     * @param logicalPath 冲突组展示路径
     * @throws BizException 文件当前没有冲突，或候选文件已不存在
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void resolveKeepBoth(WorkspaceScope scope, String logicalPath) {
        if (scope == null || logicalPath == null || logicalPath.isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "请选择要分别改名的冲突文件。");
        }
        String sessionKey = scope.sessionKey();
        try (WorkspaceParentLock.Lease ignored = parentLock.acquire(Set.of(sessionLockKey(sessionKey)))) {
            List<WorkspaceManifestEntry> group = currentOf(sessionKey, logicalPath);
            boolean conflicted = group.stream()
                    .anyMatch(entry -> entry.getStatus() == WorkspaceManifestEntry.Status.CONFLICT);
            if (group.size() < 2 || !conflicted) {
                throw new BizException(ErrorCode.BAD_REQUEST, "该文件当前没有冲突，请刷新后重试。");
            }
            List<WorkspaceManifestEntry> ordered = new ArrayList<>(group);
            ordered.sort((left, right) -> Long.compare(
                    left.getId() == null ? 0L : left.getId(), right.getId() == null ? 0L : right.getId()));
            String displayPath = canonicalLogical(ordered, ordered.get(0).getLogicalPath());
            Map<Long, String> displayNames = new LinkedHashMap<>();
            for (WorkspaceManifestEntry row : ordered) {
                displayNames.put(row.getId(), memberNames.displayName(
                        row.getSourceRunKind(), row.getSourceRunCode(), row.getSourceMember()));
            }
            // 新名与列表展示共用同一套规则；真搬之前再按当前磁盘与清单复核一次，避免覆盖别的文件
            List<String> renameNames = keepBothNames(sessionKey, displayPath, ordered, displayNames, scope);
            List<Path[]> plan = new ArrayList<>();
            for (int index = 0; index < ordered.size(); index++) {
                WorkspaceManifestEntry row = ordered.get(index);
                Path source = resolveStored(scope, row.getStoragePath());
                Path target = resolveStored(scope, renameNames.get(index));
                if (!Files.isRegularFile(source)) {
                    throw new BizException(ErrorCode.BAD_REQUEST, "有一份冲突文件已不存在，请刷新后重试。");
                }
                if (!source.equals(target)) {
                    plan.add(new Path[]{source, target});
                }
            }
            /*
             * 清单先落：每一份都成为新文件名下的 ACTIVE，原短名不再有任何当前行。
             * 随后的物理搬动若失败，事务回滚清单，并把已搬的文件尽量搬回原位。
             */
            for (int index = 0; index < ordered.size(); index++) {
                manifests.updatePaths(ordered.get(index).getId(), renameNames.get(index),
                        renameNames.get(index), WorkspaceManifestEntry.Status.ACTIVE);
            }
            List<Path[]> moved = new ArrayList<>();
            try {
                for (Path[] move : plan) {
                    Files.createDirectories(move[1].getParent());
                    // 不带 REPLACE_EXISTING：新名撞上已有文件时必须失败，绝不静默覆盖
                    Files.move(move[0], move[1]);
                    moved.add(move);
                }
            } catch (IOException ex) {
                rollbackMoves(moved);
                log.warn("[Agent][workspace] 冲突文件分别改名失败 session={} path={} cause={}",
                        sessionKey, displayPath, ex.getClass().getSimpleName());
                throw new WorkspaceAccessException("冲突文件改名失败，请稍后重试。");
            }
            log.info("[Agent][workspace] 冲突文件分别改名 session={} path={} names={}",
                    sessionKey, displayPath, renameNames);
        }
    }

    /**
     * 半途失败时把已经搬走的文件搬回原位；只做尽力而为，失败只记日志。
     *
     * @param moved 已完成的「原位置 → 新位置」对
     */
    private static void rollbackMoves(List<Path[]> moved) {
        for (int index = moved.size() - 1; index >= 0; index--) {
            Path[] pair = moved.get(index);
            try {
                if (Files.exists(pair[1]) && !Files.exists(pair[0])) {
                    Files.createDirectories(pair[0].getParent());
                    Files.move(pair[1], pair[0]);
                }
            } catch (IOException ex) {
                log.warn("[Agent][workspace] 冲突改名回滚未完成 target={} cause={}",
                        pair[1].getFileName(), ex.getClass().getSimpleName());
            }
        }
    }

    /**
     * 同一波冲突：保留先到的正式文件，后来者落到旁路副本并标 {@code CONFLICT}。
     */
    private Arrival createConflict(WorkspaceScope scope, String logical, String hash, long size,
                                   String waveKey, List<WorkspaceManifestEntry> current) {
        int version = nextVersion(scope.sessionKey(), logical, current);
        for (WorkspaceManifestEntry entry : current) {
            if (entry.getStatus() == WorkspaceManifestEntry.Status.ACTIVE) {
                manifests.updateStatus(entry.getId(), WorkspaceManifestEntry.Status.CONFLICT);
            }
        }
        // 逻辑路径统一沿用组内已经在正式路径上的大小写，避免 Windows / Linux 上同一逻辑路径
        // 因候选各自大小写不同而出现两份正式文件；旁路存储名仍按本次到达名落盘
        String canonical = canonicalLogical(current, logical);
        String storage = CONFLICT_DIR + "/v" + version + "/" + logical;
        WorkspaceManifestEntry entry = newEntry(scope, canonical, storage, hash, size, waveKey, version,
                WorkspaceManifestEntry.Status.CONFLICT);
        manifests.insert(entry);
        log.info("[Agent][workspace] 同名冲突保留两份 session={} path={} version={}",
                scope.sessionKey(), logical, version);
        return Arrival.conflict(logical, storage);
    }

    /**
     * 落一份新的当前正本。后一轮覆盖与首个版本共用这里；版本在原有基础上 +1。
     */
    private Arrival commitActive(WorkspaceScope scope, String logical, String canonicalLogical,
                                 String hash, long size, String waveKey) {
        int version = nextVersion(scope.sessionKey(), canonicalLogical, currentOf(scope.sessionKey(), logical));
        // 新的一轮若正处冲突，先把全部候选退出正本，再落新的 ACTIVE
        for (WorkspaceManifestEntry entry : currentOf(scope.sessionKey(), logical)) {
            if (entry.getStatus() != WorkspaceManifestEntry.Status.SUPERSEDED) {
                manifests.updateStatus(entry.getId(), WorkspaceManifestEntry.Status.SUPERSEDED);
            }
        }
        WorkspaceManifestEntry entry = newEntry(scope, canonicalLogical, canonicalLogical, hash, size, waveKey,
                version, WorkspaceManifestEntry.Status.ACTIVE);
        manifests.insert(entry);
        return Arrival.canonical(canonicalLogical);
    }

    /**
     * 组内当前行（ACTIVE + CONFLICT），按大小写不敏感的逻辑路径过滤。
     */
    private List<WorkspaceManifestEntry> currentOf(String sessionKey, String logical) {
        String key = nameKey(logical);
        return manifests.currentBySession(sessionKey).stream()
                .filter(entry -> key.equals(nameKey(entry.getLogicalPath())))
                .toList();
    }

    /**
     * 正式路径名：优先沿用组内已经在正式路径上的那一份，避免同组大小写来回跳。
     */
    private static String canonicalLogical(List<WorkspaceManifestEntry> current, String incoming) {
        for (WorkspaceManifestEntry entry : current) {
            String storage = entry.getStoragePath();
            if (storage != null && storage.equals(entry.getLogicalPath())) {
                return entry.getLogicalPath();
            }
        }
        return current.isEmpty() ? incoming : current.get(0).getLogicalPath();
    }

    /**
     * 版本号：同组现有最大版本 +1；大小写不同的历史行也参与取大。
     */
    private int nextVersion(String sessionKey, String logical, List<WorkspaceManifestEntry> current) {
        int max = manifests.maxVersion(sessionKey, logical);
        for (WorkspaceManifestEntry entry : current) {
            max = Math.max(max, entry.getVersion());
        }
        return max + 1;
    }

    /**
     * 组装一行新清单，来源与波次一次写全。
     */
    private static WorkspaceManifestEntry newEntry(WorkspaceScope scope, String logical, String storage,
                                                   String hash, long size, String waveKey, int version,
                                                   WorkspaceManifestEntry.Status status) {
        WorkspaceManifestEntry entry = new WorkspaceManifestEntry();
        entry.setSessionKey(scope.sessionKey());
        entry.setSessionId(parseSessionId(scope));
        entry.setLogicalPath(logical);
        entry.setStoragePath(storage);
        entry.setContentHash(hash);
        entry.setSizeBytes(size);
        entry.setSourceRunKind(scope.kind() == null ? "AGENT" : scope.kind().name());
        entry.setSourceRunCode(scope.runCode());
        entry.setSourceRunId(scope.runId());
        entry.setSourceLane(scope.laneIndex());
        entry.setSourceMember(scope.memberKey());
        entry.setSourceWave(waveKey == null ? "" : waveKey);
        entry.setVersion(version);
        entry.setStatus(status);
        return entry;
    }

    /**
     * 冲突候选视图：只给用户看短名、显示名与中性来源，不给旁路存储名或内部编码。
     *
     * @param entry        清单行
     * @param displayName  解析到的成员显示名；未解析到时为 null
     * @param keepBothName 「分别改名」时这一份将落到的展示路径
     */
    private static Candidate candidate(WorkspaceManifestEntry entry, String displayName, String keepBothName) {
        String hash = entry.getContentHash() == null ? "" : entry.getContentHash();
        return new Candidate(entry.getId(), entry.getLogicalPath(), entry.getSizeBytes(),
                sourceLabel(entry), hash.length() <= 8 ? hash : hash.substring(0, 8),
                displayName, keepBothName);
    }

    /**
     * 候选来源标签：只写运行类型与第几份，不含方案主键、线路号、路由键或成员编码。
     *
     * <p>有显示名时前端优先用显示名；这里只作「解析不到成员」时的中性退路。
     */
    private static String sourceLabel(WorkspaceManifestEntry entry) {
        String raw = entry.getSourceRunKind() == null ? "" : entry.getSourceRunKind().toUpperCase(Locale.ROOT);
        String kind = switch (raw) {
            case "PLAN" -> "方案";
            case "WORKFLOW" -> "工作流";
            case "AGENT" -> "Agent";
            case "LEGACY" -> "历史文件";
            default -> "运行";
        };
        // 版本号只在本组内区分第几份，不暴露旁路目录名
        return kind + " · 第 " + Math.max(1, entry.getVersion()) + " 份";
    }

    /**
     * 「两份都保留」的目标文件名：成员显示名接在原短名主干后；取不到显示名时用第 N 份。
     *
     * <p>同名 / 同大小写归并；与清单里其它路径或磁盘已有文件撞名时追加 {@code -2}、{@code -3}，
     * 绝不覆盖。返回值与候选一一对应，顺序与列表一致。
     *
     * @param sessionKey  会话键
     * @param logicalPath 原逻辑路径（决定父级目录、主干与扩展名）
     * @param rows        冲突组当前行，已按到达顺序排列
     * @param displayNames 清单主键 → 成员显示名
     * @param scope       会话根作用域，用于已校验的磁盘存在性检查
     * @return 与 rows 对齐的新逻辑路径
     */
    private List<String> keepBothNames(String sessionKey, String logicalPath, List<WorkspaceManifestEntry> rows,
                                       Map<Long, String> displayNames, WorkspaceScope scope) {
        String selfKey = nameKey(logicalPath);
        Set<String> taken = new HashSet<>();
        for (WorkspaceManifestEntry entry : manifests.allBySession(sessionKey)) {
            String key = nameKey(entry.getLogicalPath());
            // 原短名本身不占位：这些行马上都要改名迁走
            if (!key.equals(selfKey)) {
                taken.add(key);
            }
        }
        List<String> names = new ArrayList<>();
        int ordinal = 1;
        for (WorkspaceManifestEntry row : rows) {
            String stem = renameStem(logicalPath, displayNames.get(row.getId()), ordinal);
            String extension = extensionOf(logicalPath);
            String logical = stem + extension;
            int bump = 2;
            while (taken.contains(nameKey(logical)) || existsOnDisk(scope, logical)) {
                logical = stem + "-" + bump + extension;
                bump++;
            }
            taken.add(nameKey(logical));
            names.add(logical);
            ordinal++;
        }
        return names;
    }

    /**
     * 文件名主干：保留原父级目录与扩展名，只在最后一段的主干后接成员显示名。
     *
     * @param logicalPath 原逻辑路径
     * @param displayName 成员显示名；可空
     * @param ordinal     组内序号，用于显示名缺失时兜底
     * @return 不含扩展名的逻辑路径主干
     */
    private static String renameStem(String logicalPath, String displayName, int ordinal) {
        String path = logicalPath == null ? "" : logicalPath.replace('\\', '/');
        int slash = path.lastIndexOf('/');
        String dir = slash >= 0 ? path.substring(0, slash + 1) : "";
        String fileName = slash >= 0 ? path.substring(slash + 1) : path;
        int dot = fileName.lastIndexOf('.');
        String stem = dot > 0 ? fileName.substring(0, dot) : fileName;
        String suffix = sanitizeSegment(displayName);
        if (suffix.isEmpty()) {
            suffix = "第" + ordinal + "份";
        }
        return dir + stem + "-" + suffix;
    }

    /**
     * @param logicalPath 逻辑路径
     * @return 含点扩展名；没有扩展名时为空串
     */
    private static String extensionOf(String logicalPath) {
        String path = logicalPath == null ? "" : logicalPath.replace('\\', '/');
        int slash = path.lastIndexOf('/');
        String fileName = slash >= 0 ? path.substring(slash + 1) : path;
        int dot = fileName.lastIndexOf('.');
        return dot > 0 ? fileName.substring(dot) : "";
    }

    /**
     * 文件名片段清洗：去掉 Windows / Linux 都不允许的字符与控制字符，压空白、去尾部点，
     * 并限制长度，避免超过常见文件系统上限。
     *
     * @param raw 成员显示名
     * @return 可安全用于文件名的片段；全被清掉时为空串
     */
    static String sanitizeSegment(String raw) {
        String value = raw == null ? "" : raw
                .replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "")
                .replaceAll("\\s+", " ")
                .trim();
        // 末尾的点和空格在 Windows 上会被静默截断，先清掉
        value = value.replaceAll("[. ]+$", "");
        if (value.length() > 40) {
            value = value.substring(0, 40).trim();
        }
        return value;
    }

    /**
     * 新文件名是否已经被磁盘上的普通文件占用；沙箱不可用时按未占用处理（真搬时仍会失败）。
     */
    private boolean existsOnDisk(WorkspaceScope scope, String logical) {
        try {
            return Files.exists(resolveStored(scope, logical));
        } catch (RuntimeException ex) {
            return false;
        }
    }

    /**
     * 冲突副本 / 正式路径解析：仍走沙箱门面的 canonicalPath 前缀校验，只允许平台服务调用。
     */
    private Path resolveStored(WorkspaceScope scope, String storagePath) {
        if (storagePath == null || storagePath.isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "文件存储位置缺失，请刷新后重试。");
        }
        try {
            return facade.resolveStoredPath(scope.scopedSessionId(), storagePath);
        } catch (WorkspaceAccessException ex) {
            throw new BizException(ErrorCode.BAD_REQUEST, ex.getMessage());
        }
    }

    /**
     * 与上交排队共用的父级锁键：同一会话根。
     */
    static String sessionLockKey(String sessionKey) {
        return "session:" + sessionKey;
    }

    /**
     * 路径大小写归一：库列已是 CI 排序，这里再统一一次，CPU 侧分组与测试替身同口径。
     */
    private static String nameKey(String logicalPath) {
        return logicalPath == null ? "" : logicalPath.replace('\\', '/').toLowerCase(Locale.ROOT);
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

    /**
     * 落盘决定。
     *
     * @param kind       KEEP / CANONICAL / CONFLICT
     * @param logicalPath 正式路径或候选逻辑路径
     * @param storagePath 相对会话根的存储位置（正式路径或旁路副本）
     */
    public record Arrival(Kind kind, String logicalPath, String storagePath) {

        /**
         * 已有同内容，丢弃暂存副本。
         */
        public static Arrival keep() {
            return new Arrival(Kind.KEEP, "", "");
        }

        /**
         * 落到正式路径。
         */
        public static Arrival canonical(String logicalPath) {
            return new Arrival(Kind.CANONICAL, logicalPath, logicalPath);
        }

        /**
         * 落到旁路副本，正式路径保持先到的那一份。
         */
        public static Arrival conflict(String logicalPath, String storagePath) {
            return new Arrival(Kind.CONFLICT, logicalPath, storagePath);
        }

        /**
         * 落盘方式。
         */
        public enum Kind {
            /** 保留现有，不搬 */
            KEEP,
            /** 搬为正式正本 */
            CANONICAL,
            /** 搬为旁路冲突副本 */
            CONFLICT
        }
    }

    /**
     * 一个逻辑路径的冲突组。
     *
     * @param logicalPath 展示用短路径
     * @param candidates  候选，按到达顺序
     */
    public record ConflictGroup(String logicalPath, List<Candidate> candidates) {
    }

    /**
     * 冲突候选。
     *
     * @param id          清单主键，用户指定正本时回传
     * @param fileName    展示用短路径
     * @param size        字节数
     * @param sourceLabel 不含内部编码的中性来源文案（解析不到成员时的退路）
     * @param hashBrief   内容哈希前 8 位，便于肉眼区分
     * @param displayName 成员显示名，例如「家庭类文案写手」；未解析到时为 null
     * @param keepBothName 「分别改名」时这一份的目标逻辑路径
     */
    public record Candidate(Long id, String fileName, long size, String sourceLabel, String hashBrief,
                            String displayName, String keepBothName) {
    }

    /**
     * 「各自更名」后的一份正式文件：旧短名、新正式名与清单主键。
     *
     * @param fromPath    改名前的短逻辑路径（历史产物行上显示的名字）
     * @param toPath      改名后的正式逻辑路径（与磁盘、回执一致）
     * @param entryId     清单主键；下载仍按它精确取这一份
     * @param size        字节数，用于和历史产物行对齐
     * @param displayName 成员显示名；可空
     * @param memberKey   该行的来源成员键；后续写入按它认写手，空表示对不上写手
     * @param runCode     该行的运行编码（方案 / Agent 主键）；多套方案同名时用它取精确的一份
     */
    public record ResolvedRename(String fromPath, String toPath, Long entryId, long size, String displayName,
                                 String memberKey, String runCode) {
    }
}
