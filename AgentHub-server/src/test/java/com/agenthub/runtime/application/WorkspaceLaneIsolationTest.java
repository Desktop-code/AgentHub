package com.agenthub.runtime.application;

import com.agenthub.runtime.application.workspace.WorkspaceActiveRunRegistry;
import com.agenthub.runtime.application.workspace.WorkspaceDownloadAppService;
import com.agenthub.runtime.application.workspace.WorkspaceHandoverService;
import com.agenthub.runtime.application.workspace.WorkspaceRunJournal;
import com.agenthub.runtime.application.workspace.WorkspaceSeedService;
import com.agenthub.runtime.domain.model.WorkspaceManifestEntry;
import com.agenthub.runtime.domain.model.WorkspaceRunKind;
import com.agenthub.runtime.domain.repository.WorkspaceManifestRepository;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceAccessException;
import com.agenthub.runtime.domain.service.ChildSubQueryInput;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceSandboxFacade;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceScope;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceWriteMode;
import com.agenthub.runtime.infra.agentscope.builtin.WorkspaceFileTool;
import com.agenthub.runtime.infra.agentscope.builtin.WorkspaceSandbox;
import com.agenthub.runtime.infra.sandbox.DefaultWorkspaceSandboxFacade;
import com.agenthub.runtime.infra.sandbox.WorkspaceLimitsProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
 * 单次运行内的线路工作区隔离。所属域：runtime 的 application 测试。
 *
 * <p>只落系统临时目录下的本测试根，不连数据库、不起 Spring；清单用内存替身。
 * 覆盖：并行线路互不可见、提示词隔离、临时目录上交 / 失败不回写、部分成功、
 * 内层运行不新开 trial-、运行中下载回落到当前沙箱、单文件 / 单沙箱限额。
 */
class WorkspaceLaneIsolationTest {

    private static final Path ROOT = Path.of(System.getProperty("java.io.tmpdir"),
            "agenthub_lane_isolation_" + UUID.randomUUID());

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
     * 并行无依赖的两条线各写同名文件：线路 2 的重写不能改到线路 1。
     */
    @Test
    void parallelLanesWriteTheirOwnSandboxOnly() {
        WorkspaceScope root = planRoot(11L, 3L);
        WorkspaceScope lane1 = root.lane(1, "writer");
        WorkspaceScope lane2 = root.lane(2, "reviewer");

        facade.write(lane1.scopedSessionId(), "tic-tac-toe.html",
                "lane-1".getBytes(StandardCharsets.UTF_8), WorkspaceWriteMode.OVERWRITE, 0);
        facade.write(lane2.scopedSessionId(), "tic-tac-toe.html",
                "lane-2".getBytes(StandardCharsets.UTF_8), WorkspaceWriteMode.OVERWRITE, 0);

        assertEquals("lane-1", read(lane1, "tic-tac-toe.html"));
        assertEquals("lane-2", read(lane2, "tic-tac-toe.html"));
        // 列目录只看得到本线路；兄弟线路的 .run 不出现
        assertTrue(facade.list(lane1.scopedSessionId(), 4, 100).stream()
                .anyMatch(item -> "tic-tac-toe.html".equals(item.relativePath())));
        assertFalse(facade.list(lane1.scopedSessionId(), 4, 100).stream()
                .anyMatch(item -> item.relativePath().startsWith(".run")));
    }

    /**
     * 隔离模式下成员只吃自己的子问与附件素材，不带父历史、兄弟正文和工具回执。
     */
    @Test
    void promptIsolationDropsSiblingAndToolHistory() {
        String modelUser = "【历史摘要】另一路已读取 tic-tac-toe.html 全文 5000 字符\n"
                + "【工具结果】workspaceReadFile 返回：<html>lane-1 正文</html>\n"
                + "【当前用户】\n帮我做一份文案审核，并顺手改一下 tic-tac-toe.html";
        ChildSubQueryInput.Result result = ChildSubQueryInput.resolve(modelUser,
                "帮我做一份文案审核，并顺手改一下 tic-tac-toe.html",
                "只审核线路 2 的文案", true, "附件：需求.pdf");

        assertEquals("只审核线路 2 的文案\n\n附件：需求.pdf", result.modelText());
        assertFalse(result.modelText().contains("lane-1 正文"));
        assertFalse(result.modelText().contains("workspaceReadFile"));
        assertFalse(result.modelText().contains("历史摘要"));
    }

    /**
     * 停等续跑 / 修复打回复用同一临时目录：同一作用域再次播种不覆盖已有改动。
     */
    @Test
    void seedIsSkippedWhenSameRunResumes() throws Exception {
        WorkspaceScope root = planRoot(19L, 12L);
        WorkspaceRunJournal.begin(root);
        Path sessionRoot = sandbox.longTermSessionRoot(root.scopedSessionId());
        Files.createDirectories(sessionRoot);
        Files.writeString(sessionRoot.resolve("a.html"), "seed", StandardCharsets.UTF_8);

        WorkspaceSeedService seed = new WorkspaceSeedService(facade, manifests);
        seed.seed(root, "继续改 a.html", null);
        assertEquals("seed", read(root, "a.html"));

        // 续跑前成员已经改过这个文件；再次进入同一运行不能从会话根重新灌一遍
        facade.write(root.scopedSessionId(), "a.html", "edited".getBytes(StandardCharsets.UTF_8),
                WorkspaceWriteMode.OVERWRITE, 0);
        seed.seed(root, "继续改 a.html", null);
        assertEquals("edited", read(root, "a.html"));
        WorkspaceRunJournal.end(root);
    }

    /**
     * 单路成功：先写临时目录，终态上交后文件出现在会话根，临时目录删除。
     */
    @Test
    void successfulRunHandsFilesBackAndRemovesTempDir() {
        WorkspaceScope root = planRoot(12L, 4L);
        WorkspaceRunJournal.begin(root);
        WorkspaceRunJournal.success(root);
        facade.write(root.scopedSessionId(), "index.html",
                "done".getBytes(StandardCharsets.UTF_8), WorkspaceWriteMode.OVERWRITE, 0);

        WorkspaceHandoverService handover = new WorkspaceHandoverService(facade, manifests);
        Path runPath = sandbox.sessionRoot(root.scopedSessionId());
        handover.handover(root, Set.of(root));
        handover.finish(root);

        Path sessionRoot = sandbox.longTermSessionRoot(root.scopedSessionId());
        assertTrue(Files.isRegularFile(sessionRoot.resolve("index.html")));
        assertFalse(Files.exists(runPath));
        WorkspaceRunJournal.end(root);
    }

    /**
     * 失败 / 取消不上交：临时目录里的完整文件不能冒到会话根。
     */
    @Test
    void failedRunDoesNotHandOverHalfProduct() {
        WorkspaceScope root = planRoot(13L, 5L);
        WorkspaceRunJournal.begin(root);
        facade.write(root.scopedSessionId(), "broken.html",
                "half".getBytes(StandardCharsets.UTF_8), WorkspaceWriteMode.OVERWRITE, 0);
        WorkspaceRunJournal.failure(root);
        WorkspaceRunJournal.abort(root);

        WorkspaceHandoverService handover = new WorkspaceHandoverService(facade, manifests);
        assertTrue(WorkspaceRunJournal.aborted(root));
        // 失败 / 中断后拒绝再写该沙箱，晚到的工具回调也改不了半成品
        assertThrows(WorkspaceAccessException.class, () -> facade.write(root.scopedSessionId(), "late.html",
                "late".getBytes(StandardCharsets.UTF_8), WorkspaceWriteMode.OVERWRITE, 0));
        // 调用方在 aborted 时不会调 handover；这里显式跳过并断言会话根干净
        assertFalse(Files.exists(sandbox.longTermSessionRoot(root.scopedSessionId()).resolve("broken.html")));
        WorkspaceRunJournal.end(root);
    }

    /**
     * 部分成功：只交已结算线路的脏文件；未改动的播种文件不回交，失败线路的产物不上交。
     */
    @Test
    void partialSuccessHandsOverOnlySettledDirtyFiles() {
        WorkspaceScope root = planRoot(14L, 6L);
        WorkspaceScope lane1 = root.lane(1, "writer");
        WorkspaceScope lane2 = root.lane(2, "reviewer");
        WorkspaceRunJournal.begin(root);
        WorkspaceRunJournal.baseline(root, Map.of("seed.css", sha256("same")));
        // 线路 1：未改动的播种文件 + 新建文件
        facade.write(lane1.scopedSessionId(), "seed.css",
                "same".getBytes(StandardCharsets.UTF_8), WorkspaceWriteMode.OVERWRITE, 0);
        facade.write(lane1.scopedSessionId(), "new.html",
                "new".getBytes(StandardCharsets.UTF_8), WorkspaceWriteMode.OVERWRITE, 0);
        // 线路 2 失败：脏文件不得上交
        facade.write(lane2.scopedSessionId(), "lane-2.html",
                "failed".getBytes(StandardCharsets.UTF_8), WorkspaceWriteMode.OVERWRITE, 0);
        WorkspaceRunJournal.success(lane1);
        WorkspaceRunJournal.failure(lane2);

        new WorkspaceHandoverService(facade, manifests).handover(root, Set.of(lane1));

        Path sessionRoot = sandbox.longTermSessionRoot(root.scopedSessionId());
        assertTrue(Files.isRegularFile(sessionRoot.resolve("new.html")));
        assertFalse(Files.exists(sessionRoot.resolve("lane-2.html")));
        assertFalse(Files.exists(sessionRoot.resolve("seed.css")));
        WorkspaceRunJournal.end(root);
    }

    /**
     * 内层运行只在本会话 / 本线路下领临时目录，不新开 trial- 兄弟目录；上交只进父沙箱。
     */
    @Test
    void nestedRunStaysInsideParentScope() {
        WorkspaceScope root = planRoot(15L, 7L);
        WorkspaceScope nested = root.nested(WorkspaceRunKind.WORKFLOW, "8", "901");
        Path rootPath = sandbox.sessionRoot(root.scopedSessionId());
        Path nestedPath = sandbox.sessionRoot(nested.scopedSessionId());

        assertTrue(nestedPath.startsWith(rootPath), "内层运行必须在父沙箱内");
        assertTrue(nestedPath.toString().contains(".run"));
        assertEquals(1, countTrialDirs(ROOT));

        WorkspaceRunJournal.begin(root);
        WorkspaceRunJournal.success(nested);
        facade.write(nested.scopedSessionId(), "sub.html",
                "nested".getBytes(StandardCharsets.UTF_8), WorkspaceWriteMode.OVERWRITE, 0);
        new WorkspaceHandoverService(facade, manifests).handover(root, Set.of(nested));

        // 父级未成功时，内层文件只到父沙箱，不出现在会话根
        assertTrue(Files.isRegularFile(rootPath.resolve("sub.html")));
        assertFalse(Files.exists(sandbox.longTermSessionRoot(root.scopedSessionId()).resolve("sub.html")));
        WorkspaceRunJournal.end(root);
    }

    /**
     * 运行中下载先找会话根，未上交时回落到当前线路沙箱，仍先做归属校验。
     */
    @Test
    void downloadResolvesActiveLaneBeforeHandover() throws Exception {
        WorkspaceScope root = planRoot(16L, 9L);
        WorkspaceScope lane = root.lane(1, "writer");
        facade.write(lane.scopedSessionId(), "now.html",
                "active".getBytes(StandardCharsets.UTF_8), WorkspaceWriteMode.OVERWRITE, 0);
        WorkspaceActiveRunRegistry.bind(16L, root);
        WorkspaceActiveRunRegistry.bind(16L, lane);
        try {
            WorkspaceDownloadAppService service = new WorkspaceDownloadAppService(
                    new WorkspaceFileTool(sandbox), mock(TrialAccess.class), facade);
            WorkspaceDownloadAppService.Downloadable file = service.resolve(16L, "now.html");
            assertEquals("active", Files.readString(file.path(), StandardCharsets.UTF_8));
        } finally {
            WorkspaceActiveRunRegistry.clear(16L);
        }
    }

    /**
     * 单文件 / 单沙箱超限时拒绝写入；错误文案只说上限，不带主机路径。
     */
    @Test
    void quotaRejectsWithFriendlyMessageWithoutHostPath() {
        WorkspaceLimitsProperties limits = new WorkspaceLimitsProperties();
        limits.setMaxFileBytes(8);
        limits.setMaxSandboxBytes(16);
        WorkspaceSandboxFacade limited = new DefaultWorkspaceSandboxFacade(sandbox,
                new com.agenthub.runtime.infra.sandbox.DirectorySandboxBackend(), null,
                com.agenthub.runtime.domain.service.sandbox.SandboxRuntime.directoryOnly(),
                new com.agenthub.runtime.infra.sandbox.SandboxProperties(), limits);
        WorkspaceScope root = planRoot(17L, 10L);

        WorkspaceAccessException ex = assertThrows(WorkspaceAccessException.class, () -> limited.write(
                root.scopedSessionId(), "big.html", "123456789".getBytes(StandardCharsets.UTF_8),
                WorkspaceWriteMode.OVERWRITE, 0));
        assertTrue(ex.getMessage().contains("单文件上限"), ex.getMessage());
        assertFalse(ex.getMessage().contains(ROOT.toString()), ex.getMessage());
    }

    /**
     * 现有路径闸门不因线路隔离放宽：`..`、绝对路径、盘符与脚本后缀仍拒绝。
     */
    @Test
    void pathGuardsStillRejectEscapeAndExecutable() {
        String scoped = planRoot(18L, 11L).scopedSessionId();
        assertThrows(WorkspaceAccessException.class,
                () -> facade.write(scoped, "../evil.txt", "x".getBytes(StandardCharsets.UTF_8),
                        WorkspaceWriteMode.OVERWRITE, 0));
        assertThrows(WorkspaceAccessException.class,
                () -> facade.write(scoped, "/etc/passwd", "x".getBytes(StandardCharsets.UTF_8),
                        WorkspaceWriteMode.OVERWRITE, 0));
        assertThrows(WorkspaceAccessException.class,
                () -> facade.write(scoped, "C:/Windows/evil.txt", "x".getBytes(StandardCharsets.UTF_8),
                        WorkspaceWriteMode.OVERWRITE, 0));
        assertThrows(WorkspaceAccessException.class,
                () -> facade.write(scoped, "run.sh", "x".getBytes(StandardCharsets.UTF_8),
                        WorkspaceWriteMode.OVERWRITE, 0));
        assertThrows(WorkspaceAccessException.class,
                () -> facade.write(scoped, ".run/evil.txt", "x".getBytes(StandardCharsets.UTF_8),
                        WorkspaceWriteMode.OVERWRITE, 0));
    }

    /**
     * 线路播种只按提示词点名拷：被点名的会话文件（连带同批产物）进线路，
     * 未点名的文件不会静默灌进来，兄弟线路也看不到。
     */
    @Test
    void laneSeedingCopiesOnlyMentionedFiles() throws Exception {
        WorkspaceScope root = planRoot(20L, 13L);
        WorkspaceRunJournal.begin(root);
        Path sessionRoot = sandbox.longTermSessionRoot(root.scopedSessionId());
        Files.createDirectories(sessionRoot);
        Files.writeString(sessionRoot.resolve("tic-tac-toe.html"), "old", StandardCharsets.UTF_8);
        Files.createDirectories(sessionRoot.resolve("notes"));
        Files.writeString(sessionRoot.resolve("notes/unrelated.md"), "x", StandardCharsets.UTF_8);

        WorkspaceSeedService seed = new WorkspaceSeedService(facade, manifests);
        // 本轮开始：登记会话已有文件并播到运行根
        seed.seed(root, "帮我审核 tic-tac-toe.html", null);
        WorkspaceScope lane1 = root.lane(1, "reviewer");
        seed.seedLane(lane1, "只审核 tic-tac-toe.html", null);

        Path laneRoot = sandbox.sessionRoot(lane1.scopedSessionId());
        assertTrue(Files.isRegularFile(laneRoot.resolve("tic-tac-toe.html")));
        assertFalse(Files.exists(laneRoot.resolve("notes/unrelated.md")));
        // 播种只写线路临时目录，会话根保持原样
        assertTrue(Files.isRegularFile(sessionRoot.resolve("tic-tac-toe.html")));
        WorkspaceRunJournal.end(root);
    }

    /**
     * 依赖满足后上游产物拷进下游线路；上交前不得出现在会话根。
     */
    @Test
    void dependentLaneReceivesUpstreamProduct() {
        WorkspaceScope root = planRoot(21L, 14L);
        WorkspaceRunJournal.begin(root);
        WorkspaceScope writer = root.lane(1, "writer");
        WorkspaceScope reviewer = root.lane(2, "reviewer");
        facade.write(writer.scopedSessionId(), "tic-tac-toe.html",
                "new".getBytes(StandardCharsets.UTF_8), WorkspaceWriteMode.OVERWRITE, 0);

        new WorkspaceSeedService(facade, manifests)
                .seedLane(reviewer, "审核 tic-tac-toe.html", List.of(writer));

        assertEquals("new", read(reviewer, "tic-tac-toe.html"));
        assertFalse(Files.exists(sandbox.longTermSessionRoot(root.scopedSessionId())
                .resolve("tic-tac-toe.html")));
        WorkspaceRunJournal.end(root);
    }

    /**
     * 续跑时线路沙箱已有成员改动：不得再从会话根重新播种覆盖。
     */
    @Test
    void resumedLaneDoesNotReseedOverMemberEdits() throws Exception {
        WorkspaceScope root = planRoot(22L, 15L);
        WorkspaceRunJournal.begin(root);
        Path sessionRoot = sandbox.longTermSessionRoot(root.scopedSessionId());
        Files.createDirectories(sessionRoot);
        Files.writeString(sessionRoot.resolve("a.html"), "seed", StandardCharsets.UTF_8);
        WorkspaceSeedService seed = new WorkspaceSeedService(facade, manifests);
        seed.seed(root, "改 a.html", null);
        WorkspaceScope lane = root.lane(1, "writer");
        seed.seedLane(lane, "改 a.html", null);
        facade.write(lane.scopedSessionId(), "a.html", "edited".getBytes(StandardCharsets.UTF_8),
                WorkspaceWriteMode.OVERWRITE, 0);
        WorkspaceRunJournal.end(root);

        // 续跑：新一轮结算记录，但沿用同一个临时目录
        WorkspaceRunJournal.begin(root);
        seed.seedLane(lane, "改 a.html", null);
        assertEquals("edited", read(lane, "a.html"));
        WorkspaceRunJournal.end(root);
    }

    /**
     * 线路根就是沙箱根：虚拟路径只认短名，{@code lane-N}、{@code .run}、{@code .history}
     * 既不出现在列表里，也不能被读穿；带不带 {@code /workspace/} 前缀都拒绝。
     */
    @Test
    void virtualPathsHideAndRejectLaneDirectories() throws Exception {
        WorkspaceScope root = planRoot(23L, 16L);
        WorkspaceScope lane1 = root.lane(1, "writer");
        WorkspaceScope lane2 = root.lane(2, "reviewer");
        facade.write(lane2.scopedSessionId(), "tic-tac-toe.html",
                "sibling".getBytes(StandardCharsets.UTF_8), WorkspaceWriteMode.OVERWRITE, 0);

        // 模拟历史遗留：线路根里真的出现了 lane-2 / .run 这类内部目录，列表也必须隐藏
        Path laneRoot = sandbox.sessionRoot(lane1.scopedSessionId());
        Files.createDirectories(laneRoot.resolve("lane-2"));
        Files.writeString(laneRoot.resolve("lane-2/tic-tac-toe.html"), "sneak", StandardCharsets.UTF_8);
        Files.createDirectories(laneRoot.resolve(".run"));

        List<String> visible = facade.list(lane1.scopedSessionId(), 4, 100).stream()
                .map(item -> item.relativePath().replace('\\', '/'))
                .toList();
        assertTrue(visible.stream().noneMatch(path -> path.startsWith("lane-")), visible.toString());
        assertTrue(visible.stream().noneMatch(path -> path.startsWith(".run")), visible.toString());

        WorkspaceAccessException relative = assertThrows(WorkspaceAccessException.class,
                () -> read(lane1, "lane-2/tic-tac-toe.html"));
        assertTrue(relative.getMessage().contains("保留"), relative.getMessage());
        WorkspaceAccessException virtual = assertThrows(WorkspaceAccessException.class,
                () -> read(lane1, "/workspace/lane-2/tic-tac-toe.html"));
        assertTrue(virtual.getMessage().contains("保留"), virtual.getMessage());
        assertThrows(WorkspaceAccessException.class, () -> read(lane1, ".run/anything.txt"));
        // 兄弟线路本身也读不到：lane-1 的根下没有 lane-2 的真实文件
        assertThrows(WorkspaceAccessException.class, () -> read(lane1, "../lane-2/tic-tac-toe.html"));
    }

    /**
     * 成功上交只把短名文件平铺到会话根：不得把 {@code lane-N} 当产物抬上去，
     * 清掉临时目录后会话根也不留空 {@code .run}。
     */
    @Test
    void handoverFlattensShortNamesAndRemovesEmptyRun() throws Exception {
        WorkspaceScope root = planRoot(24L, 17L);
        WorkspaceScope lane3 = root.lane(3, "late_writer");
        WorkspaceRunJournal.begin(root);
        WorkspaceRunJournal.success(root);
        WorkspaceRunJournal.success(lane3);
        // 线路 3 写了产物；运行根下同时存在 lane-3 目录（历史 bug 的来源）
        facade.write(lane3.scopedSessionId(), "tic-tac-toe.html",
                "game".getBytes(StandardCharsets.UTF_8), WorkspaceWriteMode.OVERWRITE, 0);
        Path runRoot = sandbox.sessionRoot(root.scopedSessionId());
        Files.createDirectories(runRoot.resolve("lane-3"));
        Files.writeString(runRoot.resolve("lane-3/tic-tac-toe.html"), "game", StandardCharsets.UTF_8);

        WorkspaceHandoverService handover = new WorkspaceHandoverService(facade, manifests);
        handover.handover(root, Set.of(root, lane3));
        handover.finish(root);

        Path sessionRoot = sandbox.longTermSessionRoot(root.scopedSessionId());
        assertTrue(Files.isRegularFile(sessionRoot.resolve("tic-tac-toe.html")));
        assertFalse(Files.exists(sessionRoot.resolve("lane-3")), "会话根不得出现 lane-N 文件夹");
        assertFalse(Files.exists(sessionRoot.resolve(".run")), "成功后不得留下空的 .run");
        WorkspaceRunJournal.end(root);
    }

    /**
     * 失败 / 超时不交半成品，上一份成功结果保持原样。
     */
    @Test
    void failedRunKeepsPreviousSuccessIntact() throws Exception {
        WorkspaceScope root = planRoot(25L, 18L);
        Path sessionRoot = sandbox.longTermSessionRoot(root.scopedSessionId());
        Files.createDirectories(sessionRoot);
        Files.writeString(sessionRoot.resolve("index.html"), "previous", StandardCharsets.UTF_8);

        WorkspaceRunJournal.begin(root);
        facade.write(root.scopedSessionId(), "index.html",
                "half".getBytes(StandardCharsets.UTF_8), WorkspaceWriteMode.OVERWRITE, 0);
        WorkspaceRunJournal.failure(root);
        WorkspaceRunJournal.abort(root);
        // 调用方在 aborted 时不上交；即使误调 handover 也不该带出半成品
        new WorkspaceHandoverService(facade, manifests).handover(root, Set.of());

        assertEquals("previous", Files.readString(sessionRoot.resolve("index.html"), StandardCharsets.UTF_8));
        WorkspaceRunJournal.end(root);
    }

    private WorkspaceScope planRoot(long sessionId, long maId) {
        String base = "trial-" + sessionId;
        return WorkspaceScope.root(base, base, WorkspaceRunKind.PLAN, String.valueOf(maId),
                String.valueOf(sessionId));
    }

    private String read(WorkspaceScope scope, String fileName) {
        return new String(facade.read(scope.scopedSessionId(), fileName, 1024 * 1024), StandardCharsets.UTF_8);
    }

    private static String sha256(String text) {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            return java.util.HexFormat.of().formatHex(
                    digest.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static long countTrialDirs(Path sessionRoot) {        try (var stream = Files.list(sessionRoot)) {
            return stream.filter(Files::isDirectory)
                    .filter(path -> path.getFileName().toString().startsWith("trial-"))
                    .count();
        } catch (IOException ex) {
            return -1;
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
