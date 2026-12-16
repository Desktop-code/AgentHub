package com.agenthub.runtime.application.workspace;

import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.agent.domain.model.MaCandidate;
import com.agenthub.agent.domain.repository.AgentDefRepository;
import com.agenthub.agent.domain.repository.MaDefRepository;
import com.agenthub.common.error.BizException;
import com.agenthub.runtime.application.TrialAccess;
import com.agenthub.runtime.domain.model.WorkspaceManifestEntry;
import com.agenthub.runtime.domain.model.WorkspaceRunKind;
import com.agenthub.runtime.domain.repository.WorkspaceManifestRepository;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceParentLock;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceSandboxFacade;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceScope;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceWriteMode;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceWriteResult;
import com.agenthub.runtime.infra.agentscope.builtin.WorkspaceFileTool;
import com.agenthub.runtime.infra.agentscope.builtin.WorkspaceSandbox;
import com.agenthub.runtime.infra.sandbox.DefaultWorkspaceSandboxFacade;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 同一父级多运行上交排队与同名冲突裁决。所属域：runtime 的 application 测试。
 *
 * <p>不连数据库、不起 Spring：清单用内存替身，父级锁在排队用例里用带计数的门面替身，
 * 其余用例走空锁。只覆盖本刀口径：同波同哈希保留一份、同波异哈希留两份并标冲突、
 * 冲突期不播种、新一轮覆盖解除、用户指定解除、未改播种不回交、大小写不敏感归并。
 */
class WorkspaceMultiRunConflictTest {

    private static final String SESSION_KEY = "trial-100";

    @TempDir
    Path tempDir;

    private WorkspaceSandbox sandbox;
    private WorkspaceSandboxFacade facade;
    private InMemoryManifestRepository manifests;
    private final List<WorkspaceScope> started = new ArrayList<>();

    /**
     * 每个用例独立随机根与内存清单，避免跨用例残留。
     */
    @BeforeEach
    void setUp() {
        sandbox = new WorkspaceSandbox(tempDir.toString());
        facade = DefaultWorkspaceSandboxFacade.directoryOnly(sandbox);
        manifests = new InMemoryManifestRepository();
    }

    /**
     * 结束本用例启动过的运行记录，避免静态表跨用例影响。
     */
    @AfterEach
    void tearDown() {
        for (WorkspaceScope scope : started) {
            WorkspaceRunJournal.end(scope);
        }
        started.clear();
    }

    /**
     * 同一波两个运行交同名同内容：只保留一份正本，不产生冲突态。
     */
    @Test
    void sameWaveSameHashKeepsSingleCanonical() {
        WorkspaceScope first = root("1");
        WorkspaceScope second = root("2");
        begin(first, "wave-same");
        begin(second, "wave-same");
        write(first, "report.md", "same");
        write(second, "report.md", "same");
        WorkspaceHandoverService handover = handover(WorkspaceParentLock.noop());

        handover.handover(first, Set.of(first), "wave-same");
        handover.handover(second, Set.of(second), "wave-same");

        assertEquals("same", readLongTerm("report.md"));
        assertEquals(1, manifests.allBySession(SESSION_KEY).size());
        assertTrue(conflictGroups().isEmpty());
        assertEquals(WorkspaceManifestEntry.Status.ACTIVE,
                manifests.activeByPath(SESSION_KEY, "report.md").orElseThrow().getStatus());
    }

    /**
     * 同一波两个运行交同名异内容：先到者占正式路径，后到者进旁路副本并标冲突。
     */
    @Test
    void sameWaveDifferentHashKeepsBothAndMarksConflict() {
        WorkspaceScope first = root("1");
        WorkspaceScope second = root("2");
        begin(first, "wave-diff");
        begin(second, "wave-diff");
        write(first, "report.md", "first");
        write(second, "report.md", "second");
        WorkspaceHandoverService handover = handover(WorkspaceParentLock.noop());

        handover.handover(first, Set.of(first), "wave-diff");
        handover.handover(second, Set.of(second), "wave-diff");

        // 正式正本不被后到者静默替换
        assertEquals("first", readLongTerm("report.md"));
        assertEquals(2, manifests.currentBySession(SESSION_KEY).size());
        assertTrue(manifests.currentBySession(SESSION_KEY).stream()
                .allMatch(entry -> entry.getStatus() == WorkspaceManifestEntry.Status.CONFLICT));
        WorkspaceConflictService.ConflictGroup group = onlyConflictGroup();
        assertEquals(2, group.candidates().size());
        assertNotEquals(group.candidates().get(0).id(), group.candidates().get(1).id());
        // 旁路副本真实存在，内容属于后到者；前端拿不到这个存储名
        assertTrue(Files.isDirectory(longTerm().resolve(".ah-conflict")));
    }

    /**
     * 同一父级并发上交必须串行：锁替身记录最大并发数，不能出现两笔同时进临界区。
     */
    @Test
    void parentHandoverIsSerializedByLock() throws Exception {
        CountingLock lock = new CountingLock(120);
        WorkspaceHandoverService handover = handover(lock);
        WorkspaceScope first = root("1");
        WorkspaceScope second = root("2");
        begin(first, "wave-queue");
        begin(second, "wave-queue");
        write(first, "first.md", "first");
        write(second, "second.md", "second");

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CyclicBarrier start = new CyclicBarrier(2);
            Future<?> one = pool.submit(() -> {
                start.await();
                return handover.handover(first, Set.of(first), "wave-queue");
            });
            Future<?> two = pool.submit(() -> {
                start.await();
                return handover.handover(second, Set.of(second), "wave-queue");
            });
            one.get(5, TimeUnit.SECONDS);
            two.get(5, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertEquals(1, lock.maxConcurrent.get(), "同一父级上交必须排队，不能并发进入临界区");
        assertEquals("first", readLongTerm("first.md"));
        assertEquals("second", readLongTerm("second.md"));
    }

    /**
     * 冲突解除前，冲突路径不能作为唯一正本播种给新运行。
     */
    @Test
    void conflictPathIsNotSeededAsCanonical() {
        seedConflict();
        WorkspaceScope next = root("3");
        begin(next, "wave-seed");
        new WorkspaceSeedService(facade, manifests).seed(next, "看看 report.md", null);

        assertFalse(Files.exists(sandbox.sessionRoot(next.scopedSessionId()).resolve("report.md")),
                "冲突未解除时不能把任何一份偷偷当成唯一正本");
    }

    /**
     * 后一轮追问成功上交同一路径：覆盖并解除冲突，新结果成为可播种正本。
     */
    @Test
    void nextWaveHandoverClearsConflictAndBecomesCanonical() throws Exception {
        seedConflict();
        WorkspaceScope followUp = root("3");
        begin(followUp, "wave-follow-up");
        write(followUp, "report.md", "third");
        handover(WorkspaceParentLock.noop()).handover(followUp, Set.of(followUp), "wave-follow-up");

        assertEquals("third", readLongTerm("report.md"));
        assertTrue(conflictGroups().isEmpty());
        assertEquals(WorkspaceManifestEntry.Status.ACTIVE,
                manifests.activeByPath(SESSION_KEY, "report.md").orElseThrow().getStatus());

        // 解除后新运行又能从会话根播种到这份正本
        WorkspaceScope seeded = root("4");
        begin(seeded, "wave-seed-after");
        new WorkspaceSeedService(facade, manifests).seed(seeded, "继续改 report.md", null);
        assertEquals("third", new String(Files.readAllBytes(
                sandbox.sessionRoot(seeded.scopedSessionId()).resolve("report.md")), StandardCharsets.UTF_8));
    }

    /**
     * 用户明确指定一份候选：被指定者成为正本，其余退出正本，冲突解除。
     */
    @Test
    void userSelectionPromotesChosenCandidateAndClearsConflict() throws Exception {
        seedConflict();
        onlyConflictGroup();
        Long sidecarId = manifests.conflictsBySession(SESSION_KEY).stream()
                .filter(entry -> entry.getStoragePath() != null
                        && entry.getStoragePath().startsWith(".ah-conflict/"))
                .map(WorkspaceManifestEntry::getId)
                .findFirst()
                .orElseThrow();

        new WorkspaceConflictService(facade, manifests).resolveSelection(root("1"), "report.md", sidecarId);

        assertEquals("second", readLongTerm("report.md"));
        assertTrue(conflictGroups().isEmpty());
        assertEquals(WorkspaceManifestEntry.Status.ACTIVE,
                manifests.findById(sidecarId).orElseThrow().getStatus());
        assertEquals(1, manifests.activeBySession(SESSION_KEY).size());

        // 解除后该路径恢复可播种，新运行拿到的是被指定的那一份
        WorkspaceScope next = root("5");
        begin(next, "wave-after-selection");
        new WorkspaceSeedService(facade, manifests).seed(next, "继续改 report.md", null);
        assertEquals("second", new String(Files.readAllBytes(
                sandbox.sessionRoot(next.scopedSessionId()).resolve("report.md")), StandardCharsets.UTF_8));
    }

    /**
     * 未改动的播种文件不回交：两条运行各带同一份未改文件也不会误报冲突。
     */
    @Test
    void unchangedSeededFileIsNotHandedOver() {
        WorkspaceScope first = root("1");
        WorkspaceScope second = root("2");
        begin(first, "wave-baseline");
        begin(second, "wave-baseline");
        Map<String, String> baseline = Map.of("seed.css", sha256("same"));
        WorkspaceRunJournal.baseline(first, baseline);
        WorkspaceRunJournal.baseline(second, baseline);
        write(first, "seed.css", "same");
        write(second, "seed.css", "same");
        WorkspaceHandoverService handover = handover(WorkspaceParentLock.noop());

        handover.handover(first, Set.of(first), "wave-baseline");
        handover.handover(second, Set.of(second), "wave-baseline");

        assertFalse(Files.exists(longTerm().resolve("seed.css")));
        assertFalse(manifests.hasAny(SESSION_KEY));
        assertTrue(conflictGroups().isEmpty());
    }

    /**
     * 大小写不敏感归并：仅大小写不同的同名文件也必须判成同一逻辑路径，不能漏报冲突。
     */
    @Test
    void caseOnlyDifferentNamesStillConflict() {
        WorkspaceScope first = root("1");
        WorkspaceScope second = root("2");
        begin(first, "wave-case");
        begin(second, "wave-case");
        write(first, "Report.md", "upper");
        write(second, "report.md", "lower");
        WorkspaceHandoverService handover = handover(WorkspaceParentLock.noop());

        handover.handover(first, Set.of(first), "wave-case");
        handover.handover(second, Set.of(second), "wave-case");

        assertEquals("upper", readLongTerm("Report.md"));
        assertEquals(2, onlyConflictGroup().candidates().size());
    }

    /**
     * 冲突候选下载仍先验归属：跨会话主键拒绝，本会话旁路副本可下载且文件名只给短名。
     */
    @Test
    void conflictCandidateDownloadChecksOwnershipAndKeepsShortName() {
        seedConflict();
        Long sidecarId = manifests.conflictsBySession(SESSION_KEY).stream()
                .filter(entry -> entry.getStoragePath() != null
                        && entry.getStoragePath().startsWith(".ah-conflict/"))
                .map(WorkspaceManifestEntry::getId)
                .findFirst()
                .orElseThrow();
        WorkspaceDownloadAppService downloads = new WorkspaceDownloadAppService(
                new WorkspaceFileTool(sandbox), mock(TrialAccess.class), facade, manifests);

        WorkspaceDownloadAppService.Downloadable file = downloads.resolveEntry(100L, sidecarId);
        assertEquals("report.md", file.fileName());
        assertTrue(file.path().startsWith(longTerm()));

        // 清单主键不能跨会话使用
        WorkspaceManifestEntry foreign = new WorkspaceManifestEntry();
        foreign.setSessionKey("trial-999");
        foreign.setLogicalPath("report.md");
        foreign.setStoragePath("report.md");
        foreign.setStatus(WorkspaceManifestEntry.Status.ACTIVE);
        manifests.insert(foreign);
        assertThrows(BizException.class, () -> downloads.resolveEntry(100L, foreign.getId()));
    }

    /**
     * 冲突选项卡的来源：显示名来自方案成员，不是 route_key；「分别改名」的目标名
     * 由显示名接在原主干后，来源兜底文案也不得露出线路号或内部编码。
     */
    @Test
    void conflictCandidatesUseMemberDisplayNamesAndProposeRenames() {
        WorkspaceScope first = root("1").lane(1, "wa_xs_jt");
        WorkspaceScope second = root("2").lane(2, "wa_xs_zs");
        begin(first, "wave-names");
        begin(second, "wave-names");
        write(first, "周末市集方案.md", "家庭版");
        write(second, "周末市集方案.md", "招商版");
        WorkspaceHandoverService handover = handover(WorkspaceParentLock.noop());
        handover.handover(first, Set.of(first), "wave-names");
        handover.handover(second, Set.of(second), "wave-names");

        WorkspaceConflictService.ConflictGroup group = namedConflictService().conflicts(SESSION_KEY).get(0);
        WorkspaceConflictService.Candidate family = group.candidates().get(0);
        WorkspaceConflictService.Candidate merchant = group.candidates().get(1);
        assertEquals("家庭类文案写手", family.displayName());
        assertEquals("招商类文案写手", merchant.displayName());
        assertEquals("周末市集方案-家庭类文案写手.md", family.keepBothName());
        assertEquals("周末市集方案-招商类文案写手.md", merchant.keepBothName());
        // 来源兜底与选项都不得把内部编码亮给用户
        assertFalse(family.sourceLabel().contains("wa_xs"));
        assertFalse(family.sourceLabel().contains("线路"));
        assertFalse(merchant.sourceLabel().contains("wa_xs"));
        assertEquals("家庭类文案写手", WorkspaceConflictService.sanitizeSegment("家庭/类:*文案写手"));
    }

    /**
     * 选择「两份都保留，分别改名」：两份都成为新文件名下的正式文件，原短名不再留正本，
     * 冲突标记消失，下一轮播种能看到两个不同文件名。
     */
    @Test
    void keepBothRenamesEveryCandidateAndClearsConflict() {
        seedNamedConflict();
        new WorkspaceConflictService(facade, manifests, WorkspaceParentLock.noop(), memberNames())
                .resolveKeepBoth(root("1"), "周末市集方案.md");

        assertFalse(Files.exists(longTerm().resolve("周末市集方案.md")), "原短名不再留任何一份当正本");
        assertEquals("家庭版", readLongTerm("周末市集方案-家庭类文案写手.md"));
        assertEquals("招商版", readLongTerm("周末市集方案-招商类文案写手.md"));
        assertTrue(conflictGroups().isEmpty());
        assertEquals(2, manifests.activeBySession(SESSION_KEY).size());
        assertTrue(manifests.activeBySession(SESSION_KEY).stream()
                .allMatch(entry -> entry.getStatus() == WorkspaceManifestEntry.Status.ACTIVE));

        // 下一轮播种按查询命中两个新文件名，而不是一个被悄悄留下的短名正本
        WorkspaceScope next = root("3");
        begin(next, "wave-seed-both");
        new WorkspaceSeedService(facade, manifests).seed(next,
                "继续改 周末市集方案-家庭类文案写手.md 和 周末市集方案-招商类文案写手.md", null);
        Path seededRoot = sandbox.sessionRoot(next.scopedSessionId());
        assertTrue(Files.exists(seededRoot.resolve("周末市集方案-家庭类文案写手.md")));
        assertTrue(Files.exists(seededRoot.resolve("周末市集方案-招商类文案写手.md")));
        assertFalse(Files.exists(seededRoot.resolve("周末市集方案.md")), "下一轮不再播种一个短名正本");
    }

    /**
     * 改名撞上已有文件：追加版本号，不覆盖原文件。
     */
    @Test
    void keepBothAppendsVersionInsteadOfOverwritingExistingFile() throws Exception {
        seedNamedConflict();
        Files.writeString(longTerm().resolve("周末市集方案-家庭类文案写手.md"), "existing",
                StandardCharsets.UTF_8);
        new WorkspaceConflictService(facade, manifests, WorkspaceParentLock.noop(), memberNames())
                .resolveKeepBoth(root("1"), "周末市集方案.md");

        assertEquals("existing", readLongTerm("周末市集方案-家庭类文案写手.md"));
        assertEquals("家庭版", readLongTerm("周末市集方案-家庭类文案写手-2.md"));
        assertEquals("招商版", readLongTerm("周末市集方案-招商类文案写手.md"));
        assertTrue(conflictGroups().isEmpty());
    }

    /**
     * 无显示名时不拿内部编码当文件名；按第 N 份兜底并保持可读。
     */
    @Test
    void keepBothFallsBackWithoutInternalCodes() {
        WorkspaceScope first = root("1").lane(1, "wa_xs_jt");
        WorkspaceScope second = root("2").lane(2, "wa_xs_zs");
        begin(first, "wave-fallback");
        begin(second, "wave-fallback");
        write(first, "report.md", "first");
        write(second, "report.md", "second");
        WorkspaceHandoverService handover = handover(WorkspaceParentLock.noop());
        handover.handover(first, Set.of(first), "wave-fallback");
        handover.handover(second, Set.of(second), "wave-fallback");

        WorkspaceConflictService.ConflictGroup group = conflictGroups().get(0);
        assertTrue(group.candidates().get(0).keepBothName().startsWith("report-第1份"));
        assertTrue(group.candidates().get(1).keepBothName().startsWith("report-第2份"));
        assertFalse(group.candidates().get(0).keepBothName().contains("wa_xs"));
    }

    /**
     * 显示名要沿「根方案 → 目标方案」继续找。
     *
     * <p>线上手测的形状：清单 {@code source_run_code} 记的是根方案主键，而成员路由键属于
     * 根方案挂的目标方案。此前只查根方案候选，取不到名字就退回「第 N 份」；这里两层方案
     * 各有一层候选，必须翻到目标方案才能拿到「家庭类文案写手」。
     */
    @Test
    void memberNameResolvesThroughDelegatedScheme() {
        MaDefRepository maDefs = mock(MaDefRepository.class);
        AgentDefRepository agents = mock(AgentDefRepository.class);
        MaCandidate delegated = candidate(3L, MaCandidate.TARGET_MA, "test_sx", null, 10L);
        MaCandidate family = candidate(10L, MaCandidate.TARGET_AGENT, "wa_xs_jt", 71L, null);
        MaCandidate merchant = candidate(10L, MaCandidate.TARGET_AGENT, "wa_xs_zs", 72L, null);
        when(maDefs.listCandidates(3L)).thenReturn(List.of(delegated));
        when(maDefs.listCandidates(10L)).thenReturn(List.of(family, merchant));
        when(agents.findById(71L)).thenReturn(Optional.of(agent(71L, "家庭类文案写手")));
        when(agents.findById(72L)).thenReturn(Optional.of(agent(72L, "招商类文案写手")));

        WorkspaceMemberNameResolver resolver = new WorkspaceMemberNameResolver(maDefs, agents);

        assertEquals("家庭类文案写手", resolver.displayName("PLAN", "3", "wa_xs_jt"));
        assertEquals("招商类文案写手", resolver.displayName("PLAN", "3", "wa_xs_zs"));
        // 目标方案里也没有的成员、空键、非法运行编码：一律 null，交给上层给中性来源文案
        assertNull(resolver.displayName("PLAN", "3", "wa_xs_unknown"));
        assertNull(resolver.displayName("PLAN", "3", null));
        assertNull(resolver.displayName("PLAN", "not-a-number", "wa_xs_jt"));
    }

    /**
     * 「各自更名」后能反推出已腾空的旧短名，并按清单主键区分两个人各自那一份。
     */
    @Test
    void resolvedRenamesMapRenamedFilesBackToClearedShortName() {
        seedNamedConflict();
        WorkspaceConflictService service = namedConflictService();
        service.resolveKeepBoth(root("1"), "周末市集方案.md");

        List<WorkspaceConflictService.ResolvedRename> renames = service.resolvedRenames(SESSION_KEY);

        assertEquals(2, renames.size());
        assertTrue(renames.stream().allMatch(rename -> "周末市集方案.md".equals(rename.fromPath())),
                "旧短名要反推回冲突前的展示路径，前端才能对上历史产物行");
        assertTrue(renames.stream().anyMatch(rename -> "周末市集方案-家庭类文案写手.md".equals(rename.toPath())
                && "家庭类文案写手".equals(rename.displayName())));
        assertTrue(renames.stream().anyMatch(rename -> "周末市集方案-招商类文案写手.md".equals(rename.toPath())
                && "招商类文案写手".equals(rename.displayName())));
        // 下载仍按各人当时那份的清单主键：两行不能指向同一条记录
        assertNotEquals(renames.get(0).entryId(), renames.get(1).entryId());
        assertTrue(renames.stream().allMatch(rename -> rename.entryId() != null && rename.size() > 0));
        // 新正式名与磁盘一致
        assertTrue(renames.stream().allMatch(rename -> Files.exists(longTerm().resolve(rename.toPath()))));
    }

    /**
     * 各自更名之后，两位写手再次写入已腾空的旧短名：这是本人追加，按成员键落到各自正式文件，
     * 不再在会话根新建旧短名、不再标一次同名冲突，也不再给出 {@code -2} 那样的新名字。
     *
     * <p>对不上写手（这里用未登记的成员键）时仍是普通新文件 / 既有冲突规则，旧短名不会被永久锁死。
     */
    @Test
    void renamedWritersFallBackToOwnFormalFileAndUnknownWriterStillConflicts() {
        seedNamedConflict();
        WorkspaceConflictService service = namedConflictService();
        service.resolveKeepBoth(root("1"), "周末市集方案.md");
        Long familyId = renamesOf(service).stream()
                .filter(rename -> "周末市集方案-家庭类文案写手.md".equals(rename.toPath()))
                .map(WorkspaceConflictService.ResolvedRename::entryId)
                .findFirst()
                .orElseThrow();

        // 两位写手仍写旧短名：按成员键各自落到本人正式文件
        WorkspaceScope familyAgain = root("3").lane(1, "wa_xs_jt");
        WorkspaceScope merchantAgain = root("4").lane(2, "wa_xs_zs");
        begin(familyAgain, "wave-again");
        begin(merchantAgain, "wave-again");
        write(familyAgain, "周末市集方案.md", "家庭版 v2");
        write(merchantAgain, "周末市集方案.md", "招商版 v2");
        WorkspaceHandoverService handover = handoverWithAliases(WorkspaceParentLock.noop());
        handover.handover(familyAgain, Set.of(familyAgain), "wave-again");
        handover.handover(merchantAgain, Set.of(merchantAgain), "wave-again");

        assertEquals("家庭版 v2", readLongTerm("周末市集方案-家庭类文案写手.md"));
        assertEquals("招商版 v2", readLongTerm("周末市集方案-招商类文案写手.md"));
        assertFalse(Files.exists(longTerm().resolve("周末市集方案.md")), "会话根不能再长出旧短名");
        assertFalse(Files.exists(longTerm().resolve("周末市集方案-家庭类文案写手-2.md")),
                "已对上写手时不能再给 -2 那样的避让名");
        assertTrue(conflictGroups().isEmpty(), "对上写手的追加不该再标同名冲突");
        // 同一条登记：主键、路径不变，只换大小与哈希
        assertEquals(familyId, manifests.activeByPath(SESSION_KEY, "周末市集方案-家庭类文案写手.md")
                .orElseThrow().getId());
        assertEquals(2, manifests.activeBySession(SESSION_KEY).size(), "追加不新增清单行");
        assertEquals(sha256("家庭版 v2"), manifests.findById(familyId).orElseThrow().getContentHash());

        // 对不上写手：旧短名按新文件处理，同波异哈希仍按既有规则标冲突
        WorkspaceScope strangerOne = root("5").lane(1, "wa_other");
        WorkspaceScope strangerTwo = root("6").lane(2, "wa_other");
        begin(strangerOne, "wave-stranger");
        begin(strangerTwo, "wave-stranger");
        write(strangerOne, "周末市集方案.md", "陌生人一份");
        write(strangerTwo, "周末市集方案.md", "陌生人另一份");
        handover.handover(strangerOne, Set.of(strangerOne), "wave-stranger");
        handover.handover(strangerTwo, Set.of(strangerTwo), "wave-stranger");

        assertEquals("陌生人一份", readLongTerm("周末市集方案.md"), "对不上写手时按新文件处理");
        assertEquals(2, onlyConflictGroup("周末市集方案.md").candidates().size(),
                "对不上写手且同波异哈希，仍按既有规则留两份并标冲突");
        // 旧短名重新被占用后，上一轮的改名映射不再套到这一轮产物行
        assertTrue(service.resolvedRenames(SESSION_KEY).isEmpty());
        // 两位写手各自的正式文件仍在，内容没有被陌生人的写入覆盖
        assertEquals("家庭版 v2", readLongTerm("周末市集方案-家庭类文案写手.md"));
        assertEquals("招商版 v2", readLongTerm("周末市集方案-招商类文案写手.md"));
    }

    /**
     * 正道：追加直接改本人那份正式文件（不经过旧短名）。同一清单登记覆盖，不新版本、不换主键。
     */
    @Test
    void appendingOwnFormalFileUpdatesSameManifestRow() {
        seedNamedConflict();
        WorkspaceConflictService service = namedConflictService();
        service.resolveKeepBoth(root("1"), "周末市集方案.md");
        Long familyId = renamesOf(service).stream()
                .filter(rename -> "周末市集方案-家庭类文案写手.md".equals(rename.toPath()))
                .map(WorkspaceConflictService.ResolvedRename::entryId)
                .findFirst()
                .orElseThrow();

        WorkspaceScope family = root("3").lane(1, "wa_xs_jt");
        begin(family, "wave-append");
        write(family, "周末市集方案-家庭类文案写手.md", "家庭版 追加后");
        handoverWithAliases(WorkspaceParentLock.noop()).handover(family, Set.of(family), "wave-append");

        assertEquals("家庭版 追加后", readLongTerm("周末市集方案-家庭类文案写手.md"));
        assertTrue(conflictGroups().isEmpty());
        assertEquals(2, manifests.activeBySession(SESSION_KEY).size(), "不能因为换一轮就新建版本");
        WorkspaceManifestEntry row = manifests.findById(familyId).orElseThrow();
        assertEquals(WorkspaceManifestEntry.Status.ACTIVE, row.getStatus());
        assertEquals("周末市集方案-家庭类文案写手.md", row.getLogicalPath(), "路径与主键都不变");
        assertEquals("家庭版 追加后".getBytes(StandardCharsets.UTF_8).length, row.getSizeBytes());
        assertEquals(sha256("家庭版 追加后"), row.getContentHash());
        assertEquals("招商版", readLongTerm("周末市集方案-招商类文案写手.md"), "另一位写手的文件不受影响");
    }

    /**
     * 播种按成员身份交付：家庭类写手的线路只拿到自己那份正式文件，
     * 即使提示词仍写着旧短名，也不会把招商类写手那份一股脑拷进去。
     */
    @Test
    void laneSeedingDeliversOnlyOwnRenamedFile() {
        seedNamedConflict();
        namedConflictService().resolveKeepBoth(root("1"), "周末市集方案.md");

        WorkspaceScope lane = root("3").lane(1, "wa_xs_jt");
        begin(lane, "wave-seed-own");
        new WorkspaceSeedService(facade, manifests, memberNames())
                .seedLane(lane, "继续完善 周末市集方案.md 的方案", null);

        Path seeded = sandbox.sessionRoot(lane.scopedSessionId());
        assertEquals("家庭版", readFile(seeded.resolve("周末市集方案-家庭类文案写手.md")));
        assertFalse(Files.exists(seeded.resolve("周末市集方案-招商类文案写手.md")),
                "不能把另一位写手的正式文件也交给本写手");
        assertFalse(Files.exists(seeded.resolve("周末市集方案.md")),
                "已腾空的旧短名不能再当成唯一正本播种");

        // 对称：招商类写手的线路也只拿到自己那份
        WorkspaceScope other = root("4").lane(2, "wa_xs_zs");
        begin(other, "wave-seed-own");
        new WorkspaceSeedService(facade, manifests, memberNames())
                .seedLane(other, "继续完善 周末市集方案.md 的方案", null);
        Path otherRoot = sandbox.sessionRoot(other.scopedSessionId());
        assertEquals("招商版", readFile(otherRoot.resolve("周末市集方案-招商类文案写手.md")));
        assertFalse(Files.exists(otherRoot.resolve("周末市集方案-家庭类文案写手.md")));
    }

    /**
     * 工具侧落点：写手仍按旧短名写，写入结果与实际文件都落到本人正式文件，
     * 交给模型的相对路径也必须是正式名。
     */
    @Test
    void toolWriteToShortNameLandsOnOwnFormalFile() {
        seedNamedConflict();
        namedConflictService().resolveKeepBoth(root("1"), "周末市集方案.md");
        WorkspaceRenameAliasResolver aliases = new WorkspaceRenameAliasResolver(manifests, memberNames());
        WorkspaceSandboxFacade aliased = DefaultWorkspaceSandboxFacade.directoryOnly(sandbox, aliases);

        WorkspaceScope family = root("3").lane(1, "wa_xs_jt");
        begin(family, "wave-tool-write");
        WorkspaceWriteResult result = aliased.write(family.scopedSessionId(), "/workspace/周末市集方案.md",
                "家庭版 工具追加".getBytes(StandardCharsets.UTF_8), WorkspaceWriteMode.OVERWRITE, 0);

        assertEquals("周末市集方案-家庭类文案写手.md", result.relativePath(), "工具返回必须是实际正式名");
        assertEquals("周末市集方案-家庭类文案写手.md", aliased.actualPath(family.scopedSessionId(),
                "/workspace/周末市集方案.md"));
        Path sandboxRoot = sandbox.sessionRoot(family.scopedSessionId());
        assertEquals("家庭版 工具追加", readFile(sandboxRoot.resolve("周末市集方案-家庭类文案写手.md")));
        assertFalse(Files.exists(sandboxRoot.resolve("周末市集方案.md")),
                "写手沙箱里也不能恢复旧短名");
        // 读旧短名同样指向本人正式文件
        assertEquals("家庭版 工具追加", new String(aliased.read(family.scopedSessionId(),
                "周末市集方案.md", 0), StandardCharsets.UTF_8));
    }

    /**
     * 采用一份时短名本身就是正本：不做落点改写，继续写短名即可。
     */
    @Test
    void adoptKeepsShortNameWithoutAliasRewrite() {
        seedNamedConflict();
        Long sidecarId = manifests.conflictsBySession(SESSION_KEY).stream()
                .filter(entry -> entry.getStoragePath() != null
                        && entry.getStoragePath().startsWith(".ah-conflict/"))
                .map(WorkspaceManifestEntry::getId)
                .findFirst()
                .orElseThrow();
        namedConflictService().resolveSelection(root("1"), "周末市集方案.md", sidecarId);
        WorkspaceRenameAliasResolver aliases = new WorkspaceRenameAliasResolver(manifests, memberNames());

        WorkspaceScope family = root("3").lane(1, "wa_xs_jt");
        begin(family, "wave-adopt");
        WorkspaceSandboxFacade aliased = DefaultWorkspaceSandboxFacade.directoryOnly(sandbox, aliases);
        WorkspaceWriteResult result = aliased.write(family.scopedSessionId(), "周末市集方案.md",
                "采用后继续写".getBytes(StandardCharsets.UTF_8), WorkspaceWriteMode.OVERWRITE, 0);

        assertEquals("周末市集方案.md", result.relativePath(), "采用一份时不改写落点");
        assertTrue(aliases.renames(SESSION_KEY).isEmpty(), "采用一份不是改名，没有更名证据");
    }

    /**
     * 上一轮的改名映射不再套到新一轮产物行；两位写手各自的正式文件保留。
     */

    /**
     * 选「采用其中一份」：正本仍是原短名，不产生改名映射，产物行展示名保持当时的短名。
     */
    @Test
    void adoptingOneCandidateKeepsShortNameWithoutRenameMapping() {
        seedNamedConflict();
        Long sidecarId = manifests.conflictsBySession(SESSION_KEY).stream()
                .filter(entry -> entry.getStoragePath() != null
                        && entry.getStoragePath().startsWith(".ah-conflict/"))
                .map(WorkspaceManifestEntry::getId)
                .findFirst()
                .orElseThrow();

        WorkspaceConflictService service = namedConflictService();
        service.resolveSelection(root("1"), "周末市集方案.md", sidecarId);

        assertEquals("招商版", readLongTerm("周末市集方案.md"));
        assertTrue(service.resolvedRenames(SESSION_KEY).isEmpty(),
                "采用一份不是改名，不能把短名刷新成别的名字");
    }

    /**
     * 旧短名反推：显示名后缀、撞名版本号与历史「第N份」都要认，普通文件不能误认。
     */
    @Test
    void originalLogicalPathOnlyStripsRenameSuffixes() {
        assertEquals("周末市集方案.md", WorkspaceConflictService.originalLogicalPath(
                "周末市集方案-家庭类文案写手.md", "家庭类文案写手"));
        assertEquals("周末市集方案.md", WorkspaceConflictService.originalLogicalPath(
                "周末市集方案-家庭类文案写手-2.md", "家庭类文案写手"));
        assertEquals("周末市集方案.md", WorkspaceConflictService.originalLogicalPath(
                "周末市集方案-第2份.md", null));
        // 子目录与扩展名都要保留
        assertEquals("outputs/周末市集方案.md", WorkspaceConflictService.originalLogicalPath(
                "outputs/周末市集方案-招商类文案写手.md", "招商类文案写手"));
        // 原主干自带的数字不能被当成撞名版本号抹掉
        assertEquals("报告-2024.md", WorkspaceConflictService.originalLogicalPath(
                "报告-2024-家庭类文案写手.md", "家庭类文案写手"));
        // 没有改名痕迹（普通文件、显示名对不上）不能反推出别路径
        assertNull(WorkspaceConflictService.originalLogicalPath("周末市集方案.md", "家庭类文案写手"));
        assertNull(WorkspaceConflictService.originalLogicalPath("报告-家庭类.md", "招商类文案写手"));
        assertNull(WorkspaceConflictService.originalLogicalPath(null, "家庭类文案写手"));
    }

    /**
     * 各自更名后的下一轮：提示词 / 成员任务还写着旧短名时，线路播种必须按成员身份只交付本人那份，
     * 不会给成员一个空工作区，也不会把另一位写手的正式文件塞进来。
     */
    @Test
    void keepBothSeedsRenamedFilesWhenRoundStillMentionsShortName() {
        seedNamedConflict();
        namedConflictService().resolveKeepBoth(root("1"), "周末市集方案.md");

        WorkspaceScope lane = root("3").lane(1, "wa_xs_jt");
        begin(lane, "wave-seed-after-rename");
        // 用户原话只有「都加点注意事项」，旧短名出现在成员子任务里——线上就是这个形状
        new WorkspaceSeedService(facade, manifests, memberNames())
                .seedLane(lane, "都加点注意事项\n继续完善 周末市集方案.md 的方案", null);

        Path seeded = sandbox.sessionRoot(lane.scopedSessionId());
        assertEquals("家庭版", readFile(seeded.resolve("周末市集方案-家庭类文案写手.md")));
        assertFalse(Files.exists(seeded.resolve("周末市集方案-招商类文案写手.md")),
                "另一位写手的正式文件不属于本写手的输入");
        assertFalse(Files.exists(seeded.resolve("周末市集方案.md")),
                "已腾空的短名不能再当成唯一正本播种");
    }

    /**
     * 造一条方案候选。
     *
     * @param maId       所属方案主键
     * @param targetType AGENT / MA
     * @param routeKey   方案内路由键
     * @param agentId    子 Agent 主键；MA 目标传 null
     * @param maDefId    目标方案主键；AGENT 目标传 null
     */
    private static MaCandidate candidate(Long maId, String targetType, String routeKey,
                                         Long agentId, Long maDefId) {
        MaCandidate candidate = new MaCandidate();
        candidate.setMaId(maId);
        candidate.setTargetType(targetType);
        candidate.setRouteKey(routeKey);
        candidate.setAgentId(agentId);
        candidate.setMaDefId(maDefId);
        candidate.setEnabled(1);
        return candidate;
    }

    /**
     * 造一个只带主键与展示名的 Agent 定义。
     *
     * @param id   Agent 主键
     * @param name 展示名
     */
    private static AgentDef agent(Long id, String name) {
        AgentDef def = new AgentDef();
        def.setId(id);
        def.setName(name);
        return def;
    }

    private String readFile(Path path) {
        try {
            return Files.readString(path, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /**
     * 本用例专用的显示名解析：路由键 → 成员名；未知成员返回 null。
     */
    private static WorkspaceMemberNames memberNames() {
        return (runKind, runCode, memberKey) -> switch (memberKey == null ? "" : memberKey) {
            case "wa_xs_jt" -> "家庭类文案写手";
            case "wa_xs_zs" -> "招商类文案写手";
            default -> null;
        };
    }

    private WorkspaceConflictService namedConflictService() {
        return new WorkspaceConflictService(facade, manifests, WorkspaceParentLock.noop(), memberNames());
    }

    /**
     * 两条线路各写同名异内容：用于显示名与「各自更名」用例。
     */
    private void seedNamedConflict() {
        WorkspaceScope first = root("1").lane(1, "wa_xs_jt");
        WorkspaceScope second = root("2").lane(2, "wa_xs_zs");
        begin(first, "wave-named");
        begin(second, "wave-named");
        write(first, "周末市集方案.md", "家庭版");
        write(second, "周末市集方案.md", "招商版");
        WorkspaceHandoverService handover = handover(WorkspaceParentLock.noop());
        handover.handover(first, Set.of(first), "wave-named");
        handover.handover(second, Set.of(second), "wave-named");
    }

    private void seedConflict() {
        WorkspaceScope first = root("1");
        WorkspaceScope second = root("2");
        begin(first, "wave-conflict");
        begin(second, "wave-conflict");
        write(first, "report.md", "first");
        write(second, "report.md", "second");
        WorkspaceHandoverService handover = handover(WorkspaceParentLock.noop());
        handover.handover(first, Set.of(first), "wave-conflict");
        handover.handover(second, Set.of(second), "wave-conflict");
    }

    private List<WorkspaceConflictService.ConflictGroup> conflictGroups() {
        return new WorkspaceConflictService(facade, manifests).conflicts(SESSION_KEY);
    }

    private WorkspaceConflictService.ConflictGroup onlyConflictGroup() {
        return conflictGroups().stream().findFirst().orElseThrow();
    }

    private WorkspaceHandoverService handover(WorkspaceParentLock lock) {
        return new WorkspaceHandoverService(facade, manifests, lock,
                new WorkspaceConflictService(facade, manifests, lock));
    }

    /**
     * 带上「已各自更名」落点改写能力的上交服务：线上装配的形状。
     */
    private WorkspaceHandoverService handoverWithAliases(WorkspaceParentLock lock) {
        WorkspaceMemberNames names = memberNames();
        WorkspaceConflictService conflicts = new WorkspaceConflictService(facade, manifests, lock, names);
        return new WorkspaceHandoverService(facade, manifests, lock, conflicts,
                new WorkspaceRenameAliasResolver(manifests, names));
    }

    private List<WorkspaceConflictService.ResolvedRename> renamesOf(WorkspaceConflictService service) {
        return service.resolvedRenames(SESSION_KEY);
    }

    /**
     * 只取指定逻辑路径的冲突组：追加用例后面可能还有其他路径的组。
     */
    private WorkspaceConflictService.ConflictGroup onlyConflictGroup(String logicalPath) {
        return conflictGroups().stream()
                .filter(group -> logicalPath.equals(group.logicalPath()))
                .findFirst()
                .orElseThrow();
    }

    private WorkspaceScope root(String runId) {
        WorkspaceScope scope = WorkspaceScope.root(SESSION_KEY, SESSION_KEY, WorkspaceRunKind.PLAN,
                "1", runId);
        started.add(scope);
        return scope;
    }

    private void begin(WorkspaceScope scope, String wave) {
        WorkspaceRunJournal.begin(scope, wave);
        WorkspaceRunJournal.success(scope);
    }

    private void write(WorkspaceScope scope, String name, String body) {
        facade.write(scope.scopedSessionId(), name, body.getBytes(StandardCharsets.UTF_8),
                WorkspaceWriteMode.OVERWRITE, 0);
    }

    private Path longTerm() {
        return sandbox.longTermSessionRoot("trial-100");
    }

    private String readLongTerm(String name) {
        try {
            return Files.readString(longTerm().resolve(name), StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String sha256(String text) {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            return java.util.HexFormat.of().formatHex(digest.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /**
     * 带并发计数的父级锁替身：只证明临界区不会重叠，不模拟数据库锁的超时恢复。
     */
    private static final class CountingLock implements WorkspaceParentLock {

        private final long holdMillis;
        private final java.util.concurrent.locks.ReentrantLock mutex = new java.util.concurrent.locks.ReentrantLock();
        private final AtomicInteger active = new AtomicInteger();
        private final AtomicInteger maxConcurrent = new AtomicInteger();

        private CountingLock(long holdMillis) {
            this.holdMillis = holdMillis;
        }

        @Override
        public Lease acquire(Collection<String> parentKeys) {
            // 真加互斥再计数：只有串行进入时才可能观察到 max=1
            mutex.lock();
            int now = active.incrementAndGet();
            maxConcurrent.accumulateAndGet(now, Math::max);
            try {
                Thread.sleep(holdMillis);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            AtomicBoolean closed = new AtomicBoolean(false);
            return () -> {
                if (closed.compareAndSet(false, true)) {
                    active.decrementAndGet();
                    mutex.unlock();
                }
            };
        }
    }

    /**
     * 内存清单仓储：分配自增主键，支持冲突行与状态迁移。
     */
    private static final class InMemoryManifestRepository implements WorkspaceManifestRepository {

        private final Map<String, List<WorkspaceManifestEntry>> rows = new LinkedHashMap<>();
        private long nextId = 1;

        @Override
        public List<WorkspaceManifestEntry> activeBySession(String sessionKey) {
            return rows.getOrDefault(sessionKey, List.of()).stream()
                    .filter(entry -> entry.getStatus() == WorkspaceManifestEntry.Status.ACTIVE)
                    .toList();
        }

        @Override
        public List<WorkspaceManifestEntry> currentBySession(String sessionKey) {
            return rows.getOrDefault(sessionKey, List.of()).stream()
                    .filter(entry -> entry.getStatus() != WorkspaceManifestEntry.Status.SUPERSEDED)
                    .toList();
        }

        @Override
        public List<WorkspaceManifestEntry> conflictsBySession(String sessionKey) {
            return rows.getOrDefault(sessionKey, List.of()).stream()
                    .filter(entry -> entry.getStatus() == WorkspaceManifestEntry.Status.CONFLICT)
                    .toList();
        }

        @Override
        public List<WorkspaceManifestEntry> allBySession(String sessionKey) {
            return List.copyOf(rows.getOrDefault(sessionKey, List.of()));
        }

        @Override
        public Optional<WorkspaceManifestEntry> activeByPath(String sessionKey, String logicalPath) {
            return activeBySession(sessionKey).stream()
                    .filter(entry -> logicalPath.equalsIgnoreCase(entry.getLogicalPath()))
                    .findFirst();
        }

        @Override
        public Optional<WorkspaceManifestEntry> findById(Long id) {
            return rows.values().stream().flatMap(List::stream)
                    .filter(entry -> id != null && id.equals(entry.getId()))
                    .findFirst();
        }

        @Override
        public boolean hasAny(String sessionKey) {
            return !rows.getOrDefault(sessionKey, List.of()).isEmpty();
        }

        @Override
        public void insert(WorkspaceManifestEntry entry) {
            entry.setId(nextId++);
            rows.computeIfAbsent(entry.getSessionKey(), key -> new ArrayList<>()).add(entry);
        }

        @Override
        public int maxVersion(String sessionKey, String logicalPath) {
            return rows.getOrDefault(sessionKey, List.of()).stream()
                    .filter(entry -> logicalPath.equalsIgnoreCase(entry.getLogicalPath()))
                    .mapToInt(WorkspaceManifestEntry::getVersion)
                    .max()
                    .orElse(0);
        }

        @Override
        public void supersedeActive(String sessionKey, String logicalPath) {
            for (WorkspaceManifestEntry entry : rows.getOrDefault(sessionKey, List.of())) {
                if (logicalPath.equalsIgnoreCase(entry.getLogicalPath())
                        && entry.getStatus() == WorkspaceManifestEntry.Status.ACTIVE) {
                    entry.setStatus(WorkspaceManifestEntry.Status.SUPERSEDED);
                }
            }
        }

        @Override
        public void updateStatus(Long id, WorkspaceManifestEntry.Status status) {
            findById(id).ifPresent(entry -> entry.setStatus(status));
        }

        @Override
        public void updateStoragePath(Long id, String storagePath, WorkspaceManifestEntry.Status status) {
            findById(id).ifPresent(entry -> {
                entry.setStoragePath(storagePath);
                entry.setStatus(status);
            });
        }

        @Override
        public void updatePaths(Long id, String logicalPath, String storagePath,
                                WorkspaceManifestEntry.Status status) {
            findById(id).ifPresent(entry -> {
                entry.setLogicalPath(logicalPath);
                entry.setStoragePath(storagePath);
                entry.setStatus(status);
            });
        }

        @Override
        public void updateContent(Long id, String contentHash, long sizeBytes) {
            findById(id).ifPresent(entry -> {
                entry.setContentHash(contentHash);
                entry.setSizeBytes(sizeBytes);
            });
        }
    }
}
