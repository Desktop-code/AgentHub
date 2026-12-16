package com.agenthub.runtime.application.workspace;

import com.agenthub.runtime.application.TrialAccess;
import io.agentscope.core.agent.RuntimeContext;
import com.agenthub.runtime.domain.model.WorkspaceManifestEntry;
import com.agenthub.runtime.domain.model.WorkspaceRunKind;
import com.agenthub.runtime.domain.repository.WorkspaceManifestRepository;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceAccessException;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceParentLock;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceErrorTexts;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceRenameAliases;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceFileEntry;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceSandboxFacade;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceScope;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceWriteMode;
import com.agenthub.runtime.infra.agentscope.builtin.WorkspaceFileTool;
import com.agenthub.runtime.infra.agentscope.builtin.WorkspaceSandbox;
import com.agenthub.runtime.infra.sandbox.DefaultWorkspaceSandboxFacade;
import com.agenthub.runtime.infra.sandbox.WorkspaceLimitsProperties;
import com.agenthub.runtime.infra.sandbox.WorkspaceTempReclaimer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * 套娃生命周期与工作区门面加固。所属域：runtime 的 application 测试。
 *
 * <p>只落系统临时目录下的本测试根，不连数据库、不起 Spring；清单用内存替身。
 * 覆盖：内层未终态时上交 / 清临时目录被挡、「先停在这里」只交已完成部分、
 * 外层结果等内层终态后才结算、短等待窗口到点仍继续等内层、清内存回执后仍只成功交一次、
 * 旧根 LEGACY 文件进入 /workspace/ 列表并可下载、取消后内层晚到写入与上交被拒、
 * 会话总容量、临时目录回收失败不冒泡、异常脱敏。
 */
class WorkspaceLifecycleHardeningTest {

    private static final Path ROOT = Path.of(System.getProperty("java.io.tmpdir"),
            "agenthub_lifecycle_hardening_" + UUID.randomUUID());

    private final WorkspaceSandbox sandbox = new WorkspaceSandbox(ROOT.toString());
    private final WorkspaceSandboxFacade facade = DefaultWorkspaceSandboxFacade.directoryOnly(sandbox);
    private final InMemoryManifestRepository manifests = new InMemoryManifestRepository();

    /**
     * 每个用例只清自己的随机根目录。
     */
    @AfterEach
    void cleanup() {
        deleteTree(ROOT);
    }

    /**
     * #3 内层明显超过 handover-child-wait-ms 默认 15 秒仍未终态：外层继续等，
     * 不得仅因短等待窗口到点就把外层标失败或把上交打成失败；内层结束后再正常上交。
     */
    @Test
    void handoverKeepsWaitingAfterDefaultNestedWindow() throws Exception {
        WorkspaceLimitsProperties limits = new WorkspaceLimitsProperties();
        assertEquals(15_000L, limits.effectiveHandoverChildWaitMs(), "默认短等待窗口必须仍是 15 秒");
        WorkspaceHandoverService handover = handoverWith(limits);
        WorkspaceScope root = planRoot(41L, 1L);
        WorkspaceScope inner = root.nested(WorkspaceRunKind.WORKFLOW, "8", "801");
        WorkspaceRunJournal.begin(root);
        WorkspaceRunJournal.enterNested(inner);
        facade.write(inner.scopedSessionId(), "inner.html",
                "nested".getBytes(StandardCharsets.UTF_8), WorkspaceWriteMode.OVERWRITE, 0);
        facade.write(root.scopedSessionId(), "outer.html",
                "outer".getBytes(StandardCharsets.UTF_8), WorkspaceWriteMode.OVERWRITE, 0);
        WorkspaceRunJournal.success(root);

        // 内层 16 秒后才终态，明显跨过 15 秒窗口；外层必须继续等待而不是抛失败
        Thread finisher = finishAfter(16_000L, () -> {
            WorkspaceRunJournal.success(inner);
            WorkspaceRunJournal.exitNested(inner);
        });
        long started = System.currentTimeMillis();
        try {
            assertEquals(1, handover.handover(root, Set.of(root)),
                    "内层结束后外层应正常上交，且不能因 15 秒窗口判失败");
            assertTrue(System.currentTimeMillis() - started >= 15_500L,
                    "外层必须继续等到内层终态，不能只等满 15 秒就失败");
        } finally {
            joinQuietly(finisher, 25_000L);
        }

        Path sessionRoot = sandbox.longTermSessionRoot(root.scopedSessionId());
        assertTrue(Files.isRegularFile(sessionRoot.resolve("outer.html")));
        assertFalse(Files.exists(sessionRoot.resolve("inner.html")), "未结算的内层文件不得上交");
        WorkspaceRunJournal.end(root);
    }

    /**
     * #1 「先停在这里」不是普通取消：内层尚未成功时先收口内层，再只交外层已完成部分；
     * 未成功的内层文件不上交、不进入会话根。
     */
    @Test
    void holdHandsOverOnlyCompletedOuterParts() throws Exception {
        WorkspaceLimitsProperties limits = new WorkspaceLimitsProperties();
        limits.setHandoverChildWaitMs(100);
        WorkspaceHandoverService handover = handoverWith(limits);
        WorkspaceScope root = planRoot(42L, 2L);
        WorkspaceScope inner = root.nested(WorkspaceRunKind.WORKFLOW, "9", "901");
        WorkspaceRunJournal.begin(root);
        WorkspaceRunJournal.enterNested(inner);
        facade.write(inner.scopedSessionId(), "inner-half.html",
                "half".getBytes(StandardCharsets.UTF_8), WorkspaceWriteMode.OVERWRITE, 0);
        facade.write(root.scopedSessionId(), "outer-done.html",
                "done".getBytes(StandardCharsets.UTF_8), WorkspaceWriteMode.OVERWRITE, 0);
        WorkspaceRunJournal.success(root);
        // 先停在这里：不是取消，已成功的外层部分仍要交
        WorkspaceRunJournal.hold(root);
        assertTrue(WorkspaceRunJournal.held(root));
        assertFalse(WorkspaceRunJournal.aborted(root), "HOLD 不能等同于普通取消");

        // 内层还在跑时先不给结论；内层失败退出后，外层只交自己已完成的部分
        Thread finisher = finishAfter(300L, () -> {
            WorkspaceRunJournal.failure(inner);
            WorkspaceRunJournal.exitNested(inner);
        });
        int copied;
        try {
            copied = handover.handoverSettled(root);
        } finally {
            joinQuietly(finisher, 5_000L);
        }

        assertEquals(1, copied, "只交外层已完成文件，不交内层未成功部分");
        Path sessionRoot = sandbox.longTermSessionRoot(root.scopedSessionId());
        assertTrue(Files.isRegularFile(sessionRoot.resolve("outer-done.html")));
        assertFalse(Files.exists(sessionRoot.resolve("inner-half.html")), "内层未成功部分不得出现在会话根");
        assertFalse(facade.list(root.scopedSessionId(), 6, 200).stream()
                        .map(WorkspaceFileEntry::relativePath)
                        .anyMatch(path -> path.contains("inner-half")),
                "/workspace/ 列表也不得出现未成功的内层文件");
        WorkspaceRunJournal.end(root);
    }

    /**
     * #2 内层还在跑时，外层运行结果不得先标成功或失败；内层到终态后才按自身结果结算。
     */
    @Test
    void outerOutcomeWaitsUntilNestedTerminal() {
        WorkspaceScope root = planRoot(43L, 3L);
        WorkspaceScope inner = root.nested(WorkspaceRunKind.WORKFLOW, "10", "1001");
        WorkspaceRunJournal.begin(root);
        WorkspaceRunJournal.enterNested(inner);
        WorkspaceRunJournal.success(root);
        assertTrue(WorkspaceRunJournal.successes(root).isEmpty(), "内层未终态时外层不得先标成功");
        WorkspaceRunJournal.exitNested(inner);
        assertTrue(WorkspaceRunJournal.successes(root).contains(root), "内层终态后外层才结算成功");
        WorkspaceRunJournal.end(root);

        WorkspaceScope failedRoot = planRoot(44L, 4L);
        WorkspaceScope failedInner = failedRoot.nested(WorkspaceRunKind.WORKFLOW, "11", "1101");
        WorkspaceRunJournal.begin(failedRoot);
        WorkspaceRunJournal.enterNested(failedInner);
        WorkspaceRunJournal.failure(failedRoot);
        assertFalse(WorkspaceRunJournal.hasFailure(failedRoot), "内层未终态时外层不得先标失败");
        WorkspaceRunJournal.exitNested(failedInner);
        assertTrue(WorkspaceRunJournal.hasFailure(failedRoot), "内层终态后外层才结算失败");
        WorkspaceRunJournal.end(failedRoot);
    }

    /**
     * #4 第一次上交成功后清掉进程内回执（模拟重启 / 新实例），同一运行再交一次仍只成功一次：
     * 不重复搬文件、不新标冲突、不写出第二份正本，也不影响下一轮新波正常上交。
     */
    @Test
    void handoverRestoresReceiptAfterMemoryCleared() throws Exception {
        WorkspaceScope root = planRoot(45L, 5L);
        WorkspaceRunJournal.begin(root, "wave-durable");
        WorkspaceRunJournal.success(root);
        facade.write(root.scopedSessionId(), "index.html",
                "done".getBytes(StandardCharsets.UTF_8), WorkspaceWriteMode.OVERWRITE, 0);
        Path sessionRoot = sandbox.longTermSessionRoot(root.scopedSessionId());

        WorkspaceHandoverService first = handoverWith(new WorkspaceLimitsProperties());
        assertEquals(1, first.handover(root, Set.of(root), "wave-durable"));
        assertEquals(1, manifests.allBySession(root.sessionKey()).size());
        assertFalse(Files.exists(sessionRoot.resolve(".ah-conflict")), "首次上交不应凭空产生冲突");

        // 新实例 = 进程内回执已清空；同一波再交一次必须靠持久回执恢复，而不是再搬一遍
        WorkspaceHandoverService restarted = handoverWith(new WorkspaceLimitsProperties());
        assertEquals(1, restarted.handover(root, Set.of(root), "wave-durable"),
                "清内存回执后重复上交必须返回第一次的成功结果");
        assertEquals(1, manifests.allBySession(root.sessionKey()).size(), "不得写出第二份正本");
        assertFalse(Files.exists(sessionRoot.resolve(".ah-conflict")), "不得新标一轮冲突");

        // 极端一点：连进程内波键也丢了，只能用 runKey#legacy 占位时，运行级回执仍要生效
        WorkspaceHandoverService legacyWave = handoverWith(new WorkspaceLimitsProperties());
        assertEquals(1, legacyWave.handover(root, Set.of(root), root.runKey() + "#legacy"),
                "波键丢失时仍应认出这一运行已成功上交");
        assertEquals(1, manifests.allBySession(root.sessionKey()).size());

        // 下一轮追问是新波：正常覆盖上交，不能因为上一波的回执被挡住
        WorkspaceRunJournal.begin(root, "wave-next");
        facade.write(root.scopedSessionId(), "index.html",
                "updated".getBytes(StandardCharsets.UTF_8), WorkspaceWriteMode.OVERWRITE, 0);
        WorkspaceHandoverService next = handoverWith(new WorkspaceLimitsProperties());
        assertEquals(1, next.handover(root, Set.of(root), "wave-next"));
        assertEquals("updated", Files.readString(sessionRoot.resolve("index.html"), StandardCharsets.UTF_8));

        next.finish(root);
        WorkspaceRunJournal.end(root);
    }

    /**
     * #5 会话根上未按新清单登记的旧文件，补登记为 LEGACY 后必须进入 /workspace/ 列表，
     * 并能按清单下载；文件留在原处，历史区 / .run / .ah-* 仍不进入列表。
     */
    @Test
    void legacyFileAppearsInWorkspaceListAndDownloads() throws Exception {
        WorkspaceScope root = planRoot(46L, 6L);
        Path sessionRoot = sandbox.longTermSessionRoot(root.scopedSessionId());
        Files.createDirectories(sessionRoot.resolve(".history"));
        Files.createDirectories(sessionRoot.resolve(WorkspaceSandbox.RUN_DIR));
        Files.createDirectories(sessionRoot.resolve(".ah-conflict"));
        Files.writeString(sessionRoot.resolve("legacy.html"), "old", StandardCharsets.UTF_8);
        Files.writeString(sessionRoot.resolve(".history/old.html"), "hist", StandardCharsets.UTF_8);
        Files.writeString(sessionRoot.resolve(WorkspaceSandbox.RUN_DIR + "/tmp.txt"), "tmp",
                StandardCharsets.UTF_8);
        Files.writeString(sessionRoot.resolve(".ah-conflict/legacy.html"), "side", StandardCharsets.UTF_8);

        // 提示词故意不命中 legacy.html，避免靠播种副本掩盖「旧文件在列表里」的问题
        new WorkspaceSeedService(facade, manifests).seed(root, "看看画面", null);
        WorkspaceManifestEntry entry = manifests.activeByPath(root.sessionKey(), "legacy.html").orElseThrow();
        assertEquals("LEGACY", entry.getSourceRunKind());
        assertTrue(Files.isRegularFile(sessionRoot.resolve("legacy.html")), "补登记不得搬走原文件");
        assertEquals(1, manifests.allBySession(root.sessionKey()).size(), "历史区 / .run / .ah-* 不得登记");

        List<String> visible = facade.listWithSessionRoot(root.scopedSessionId(), 6, 200).stream()
                .map(WorkspaceFileEntry::relativePath)
                .toList();
        assertTrue(visible.contains("legacy.html"), "LEGACY 旧文件必须出现在 /workspace/ 列表");
        assertFalse(visible.stream().anyMatch(path -> path.startsWith(".history")));
        assertFalse(visible.stream().anyMatch(path -> path.startsWith(WorkspaceSandbox.RUN_DIR)));
        assertFalse(visible.stream().anyMatch(path -> path.startsWith(".ah-")));

        // 直接走模型文件工具，确认 /workspace/ 列表口径与门面一致
        String toolListing = new WorkspaceFileTool(sandbox).listFiles(RuntimeContext.builder()
                .sessionId(root.scopedSessionId()).build());
        assertTrue(toolListing.contains("/workspace/legacy.html"), "文件工具列表必须能看到 LEGACY 旧文件");
        assertFalse(toolListing.contains(".history"));
        assertFalse(toolListing.contains(".ah-"));

        WorkspaceDownloadAppService downloads = new WorkspaceDownloadAppService(
                new WorkspaceFileTool(sandbox), mock(TrialAccess.class), facade, manifests);
        WorkspaceDownloadAppService.Downloadable file = downloads.resolveEntry(46L, entry.getId());
        assertEquals("legacy.html", file.fileName());
        assertEquals("old", Files.readString(file.path(), StandardCharsets.UTF_8));
        WorkspaceRunJournal.end(root);
    }

    /**
     * 取消外层：内层随父级关闭写入，晚到的上交不搬文件。
     */
    @Test
    void cancelOuterRejectsLateInnerWriteAndHandover() {
        WorkspaceScope root = planRoot(42L, 2L);
        WorkspaceScope nested = root.nested(WorkspaceRunKind.WORKFLOW, "7", "701");
        WorkspaceRunJournal.begin(root);
        WorkspaceRunJournal.enterNested(root);
        facade.write(nested.scopedSessionId(), "late.html",
                "late".getBytes(StandardCharsets.UTF_8), WorkspaceWriteMode.OVERWRITE, 0);

        WorkspaceRunJournal.abort(root);
        // 父级取消后，内层晚到的写入不能再改沙箱
        assertThrows(WorkspaceAccessException.class, () -> facade.write(nested.scopedSessionId(), "later.html",
                "later".getBytes(StandardCharsets.UTF_8), WorkspaceWriteMode.OVERWRITE, 0));
        WorkspaceRunJournal.exitNested(root);
        // 即使调用方误把内层列为已结算，也不得搬进父级或会话根
        assertEquals(0, new WorkspaceHandoverService(facade, manifests).handover(root, Set.of(nested)));
        assertFalse(Files.exists(sandbox.sessionRoot(root.scopedSessionId()).resolve("late.html")));
        assertFalse(Files.exists(sandbox.longTermSessionRoot(root.scopedSessionId()).resolve("late.html")));
        WorkspaceRunJournal.end(root);
        // 收尾移除记录后闸门仍保持关闭：真正的晚到回调不能因为 end 又获得写权限
        assertThrows(WorkspaceAccessException.class, () -> facade.write(nested.scopedSessionId(), "later.html",
                "later".getBytes(StandardCharsets.UTF_8), WorkspaceWriteMode.OVERWRITE, 0));
    }

    /**
     * 同一运行重复上交：返回与第一次相同的结果，不写第二份、不重复标冲突。
     */
    @Test
    void repeatedHandoverIsIdempotent() throws Exception {
        WorkspaceScope root = planRoot(43L, 3L);
        WorkspaceRunJournal.begin(root);
        WorkspaceRunJournal.success(root);
        facade.write(root.scopedSessionId(), "index.html",
                "done".getBytes(StandardCharsets.UTF_8), WorkspaceWriteMode.OVERWRITE, 0);
        WorkspaceHandoverService handover = new WorkspaceHandoverService(facade, manifests);

        assertEquals(1, handover.handover(root, Set.of(root)));
        assertEquals(1, handover.handover(root, Set.of(root)), "重复上交必须返回第一次的结果");
        handover.finish(root);
        Path sessionRoot = sandbox.longTermSessionRoot(root.scopedSessionId());
        try (var stream = Files.list(sessionRoot)) {
            assertEquals(List.of("index.html"), stream.map(path -> path.getFileName().toString()).toList());
        }
        assertEquals(1, manifests.allBySession(root.sessionKey()).size());
        WorkspaceRunJournal.end(root);
    }

    /**
     * 上交累计超过会话总容量时拒绝，错误带中文上限且不带主机路径。
     */
    @Test
    void handoverRejectsWhenSessionQuotaExceeded() throws Exception {
        WorkspaceLimitsProperties limits = new WorkspaceLimitsProperties();
        limits.setMaxSessionBytes(5);
        WorkspaceHandoverService handover = handoverWith(limits);
        WorkspaceScope root = planRoot(44L, 4L);
        Path sessionRoot = sandbox.longTermSessionRoot(root.scopedSessionId());
        Files.createDirectories(sessionRoot);
        Files.writeString(sessionRoot.resolve("old.txt"), "old", StandardCharsets.UTF_8);

        WorkspaceRunJournal.begin(root);
        WorkspaceRunJournal.success(root);
        facade.write(root.scopedSessionId(), "new.txt",
                "new!".getBytes(StandardCharsets.UTF_8), WorkspaceWriteMode.OVERWRITE, 0);

        WorkspaceAccessException rejected = assertThrows(WorkspaceAccessException.class,
                () -> handover.handover(root, Set.of(root)));
        assertTrue(rejected.getMessage().contains("会话工作区空间不足"), rejected.getMessage());
        assertFalse(rejected.getMessage().contains(ROOT.toString()), rejected.getMessage());
        assertFalse(Files.exists(sessionRoot.resolve("new.txt")), "超限不得落正式文件");
        WorkspaceRunJournal.end(root);
    }

    /**
     * 旧会话根上未登记的文件：补登记前读得到，补登记后进入清单，且不做物理搬迁。
     */
    @Test
    void legacySessionFileIsReadableBeforeRegistration() throws Exception {
        WorkspaceScope root = planRoot(45L, 5L);
        Path sessionRoot = sandbox.longTermSessionRoot(root.scopedSessionId());
        Files.createDirectories(sessionRoot);
        Files.writeString(sessionRoot.resolve("legacy.html"), "old", StandardCharsets.UTF_8);

        // 当前运行沙箱里没有这份文件，读取必须回落到旧会话根
        assertEquals("old", new String(facade.read(root.scopedSessionId(), "legacy.html", 1024),
                StandardCharsets.UTF_8));
        assertTrue(facade.exists(root.scopedSessionId(), "legacy.html"));

        new WorkspaceSeedService(facade, manifests).seed(root, "看一下 legacy.html", null);
        WorkspaceManifestEntry entry = manifests.activeByPath(root.sessionKey(), "legacy.html").orElseThrow();
        assertEquals("LEGACY", entry.getSourceRunKind());
        assertEquals("legacy.html", entry.getStoragePath());
        assertTrue(Files.isRegularFile(sessionRoot.resolve("legacy.html")), "补登记不得搬走原文件");
        WorkspaceRunJournal.end(root);
    }

    /**
     * 临时目录删除被占用时不抛：登记后由回收任务重试。
     */
    @Test
    void tempDirectoryDeletionFailureDoesNotBubble() throws Exception {
        WorkspaceScope root = planRoot(46L, 6L);
        Path sessionRoot = sandbox.longTermSessionRoot(root.scopedSessionId());
        Path runDir = sessionRoot.resolve(WorkspaceSandbox.RUN_DIR);
        Files.createDirectories(runDir);
        Path locked = runDir.resolve("locked.txt");
        Files.writeString(locked, "x", StandardCharsets.UTF_8);

        WorkspaceTempReclaimer reclaimer = new WorkspaceTempReclaimer(sandbox, new WorkspaceLimitsProperties());
        try (FileChannel ignored = FileChannel.open(locked, StandardOpenOption.WRITE)) {
            // Windows 上占用中的文件删不掉：回收入口只登记，不能把异常抛给会话关闭
            reclaimer.reclaim(root.scopedSessionId());
        }
        reclaimer.retryPending();
        assertFalse(Files.exists(runDir), "占用释放后回收任务应能删掉临时目录");
    }

    /**
     * 脱敏只挡主机绝对路径与 .run，虚拟路径和中文说明保持可读。
     */
    @Test
    void errorTextsHideHostPathsOnly() {
        String raw = "写入失败 D:\\workspace\\AgentHub\\.run\\trial-1\\a.html，"
                + "C:/tmp/b.html，/home/user/c.html，另见 /workspace/a.html";
        String safe = WorkspaceErrorTexts.scrub(raw);
        assertFalse(safe.contains("D:\\"), safe);
        assertFalse(safe.contains("C:/"), safe);
        assertFalse(safe.contains("/home/user"), safe);
        assertFalse(safe.contains(".run"), safe);
        assertTrue(safe.contains("/workspace/a.html"), safe);
        assertTrue(safe.contains("写入失败"), safe);
    }

    private WorkspaceHandoverService handoverWith(WorkspaceLimitsProperties limits) {
        return new WorkspaceHandoverService(facade, manifests, WorkspaceParentLock.noop(),
                new WorkspaceConflictService(facade, manifests), WorkspaceRenameAliases.NONE, limits);
    }

    private WorkspaceScope planRoot(long sessionId, long maId) {
        String base = "trial-" + sessionId;
        return WorkspaceScope.root(base, base, WorkspaceRunKind.PLAN, String.valueOf(maId),
                String.valueOf(sessionId));
    }

    /**
     * 延迟执行内层终态收口；用守护线程避免测试失败时把 JVM 挂住。
     *
     * @param delayMs 延迟毫秒数
     * @param action  到点执行的动作
     * @return 已启动的线程
     */
    private static Thread finishAfter(long delayMs, Runnable action) {
        Thread thread = new Thread(() -> {
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
            action.run();
        }, "nested-finisher");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    /**
     * 限时等待辅助线程收口；中断只恢复标记，不把测试异常盖掉。
     */
    private static void joinQuietly(Thread thread, long timeoutMs) {
        try {
            thread.join(timeoutMs);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private static void deleteTree(Path root) {
        if (!Files.exists(root)) {
            return;
        }
        try (var walk = Files.walk(root)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // 占用中的文件留给系统清理
                }
            });
        } catch (IOException ignored) {
            // 同上
        }
    }

    /**
     * 内存清单仓储：只实现本测试用到的读写语义。
     */
    private static final class InMemoryManifestRepository implements WorkspaceManifestRepository {

        private final Map<String, List<WorkspaceManifestEntry>> rows = new LinkedHashMap<>();
        /** 模拟数据库自增主键：下载按清单主键查找时不能是 null */
        private long nextId = 1L;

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
                    .filter(entry -> logicalPath.equals(entry.getLogicalPath()))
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
            if (entry.getId() == null) {
                entry.setId(nextId++);
            }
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
                if (logicalPath.equals(entry.getLogicalPath())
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
