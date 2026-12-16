package com.agenthub.runtime.application.workspace;

import com.agenthub.runtime.domain.repository.WorkspaceManifestRepository;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceAccessException;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceParentLock;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceErrorTexts;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceRunGuard;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceRenameAliases;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceSandboxFacade;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceScope;
import com.agenthub.runtime.infra.agentscope.builtin.WorkspaceSandbox;
import com.agenthub.runtime.infra.sandbox.WorkspaceLimitsProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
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

    /** 上交回执在会话根 .run 下的保留目录；放在运行临时区，不污染 /workspace/ 列表 */
    private static final String RECEIPT_DIR = ".ah-receipts";
    /** 运行级最近一次成功回执：内存波键也丢失时，按运行键仍能恢复「已成功交过」 */
    private static final String LAST_RECEIPT = "last.receipt";

    private final WorkspaceSandboxFacade facade;
    private final WorkspaceManifestRepository manifests;
    private final WorkspaceParentLock parentLock;
    private final WorkspaceConflictService conflicts;
    private final WorkspaceRenameAliases renameAliases;
    private final WorkspaceLimitsProperties limits;
    /**
     * 本进程内已成功的上交回执：运行键 + 波键 → 文件数。
     *
     * <p>同一运行因事务超时被上层重试时，重复调用要返回与第一次相同的结果，
     * 不能把同一批文件再搬一遍、再标一轮冲突。内存回执只负责快路径；
     * 真正可跨请求 / 跨进程恢复的副本写在会话根 {@code .run/.ah-receipts}，
     * 源临时目录被清理后仍能按「这一运行已成功上交」返回第一次结果。
     */
    private final java.util.concurrent.ConcurrentMap<String, Receipt> receipts =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Spring 装配：父级排队用数据库命名锁，冲突裁决与门面共用清单。
     *
     * @param facade        工作区门面
     * @param manifests     会话文件清单
     * @param parentLock    父级排队锁
     * @param conflicts     同名冲突裁决
     * @param renameAliases 已各自更名文件的落点改写；按写手成员键把上交落到他那份正式文件
     * @param limits        会话总容量与内层等待 / 暂存回收参数
     */
    @Autowired
    public WorkspaceHandoverService(WorkspaceSandboxFacade facade, WorkspaceManifestRepository manifests,
                                    WorkspaceParentLock parentLock, WorkspaceConflictService conflicts,
                                    WorkspaceRenameAliases renameAliases, WorkspaceLimitsProperties limits) {
        this.facade = facade;
        this.manifests = manifests;
        this.parentLock = parentLock;
        this.conflicts = conflicts;
        this.renameAliases = renameAliases == null ? WorkspaceRenameAliases.NONE : renameAliases;
        this.limits = limits == null ? new WorkspaceLimitsProperties() : limits;
    }

    /**
     * 兼容旧装配：不带限额配置，使用默认会话上限与默认等待时间。
     *
     * @param facade        工作区门面
     * @param manifests     会话文件清单
     * @param parentLock    父级排队锁
     * @param conflicts     同名冲突裁决
     * @param renameAliases 已各自更名文件的落点改写
     */
    public WorkspaceHandoverService(WorkspaceSandboxFacade facade, WorkspaceManifestRepository manifests,
                                    WorkspaceParentLock parentLock, WorkspaceConflictService conflicts,
                                    WorkspaceRenameAliases renameAliases) {
        this(facade, manifests, parentLock, conflicts, renameAliases, new WorkspaceLimitsProperties());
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
     * 按本轮结算记录上交：「先停在这里」与正常运行共用。
     *
     * <p>先等内层全部到终态（短窗口只做日志节流，不把长跑内层打成失败），
     * 再读成功结算集合。这样外层不会在内层未终态前先收口，内层未成功的文件也不会被带上。
     *
     * @param root 最外层运行作用域
     * @return 实际上交的文件数；取消 / 中断 / 没有成功结算时返回 0
     */
    public int handoverSettled(WorkspaceScope root) {
        if (root == null || root.chain().isEmpty() || WorkspaceRunJournal.aborted(root)) {
            return 0;
        }
        // 内层合法长跑时继续等，不因 handover-child-wait-ms 短窗口超时就把外层打成失败
        if (!WorkspaceRunJournal.awaitNestedTerminal(root, limits.effectiveHandoverChildWaitMs())) {
            return 0;
        }
        Set<WorkspaceScope> settled = WorkspaceRunJournal.successes(root);
        if (settled.isEmpty()) {
            return 0;
        }
        return handover(root, settled);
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
        // 已取消 / 超时的运行：晚到的上交一律不搬文件；临时目录留给会话关闭回收
        if (WorkspaceRunJournal.aborted(root)) {
            return 0;
        }
        String raw = root.scopedSessionId();
        Path longTerm = facade.longTermSessionRoot(raw);
        String wave = waveKey == null || waveKey.isBlank() ? WorkspaceRunJournal.wave(root) : waveKey;
        // 同一运行 + 同一波重复上交：先查内存，再查会话根下的持久回执；
        // 进程重启 / 内存回执被清后仍返回第一次结果，不重复搬文件、不重复标冲突
        String receiptKey = root.runKey() + "#" + wave;
        Receipt done = receipts.get(receiptKey);
        if (done == null) {
            done = readReceipt(longTerm, root.runKey(), wave);
        }
        if (done != null) {
            receipts.put(receiptKey, done);
            return done.copied();
        }
        // 内层合法长跑时继续等；只有被取消 / 线程中断才不再上交
        if (!WorkspaceRunJournal.awaitNestedTerminal(root, limits.effectiveHandoverChildWaitMs())) {
            return 0;
        }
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
        int copied;
        SessionQuota quota = new SessionQuota(limits.effectiveMaxSessionBytes());
        try (WorkspaceParentLock.Lease ignored = parentLock.acquire(parentKeys)) {
            copied = 0;
            for (WorkspaceScope scope : ordered) {
                copied += handoverOne(scope, longTerm, wave, quota);
            }
        }
        // 历史版本 / 上一次失败可能在会话根留下空的 .run：上交收口时顺手清掉，不把空目录当产物
        pruneEmptyRunDir(longTerm.resolve(WorkspaceSandbox.RUN_DIR));
        Receipt receipt = new Receipt(copied);
        receipts.put(receiptKey, receipt);
        // 只有真的搬了文件才落持久回执；0 文件重算仍是 0，不额外制造 .run
        if (copied > 0) {
            writeReceipt(longTerm, root.runKey(), wave, copied);
        }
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
        // 内层还在跑就继续等终态：文件可能还要往上交，删了就没法收尾
        if (!WorkspaceRunJournal.awaitNestedTerminal(root, limits.effectiveHandoverChildWaitMs())) {
            log.warn("[Agent][workspace] 内层仍在运行，暂不清理临时目录 scope={}", root.chainKey());
            return;
        }
        try {
            String raw = root.scopedSessionId();
            Path sandbox = facade.sandboxRoot(raw);
            Path longTerm = facade.longTermSessionRoot(raw);
            if (!sandbox.equals(longTerm)) {
                Path runParent = sandbox.getParent();
                deleteTree(sandbox);
                /*
                 * 临时目录已收口，本次运行的持久回执也一并清掉：
                 * 再来的重复上交不应在会话根 / .run 留下任何平台内部文件。
                 * 只有最外层沙箱（父目录是 .run）才拥有回执；内层 finish 不得误删外层回执。
                 */
                if (runParent != null
                        && WorkspaceSandbox.RUN_DIR.equals(String.valueOf(runParent.getFileName()))) {
                    deleteRunReceipts(longTerm, root.runKey());
                }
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
     * @param quota    会话总容量累计器；只在内层直接交会话根时累加
     * @return 实际搬出的文件数
     */
    private int handoverOne(WorkspaceScope scope, Path longTerm, String waveKey, SessionQuota quota) {
        // 该线路已失败 / 被取消，或被父级关闭：晚到的上交直接跳过，不再搬文件
        if (WorkspaceRunGuard.rejects(scope.chainKey())) {
            return 0;
        }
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
        // 上次进程崩溃可能留下半截暂存：超过 TTL 的先收尾，再放行本次上交
        reconcileStaging(target);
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
                    copied += handoverDirect(scope, target, item, waveKey, quota);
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
            // 配额这类已经给出明确中文说明的拒绝：原样上抛，不能改写成笼统的「上交失败」
            if (ex instanceof WorkspaceAccessException rejected) {
                throw rejected;
            }
            // 不能吞：清单可能已提交，必须让事务回滚，避免「清单说有、正式文件没有」
            throw new WorkspaceAccessException("工作区上交失败，请稍后重试。");
        }
    }

    /**
     * 收尾父级暂存里超过 TTL 的半截目录。
     *
     * <p>持锁进程崩溃后，暂存目录会留在目标根；下次上交 / 进入会话时先清理，
     * 避免孤儿目录越积越多，也避免把半截文件误当正式产物。
     * 只删名字以 {@code .ah-handover-} 开头且最后修改时间早于 TTL 的目录。
     *
     * @param target 上交目标根（会话根或父沙箱）
     */
    private void reconcileStaging(Path target) {
        if (target == null || !Files.isDirectory(target)) {
            return;
        }
        long ttlMillis = limits.effectiveStagingTtlMinutes() * 60_000L;
        long deadline = System.currentTimeMillis() - ttlMillis;
        try (Stream<Path> children = Files.list(target)) {
            for (Path child : children.toList()) {
                String name = String.valueOf(child.getFileName());
                if (!name.startsWith(".ah-handover-") || !Files.isDirectory(child)) {
                    continue;
                }
                try {
                    if (Files.getLastModifiedTime(child).toMillis() < deadline) {
                        deleteTree(child);
                    }
                } catch (IOException ex) {
                    log.warn("[Agent][workspace] 对账半截暂存失败 cause={}", brief(ex.getMessage()));
                }
            }
        } catch (IOException ex) {
            // 对账是旁路：失败不能挡住本次上交
            log.warn("[Agent][workspace] 扫描半截暂存失败 cause={}", brief(ex.getMessage()));
        }
    }

    /**
     * 直接交到会话根的一份文件：先认出「这是某位写手在改自己那份已更名的正式文件」，
     * 命中就覆盖同一条登记（路径与主键不变）；否则交给冲突裁决写清单，再按决定搬。
     */
    private int handoverDirect(WorkspaceScope scope, Path target, Staged item, String waveKey,
                               SessionQuota quota) throws IOException {
        // 已各自更名：追加应直接改本人正式文件，不能因为换了一轮就新建版本、换主键
        WorkspaceRenameAliases.Landing own = ownFormal(scope, item.logical());
        if (own != null) {
            int updated = overwriteOwnFormal(target, item, own, quota);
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
        // 冲突副本也是会话根上的新文件，同样计入会话总容量
        quota.reserve(target, destination, item.size());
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
    private int overwriteOwnFormal(Path target, Staged item, WorkspaceRenameAliases.Landing own,
                                   SessionQuota quota) throws IOException {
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
        // 覆盖本人正式文件：按新增字节计入会话总容量（同大小替换不额外占额）
        quota.reserve(target, destination, item.size());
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
     *
     * <p>暂存与正式文件在同一目标根内，正常情况下是同盘重命名；但不能假设所有存储都支持
     * 原子替换（网络盘 / 不同卷）。不支持时退回复制再删源，内容先落到目标再移走暂存。
     */
    private static boolean move(Path source, Path destination) throws IOException {
        Files.createDirectories(destination.getParent());
        try {
            Files.move(source, destination, StandardCopyOption.REPLACE_EXISTING);
        } catch (java.nio.file.AtomicMoveNotSupportedException ex) {
            Files.copy(source, destination, StandardCopyOption.REPLACE_EXISTING);
            Files.deleteIfExists(source);
        }
        return true;
    }

    /**
     * 把相对路径解析到目标根内；越界返回 null，不把非法路径写到根外。
     *
     * <p>与门面共用同一套路径闸门：空字节、编码穿越、保留设备名、符号链接越界都由
     * {@link WorkspaceSandbox#resolveUnder} 拦下，这里不再自己拼 {@code target.resolve}。
     */
    private static Path resolve(Path target, String relative) {
        if (relative == null || relative.isBlank()) {
            return null;
        }
        try {
            return WorkspaceSandbox.resolveUnder(target, relative, true);
        } catch (WorkspaceAccessException ex) {
            // 非法路径只跳过这一份，不把整次上交打成失败
            return null;
        }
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

    /**
     * 文本哈希，只用于给回执目录 / 文件名做稳定短键。
     */
    private static String sha256Text(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return java.util.HexFormat.of().formatHex(
                    digest.digest(String.valueOf(text).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            return "";
        }
    }

    /**
     * 持久回执目录：会话根 {@code .run/.ah-receipts/<运行键短哈希>}。
     *
     * <p>放在运行临时区而不是会话根，既不进 {@code /workspace/} 列表，
     * 也能在源临时目录尚未清理时跨进程恢复「这一运行已经成功上交」。
     */
    private static Path receiptRoot(Path longTerm, String runKey) {
        return longTerm.resolve(WorkspaceSandbox.RUN_DIR)
                .resolve(RECEIPT_DIR)
                .resolve(shortHash(runKey));
    }

    /**
     * 单次波键的回执文件。
     */
    private static Path receiptFile(Path longTerm, String runKey, String wave) {
        return receiptRoot(longTerm, runKey).resolve(shortHash(runKey + "#" + wave) + ".receipt");
    }

    private static String shortHash(String value) {
        String hash = sha256Text(value);
        return hash.length() <= 32 ? hash : hash.substring(0, 32);
    }

    /**
     * 读持久回执；文件缺失 / 内容损坏都当作没有回执，让调用方按正常路径重算。
     *
     * <p>先查「运行键 + 波键」的精确回执；如果进程内波键也丢了（重试方只能用
     * {@code runKey#legacy} 占位），再回落到本运行最近一次成功回执。仍有波键时不会误用旧回执，
     * 因此不影响下一轮追问的正常上交。
     */
    private static Receipt readReceipt(Path longTerm, String runKey, String wave) {
        Receipt exact = readReceiptFile(receiptFile(longTerm, runKey, wave));
        if (exact != null) {
            return exact;
        }
        if (wave != null && wave.endsWith("#legacy")) {
            return readReceiptFile(receiptRoot(longTerm, runKey).resolve(LAST_RECEIPT));
        }
        return null;
    }

    /**
     * 读单个回执文件；缺失返回 null，损坏只记日志并让调用方重算。
     */
    private static Receipt readReceiptFile(Path file) {
        try {
            if (!Files.isRegularFile(file)) {
                return null;
            }
            long copied = Long.parseLong(Files.readString(file, StandardCharsets.UTF_8).trim());
            return copied < 0 ? null : new Receipt((int) Math.min(Integer.MAX_VALUE, copied));
        } catch (IOException | NumberFormatException ex) {
            log.warn("[Agent][workspace] 读取上交回执失败 file={} cause={}",
                    file.getFileName(), brief(ex.getMessage()));
            return null;
        }
    }

    /**
     * 落持久回执：同时写精确波键与运行级最近成功。写失败只降级为内存回执，不影响已完成的文件移动。
     */
    private void writeReceipt(Path longTerm, String runKey, String wave, int copied) {
        writeReceiptFile(receiptFile(longTerm, runKey, wave), copied);
        writeReceiptFile(receiptRoot(longTerm, runKey).resolve(LAST_RECEIPT), copied);
    }

    /**
     * 写单个回执文件；失败只记日志。
     */
    private void writeReceiptFile(Path file, int copied) {
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, Integer.toString(copied), StandardCharsets.UTF_8);
        } catch (IOException ex) {
            log.warn("[Agent][workspace] 写入上交回执失败 file={} cause={}",
                    file.getFileName(), brief(ex.getMessage()));
        }
    }

    /**
     * 清理本运行的持久回执；临时目录已经收口，重复上交也不应再留下平台内部文件。
     */
    private static void deleteRunReceipts(Path longTerm, String runKey) {
        Path root = receiptRoot(longTerm, runKey);
        deleteTree(root);
        // 只删空的 .ah-receipts 容器；还有其它运行的回执时保留
        Path parent = root.getParent();
        if (parent == null) {
            return;
        }
        try {
            if (Files.isDirectory(parent)) {
                try (Stream<Path> children = Files.list(parent)) {
                    if (children.findAny().isEmpty()) {
                        Files.deleteIfExists(parent);
                    }
                }
            }
        } catch (IOException ex) {
            log.warn("[Agent][workspace] 清理上交回执目录失败 cause={}", brief(ex.getMessage()));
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
        String flat = WorkspaceErrorTexts.scrub(text).replace('\r', ' ').replace('\n', ' ').trim();
        return flat.length() <= 200 ? flat : flat.substring(0, 200) + "…";
    }

    /**
     * 会话总容量累计器。一次上交里多个文件共用一份已用量，避免每个文件都全盘重扫。
     *
     * <p>只统计会话根正式文件，跳过 {@code .run} / {@code .ah-*} / {@code .history}；
     * 内层临时产物尚未上交，不能先占正式配额。
     */
    private static final class SessionQuota {

        private final long limit;
        private final Map<Path, Long> usedByRoot = new java.util.HashMap<>();

        private SessionQuota(long limit) {
            this.limit = limit;
        }

        /**
         * 预留一份新增字节；超限抛出可读中文错误。
         *
         * @param root        会话根
         * @param destination 实际落点
         * @param incoming    本次文件字节数
         */
        private void reserve(Path root, Path destination, long incoming) {
            long used = usedByRoot.computeIfAbsent(root, SessionQuota::usedBytes);
            long existing = sizeOf(destination);
            long delta = Math.max(0L, incoming - existing);
            long next = used + delta;
            if (next > limit) {
                throw new WorkspaceAccessException("会话工作区空间不足（上限 " + humanBytes(limit)
                        + "），请清理旧文件或拆分后再上交。");
            }
            usedByRoot.put(root, next);
        }

        private static long usedBytes(Path root) {
            if (root == null || !Files.isDirectory(root)) {
                return 0L;
            }
            try (Stream<Path> stream = Files.walk(root)) {
                return stream.filter(Files::isRegularFile)
                        .filter(path -> !WorkspaceSandbox.isReservedRelative(root.relativize(path)))
                        .mapToLong(WorkspaceHandoverService::sizeOf)
                        .sum();
            } catch (IOException ex) {
                // 统计失败按 0 继续，不让旁路统计把上交直接打死；真正的超限由写入侧先挡
                return 0L;
            }
        }
    }

    /** 一次成功上交的回执：重复调用只返回这份文件数。 */
    private record Receipt(int copied) {
    }

    /**
     * 文件字节数；不存在或目录按 0。
     */
    private static long sizeOf(Path path) {
        try {
            return Files.isRegularFile(path) ? Files.size(path) : 0L;
        } catch (IOException ex) {
            return 0L;
        }
    }

    /**
     * 字节数转中文上限说明，不带任何主机路径。
     */
    private static String humanBytes(long bytes) {
        if (bytes >= 1024 * 1024) {
            return (bytes / (1024 * 1024)) + " MB";
        }
        if (bytes >= 1024) {
            return (bytes / 1024) + " KB";
        }
        return bytes + " 字节";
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
