package com.agenthub.runtime.application;

import com.agenthub.runtime.domain.repository.WorkspaceManifestRepository;
import com.agenthub.runtime.domain.service.WorkspaceAccessException;
import com.agenthub.runtime.domain.service.WorkspaceParentLock;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceRenameAliases;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceSandboxFacade;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceScope;
import com.agenthub.runtime.infra.agentscope.builtin.WorkspaceSandbox;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 运行成功后的文件上交。所属域：runtime 的 application。
 *
 * <p>调用时机：整次运行到达终态之后，且只交成功结算的线路 / 成员。
 * 顺序固定为「先拷到父级暂存 → 清单提交 → 替换正式文件 / 冲突副本 → 删除成功临时目录」，
 * 失败 / 超时 / 中断一律不交；临时目录保留给会话关闭清理。
 *
 * <p>本刀补两块：
 * <ul>
 *   <li>同一父级的多个运行按数据库锁排队，一次只完成一个上交；</li>
 *   <li>同名文件交给 {@link WorkspaceConflictService} 裁决：同波同哈希留一份，
 *       同波不同哈希留两份并标冲突，新一轮才覆盖并解除冲突。</li>
 * </ul>
 * 只交本次新建或内容变化的文件；播种基线里哈希未变的文件跳过（大小写按存储约定归并）。
 */
@Service
public class WorkspaceHandoverService {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceHandoverService.class);

    private final WorkspaceSandboxFacade facade;
    private final WorkspaceManifestRepository manifests;
    private final WorkspaceParentLock parentLock;
    private final WorkspaceConflictService conflicts;
    private final WorkspaceRenameAliases renameAliases;

    /**
     * Spring 装配：父级排队用数据库命名锁，冲突裁决与门面共用清单。
     *
     * @param facade        工作区门面
     * @param manifests     会话文件清单
     * @param parentLock    父级排队锁
     * @param conflicts     同名冲突裁决
     * @param renameAliases 已各自更名文件的落点改写；按写手成员键把上交落到他那份正式文件
     */
    @Autowired
    public WorkspaceHandoverService(WorkspaceSandboxFacade facade, WorkspaceManifestRepository manifests,
                                    WorkspaceParentLock parentLock, WorkspaceConflictService conflicts,
                                    WorkspaceRenameAliases renameAliases) {
        this.facade = facade;
        this.manifests = manifests;
        this.parentLock = parentLock;
        this.conflicts = conflicts;
        this.renameAliases = renameAliases == null ? WorkspaceRenameAliases.NONE : renameAliases;
    }

    /**
     * 兼容旧装配：不排队、无跨进程锁，仅供不连数据库的单元测试构造。
     *
     * @param facade    工作区门面
     * @param manifests 会话文件清单
     */
    public WorkspaceHandoverService(WorkspaceSandboxFacade facade, WorkspaceManifestRepository manifests) {
        this(facade, manifests, WorkspaceParentLock.noop(),
                new WorkspaceConflictService(facade, manifests), WorkspaceRenameAliases.NONE);
    }

    /**
     * 兼容旧装配：带锁与冲突裁决，但不改写旧短名落点。
     *
     * @param facade     工作区门面
     * @param manifests  会话文件清单
     * @param parentLock 父级排队锁
     * @param conflicts  同名冲突裁决
     */
    public WorkspaceHandoverService(WorkspaceSandboxFacade facade, WorkspaceManifestRepository manifests,
                                    WorkspaceParentLock parentLock, WorkspaceConflictService conflicts) {
        this(facade, manifests, parentLock, conflicts, WorkspaceRenameAliases.NONE);
    }

    /**
     * 上交一组已结算线路。每个作用域只把「自己的沙箱」交到父级或会话根。
     *
     * @param root    最外层运行作用域
     * @param settled 成功结算的线路 / 成员作用域
     * @return 实际上交的文件数
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public int handover(WorkspaceScope root, Set<WorkspaceScope> settled) {
        return handover(root, settled, WorkspaceRunJournal.wave(root));
    }

    /**
     * 指定并发波键的上交。包可见：只给同包测试模拟同一波的两个根运行；
     * 业务调用方走 {@link #handover(WorkspaceScope, Set)}，不要把它当策略开关。
     *
     * @param root    最外层运行作用域
     * @param settled 成功结算的作用域
     * @param waveKey 并发波键；空值时由日志兜底
     * @return 实际上交的文件数
     */
    int handover(WorkspaceScope root, Set<WorkspaceScope> settled, String waveKey) {
        if (root == null || settled == null || settled.isEmpty()) {
            return 0;
        }
        String raw = root.scopedSessionId();
        Path longTerm = facade.longTermSessionRoot(raw);
        // 内层运行必须先交给父线路，再由父线路交给会话根；按链深倒序，避免父级先收口
        List<WorkspaceScope> ordered = settled.stream()
                .filter(scope -> scope != null && !scope.chain().isEmpty())
                .sorted(Comparator.comparingInt((WorkspaceScope scope) -> scope.chain().size()).reversed())
                .toList();
        if (ordered.isEmpty()) {
            return 0;
        }
        // 同一父级（通常是会话根）的多个运行按父级键排队；多个父级按稳定顺序取锁，避免交叉等待
        Set<String> parentKeys = ordered.stream()
                .map(this::parentKey)
                .filter(key -> key != null && !key.isBlank())
                .collect(Collectors.toCollection(java.util.TreeSet::new));
        String wave = waveKey == null || waveKey.isBlank() ? WorkspaceRunJournal.wave(root) : waveKey;
        int copied;
        try (WorkspaceParentLock.Lease ignored = parentLock.acquire(parentKeys)) {
            copied = 0;
            for (WorkspaceScope scope : ordered) {
                copied += handoverOne(scope, longTerm, wave);
            }
        }
        // 历史版本 / 上一次失败可能在会话根留下空的 .run：上交收口时顺手清掉，不把空目录当产物
        pruneEmptyRunDir(longTerm.resolve(WorkspaceSandbox.RUN_DIR));
        return copied;
    }

    /**
     * 交到会话根时的实际落点。
     *
     * <p>用户选过「两份都保留，分别改名」后，会话根上只剩两个人各自的正式文件名，旧短名被腾空。
     * 写手（本地测试智能体常见）仍把旧短名写死时，按它的成员键找到自己那份正式文件，
     * 这次上交就落到那份文件上；对不上写手时返回原路径，交给新文件 / 冲突的既有规则。
     *
     * <p>成员键取自作用域链上最近的带成员的一层：内层运行本身不带成员键，仍算所属线路的写手。
     *
     * @param scope   产生文件的运行 / 线路
     * @param logical 沙箱里的原相对路径
     * @return 实际落点；不需要改写时与 {@code logical} 相同
     */
    private String landingPath(WorkspaceScope scope, String logical) {
        WorkspaceRenameAliases.Landing landing = ownFormal(scope, logical);
        if (landing == null || landing.path() == null || landing.path().isBlank()) {
            return logical;
        }
        String actual = landing.path().replace('\\', '/');
        if (!actual.equals(logical)) {
            log.info("[Agent][workspace] 旧短名按更名证据改落点 session={} writer={} from={} to={}",
                    scope.sessionKey(), scope.memberKey(), logical, actual);
        }
        return actual;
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
     * 上交单条线路。目标为内层父沙箱时只搬文件；目标为会话根时交给冲突裁决后再搬。
     *
     * @param scope    已成功结算的线路 / 成员作用域
     * @param longTerm 会话长期根
     * @param waveKey  本轮并发波键
     * @return 实际搬出的文件数
     */
    private int handoverOne(WorkspaceScope scope, Path longTerm, String waveKey) {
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
        boolean direct = direct(scope);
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
            Map<String, Staged> moved = new LinkedHashMap<>();
            try (Stream<Path> stream = Files.walk(source)) {
                for (Path path : stream.filter(Files::isRegularFile).toList()) {
                    Path relative = source.relativize(path);
                    if (reserved(relative)) {
                        continue;
                    }
                    String logical = slash(relative);
                    // 已各自更名的旧短名：按写手成员键改落到他那份正式文件，
                    // 会话根不再长出旧短名，也不再对同一个写手报一次同名冲突
                    String landing = direct ? landingPath(scope, logical) : logical;
                    String hash = sha256(path);
                    // 未改动的播种文件不回交；改落点后也要按正式文件名的基线再比一次
                    if (hash.isBlank()
                            || hash.equals(baselineHash(baseline, logical))
                            || (direct && hash.equals(baselineHash(baseline, landing)))) {
                        continue;
                    }
                    Path staged = staging.resolve(slashToFile(landing));
                    Files.createDirectories(staged.getParent());
                    Files.copy(path, staged, StandardCopyOption.REPLACE_EXISTING);
                    // 同一写手既用工具又用命令写同一路径时，按改后的落点归并，只交最后一份内容
                    moved.put(landing, new Staged(landing, hash, Files.size(staged), staged));
                }
            }
            if (moved.isEmpty()) {
                deleteTree(staging);
                return 0;
            }
            // 清单已提交后再替换正式文件；中途失败由事务回滚清单，文件仍留在暂存供人工恢复
            for (Staged item : moved.values()) {
                if (direct) {
                    copied += handoverDirect(scope, target, item, waveKey);
                } else {
                    Path destination = resolve(target, item.logical());
                    if (destination != null && move(item.staged(), destination)) {
                        copied++;
                    }
                }
            }
            deleteTree(staging);
            return copied;
        } catch (IOException | RuntimeException ex) {
            log.warn("[Agent][workspace] 上交失败，保留临时目录 scope={} type={} cause={}",
                    scope.chainKey(), ex.getClass().getSimpleName(), brief(ex.getMessage()));
            if (staging != null) {
                deleteTree(staging);
            }
            // 不能吞：清单可能已提交，必须让事务回滚，避免「清单说有、正式文件没有」
            throw new WorkspaceAccessException("工作区上交失败，请稍后重试。");
        }
    }

    /**
     * 直接交到会话根的一份文件：先认出「这是某位写手在改自己那份已更名的正式文件」，
     * 命中就覆盖同一条登记（路径与主键不变）；否则交给冲突裁决写清单，再按决定搬。
     */
    private int handoverDirect(WorkspaceScope scope, Path target, Staged item, String waveKey) throws IOException {
        // 已各自更名：追加应直接改本人正式文件，不能因为换了一轮就新建版本、换主键
        WorkspaceRenameAliases.Landing own = ownFormal(scope, item.logical());
        if (own != null) {
            int updated = overwriteOwnFormal(target, item, own);
            if (updated >= 0) {
                return updated;
            }
        }
        WorkspaceConflictService.Arrival arrival = conflicts.planArrival(scope, item.logical(),
                item.hash(), item.size(), waveKey);
        if (arrival.kind() == WorkspaceConflictService.Arrival.Kind.KEEP) {
            // 同波同内容已有一份：暂存副本随 staging 一起删掉
            return 0;
        }
        Path destination = resolve(target, arrival.storagePath());
        if (destination == null) {
            log.warn("[Agent][workspace] 上交目标越界，跳过 path={}", arrival.storagePath());
            return 0;
        }
        return move(item.staged(), destination) ? 1 : 0;
    }

    /**
     * 查「这一份是否就是当前写手自己的那份正式文件」。
     *
     * <p>成员键取自作用域链上最近的带成员的一层，模型不可见；对不上成员、或本会话没有
     * 更名证据时返回 {@code null}，调用方回落到既有冲突裁决。
     *
     * @param scope   产生文件的运行 / 线路
     * @param logical 暂存后的逻辑路径（可能已被改到正式名）
     * @return 本人正式文件的落点与清单主键；不适用时 null
     */
    private WorkspaceRenameAliases.Landing ownFormal(WorkspaceScope scope, String logical) {
        WorkspaceScope.Segment writer = scope.writerSegment().orElse(null);
        if (writer == null) {
            return null;
        }
        return renameAliases.landing(scope.sessionKey(), writer.runCode(), writer.memberKey(), logical);
    }

    /**
     * 用这次交上来的整份内容覆盖本人那份正式文件，清单同一条更新大小与哈希。
     *
     * <p>只认「当前 ACTIVE、正式路径就是该主键、逻辑路径与证据一致」的行：
     * 采用一份后短名本身就是正本、旁路副本、已被替代的行都不走这里，仍按既有规则处理。
     * 内容与清单一致时不搬、不写，按「无变化」返回。
     *
     * @param target 会话根
     * @param item   本次暂存的一份
     * @param own    本人正式文件落点
     * @return 实际覆盖的份数（0 或 1）；不适用时 -1，由调用方回落既有规则
     */
    private int overwriteOwnFormal(Path target, Staged item, WorkspaceRenameAliases.Landing own) throws IOException {
        if (own.entryId() == null) {
            return -1;
        }
        com.agenthub.runtime.domain.model.WorkspaceManifestEntry row =
                manifests.findById(own.entryId()).orElse(null);
        // 只覆盖仍占正式路径的那一条；采用一份 / 旁路副本 / 已替代都不在这里处理
        if (row == null || row.getStatus() != com.agenthub.runtime.domain.model.WorkspaceManifestEntry.Status.ACTIVE
                || row.getStoragePath() == null
                || !nameKey(row.getStoragePath()).equals(nameKey(row.getLogicalPath()))
                || !nameKey(row.getLogicalPath()).equals(nameKey(own.path()))) {
            return -1;
        }
        if (item.hash().equals(row.getContentHash())) {
            // 内容与登记一致：不需要搬文件，也不推进任何版本
            return 0;
        }
        Path destination = resolve(target, own.path());
        if (destination == null) {
            log.warn("[Agent][workspace] 正式文件落点越界，跳过 path={}", own.path());
            return -1;
        }
        if (!move(item.staged(), destination)) {
            return -1;
        }
        // 同一条登记：路径、主键、版本、状态都不动，只把大小与哈希换成这次的结果
        manifests.updateContent(row.getId(), item.hash(), item.size());
        log.info("[Agent][workspace] 追加覆盖本人正式文件 session={} path={} entry={}",
                row.getSessionKey(), own.path(), row.getId());
        return 1;
    }

    private static String nameKey(String path) {
        return path == null ? "" : path.replace('\\', '/').trim().toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * 移动到目标；目标父目录按需创建。搬动失败由调用方统一回滚。
     */
    private static boolean move(Path source, Path destination) throws IOException {
        Files.createDirectories(destination.getParent());
        Files.move(source, destination, StandardCopyOption.REPLACE_EXISTING);
        return true;
    }

    /**
     * 把相对路径解析到目标根内；越界返回 null，不把非法路径写到根外。
     */
    private static Path resolve(Path target, String relative) {
        if (relative == null || relative.isBlank()) {
            return null;
        }
        Path resolved = target.resolve(slashToFile(relative)).normalize();
        if (resolved.equals(target) || !resolved.startsWith(target)) {
            return null;
        }
        return resolved;
    }

    /**
     * 直接交会话根的父级锁键；内层运行按父作用域链键排队。
     */
    private String parentKey(WorkspaceScope scope) {
        return direct(scope)
                ? WorkspaceConflictService.sessionLockKey(scope.sessionKey())
                : "scope:" + scope.parent().chainKey();
    }

    /**
     * 是否直接交到会话根：最外层运行，或最外层分出的并行线路。
     */
    private static boolean direct(WorkspaceScope scope) {
        return scope.chain().size() <= 1
                || (scope.chain().size() == 2 && scope.laneIndex() > 0);
    }

    /**
     * 播种基线查哈希。先按精确路径查；查不到再按大小写不敏感归并，
     * 避免 Windows 上「播种 Report.md、本轮写 report.md」被误判为新建文件。
     */
    private static String baselineHash(Map<String, String> baseline, String logical) {
        String exact = baseline.get(logical);
        if (exact != null) {
            return exact;
        }
        for (Map.Entry<String, String> entry : baseline.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(logical)) {
                return entry.getValue();
            }
        }
        return null;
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

    private static String slashToFile(String relative) {
        return relative.replace('/', File.separatorChar);
    }

    private static String brief(String text) {
        if (text == null) {
            return "";
        }
        String flat = text.replace('\r', ' ').replace('\n', ' ').trim();
        return flat.length() <= 200 ? flat : flat.substring(0, 200) + "…";
    }

    /**
     * 暂存并算好哈希的一份候选。
     *
     * @param logical 相对会话根逻辑路径
     * @param hash    内容 SHA-256
     * @param size    字节数
     * @param staged  目标根内的暂存路径
     */
    private record Staged(String logical, String hash, long size, Path staged) {
    }
}
