package com.agenthub.runtime.application.workspace;

import com.agenthub.common.error.BizException;
import com.agenthub.runtime.application.TrialAccess;
import com.agenthub.runtime.domain.model.WorkspaceRunKind;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceSandboxFacade;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceScope;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceWriteMode;
import com.agenthub.runtime.infra.agentscope.builtin.WorkspaceFileTool;
import com.agenthub.runtime.infra.agentscope.builtin.WorkspaceSandbox;
import com.agenthub.runtime.infra.sandbox.DefaultWorkspaceSandboxFacade;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * 下载按文件当前所在位置取字节。所属域：runtime 的 application 测试。
 *
 * <p>不连数据库、不起 Spring。覆盖：工作流停住后从共享运行目录取、
 * 已经上交的走会话根、后来改过的取当前内容、方案线路用同一套取法、
 * 不提前拷到会话根、不删临时目录、拒绝绝对路径和 {@code ..}。
 */
class WorkspaceDownloadLocationTest {

    private static final Path ROOT = Path.of(System.getProperty("java.io.tmpdir"),
            "agenthub_download_location_" + java.util.UUID.randomUUID());

    private final WorkspaceSandbox sandbox = new WorkspaceSandbox(ROOT.toString());
    private final WorkspaceSandboxFacade facade = DefaultWorkspaceSandboxFacade.directoryOnly(sandbox);
    private final TrialAccess access = mock(TrialAccess.class);

    /**
     * 只清本类的临时根和用过的活动运行登记。
     */
    @AfterEach
    void cleanup() throws IOException {
        for (long sessionId = 9101L; sessionId <= 9110L; sessionId++) {
            WorkspaceActiveRunRegistry.clear(sessionId);
        }
        if (Files.exists(ROOT)) {
            try (var walk = Files.walk(ROOT)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                    try {
                        Files.deleteIfExists(path);
                    } catch (IOException ignored) {
                        // 占用中的文件留给系统清理
                    }
                });
            }
        }
    }

    /**
     * 工作流停在人工审批：登记已清掉，文件只在共享运行目录里，下载应取到当前内容。
     */
    @Test
    @DisplayName("停住后从共享运行目录下载，不提前上交也不删目录")
    void pausedWorkflowDownloadsSharedRunFile() throws Exception {
        long sessionId = 9101L;
        WorkspaceScope scope = workflow(sessionId, "68", "10");
        Path runFile = write(scope, "index.html", "draft-html");
        WorkspaceActiveRunRegistry.clear(sessionId);

        WorkspaceDownloadAppService.Downloadable file = service().resolve(sessionId, "index.html");

        assertEquals("draft-html", Files.readString(file.path(), StandardCharsets.UTF_8));
        assertEquals("index.html", file.fileName());
        assertFalse(file.fileName().contains(".run"));
        assertTrue(normalized(file.path()).contains("/.run/workflow-68-10/index.html"));
        assertFalse(Files.exists(sessionRoot(sessionId).resolve("index.html")), "下载不能把文件拷到会话根");
        assertEquals("draft-html", Files.readString(runFile, StandardCharsets.UTF_8), "下载不能清掉运行目录里的文件");
        verify(access).requireWorkspace(sessionId);
    }

    /**
     * 会话根上还有上一轮交上去的旧文件；这次运行又改过，应下到运行目录里的新内容。
     */
    @Test
    @DisplayName("同一文件后来改过，下载当前内容")
    void revisedRunFileBeatsOlderSessionRoot() throws Exception {
        long sessionId = 9102L;
        Path rootFile = sessionRoot(sessionId).resolve("index.html");
        Files.writeString(rootFile, "old-root");
        stamp(rootFile, 10_000L);
        WorkspaceScope scope = workflow(sessionId, "68", "11");
        Path runFile = write(scope, "index.html", "first");
        Files.writeString(runFile, "revised");
        stamp(runFile, 20_000L);
        WorkspaceActiveRunRegistry.clear(sessionId);

        WorkspaceDownloadAppService.Downloadable file = service().resolve(sessionId, "index.html");

        assertEquals("revised", Files.readString(file.path(), StandardCharsets.UTF_8));
        assertEquals("old-root", Files.readString(rootFile, StandardCharsets.UTF_8));
        assertEquals("revised", Files.readString(runFile, StandardCharsets.UTF_8));
    }

    /**
     * 上交之后会话根更新、临时目录里若还留着更早的一份，下载走会话根。
     */
    @Test
    @DisplayName("已经上交的文件从会话根下载")
    void handedOverFileComesFromSessionRoot() throws Exception {
        long sessionId = 9103L;
        WorkspaceScope scope = workflow(sessionId, "68", "12");
        Path runFile = write(scope, "index.html", "before-handover");
        stamp(runFile, 10_000L);
        Path rootFile = sessionRoot(sessionId).resolve("index.html");
        Files.writeString(rootFile, "handed");
        stamp(rootFile, 30_000L);
        WorkspaceActiveRunRegistry.clear(sessionId);

        WorkspaceDownloadAppService.Downloadable file = service().resolve(sessionId, "index.html");

        assertEquals("handed", Files.readString(file.path(), StandardCharsets.UTF_8));
        assertEquals("index.html", file.fileName());
        assertTrue(Files.exists(runFile), "下载不删临时目录");
    }

    /**
     * 同一次会话里留下两份运行目录时，取修改时间更新的那份，不按某一个运行编号写死。
     */
    @Test
    @DisplayName("多份运行目录里取当前内容")
    void newerRunDirectoryWins() throws Exception {
        long sessionId = 9104L;
        Path older = write(workflow(sessionId, "68", "9"), "index.html", "earlier");
        Path newer = write(workflow(sessionId, "70", "15"), "index.html", "current");
        stamp(older, 10_000L);
        stamp(newer, 40_000L);
        WorkspaceActiveRunRegistry.clear(sessionId);

        WorkspaceDownloadAppService.Downloadable file = service().resolve(sessionId, "index.html");

        assertEquals("current", Files.readString(file.path(), StandardCharsets.UTF_8));
        assertTrue(normalized(file.path()).contains("/.run/workflow-70-15/"));
    }

    /**
     * 方案线路与工作流同一套取法：登记清掉后仍从线路目录取，短名不含运行目录。
     */
    @Test
    @DisplayName("方案线路文件用同一套取法")
    void planLaneUsesSameLookup() throws Exception {
        long sessionId = 9105L;
        WorkspaceScope lane = plan(sessionId, "3").lane(1, "writer");
        write(lane, "now.html", "from-lane");
        WorkspaceActiveRunRegistry.clear(sessionId);

        WorkspaceDownloadAppService.Downloadable file = service().resolve(sessionId, "now.html");

        assertEquals("from-lane", Files.readString(file.path(), StandardCharsets.UTF_8));
        assertEquals("now.html", file.fileName());
        assertTrue(normalized(file.path()).contains("/lane-1/now.html"));
        assertFalse(Files.exists(sessionRoot(sessionId).resolve("now.html")));
    }

    /**
     * 子目录里的文件按相对短名取，下载名只保留末段。
     */
    @Test
    @DisplayName("子目录文件仍只显示短文件名")
    void nestedRelativeNameStaysShort() throws Exception {
        long sessionId = 9106L;
        write(workflow(sessionId, "8", "4"), "css/site.css", "body{}");
        WorkspaceActiveRunRegistry.clear(sessionId);

        WorkspaceDownloadAppService.Downloadable file = service().resolve(sessionId, "css/site.css");

        assertEquals("body{}", Files.readString(file.path(), StandardCharsets.UTF_8));
        assertEquals("site.css", file.fileName());
    }

    /**
     * 回执目录里的同名文件不是用户产物，不能因为时间更新就盖过运行目录里的那份。
     */
    @Test
    @DisplayName("不把平台回执目录当成下载位置")
    void receiptDirectoryIsNotADownloadLocation() throws Exception {
        long sessionId = 9107L;
        Path runFile = write(workflow(sessionId, "68", "10"), "index.html", "real");
        stamp(runFile, 10_000L);
        Path decoy = sessionRoot(sessionId).resolve(".run").resolve(".ah-receipts").resolve("abc")
                .resolve("index.html");
        Files.createDirectories(decoy.getParent());
        Files.writeString(decoy, "receipt");
        stamp(decoy, 90_000L);
        WorkspaceActiveRunRegistry.clear(sessionId);

        WorkspaceDownloadAppService.Downloadable file = service().resolve(sessionId, "index.html");

        assertEquals("real", Files.readString(file.path(), StandardCharsets.UTF_8));
    }

    /**
     * 前端不能传绝对路径、{@code ..} 或把 {@code .run} 当成下载位置。
     */
    @Test
    @DisplayName("拒绝绝对路径、穿越和 .run 位置名")
    void rejectsEscapeAndRunPath() {
        long sessionId = 9108L;
        WorkspaceDownloadAppService downloads = service();
        assertThrows(BizException.class, () -> downloads.resolve(sessionId, "../secret.txt"));
        assertThrows(BizException.class, () -> downloads.resolve(sessionId, "C:/Windows/win.ini"));
        BizException reserved = assertThrows(BizException.class,
                () -> downloads.resolve(sessionId, ".run/workflow-68-10/index.html"));
        assertFalse(reserved.getMessage().contains(ROOT.toString()));
    }

    /**
     * 还没生成的短名仍报不存在，不因为查找去创建文件。
     */
    @Test
    @DisplayName("文件不存在时不创建")
    void missingFileIsNotCreated() throws Exception {
        long sessionId = 9109L;
        BizException ex = assertThrows(BizException.class, () -> service().resolve(sessionId, "missing.html"));
        assertEquals("文件不存在，可能已被清理或尚未生成。", ex.getMessage());
        assertFalse(Files.exists(sessionRoot(sessionId).resolve("missing.html")));
    }

    /**
     * @return 绑定了本测试沙箱的下载服务；归属用空替身，由用例自行核对是否调用
     */
    private WorkspaceDownloadAppService service() {
        return new WorkspaceDownloadAppService(new WorkspaceFileTool(sandbox), access, facade);
    }

    /**
     * @param sessionId  会话主键
     * @param workflowId 工作流主键，进目录名
     * @param runId      运行编号，进目录名
     * @return 这次运行的共享作用域
     */
    private static WorkspaceScope workflow(long sessionId, String workflowId, String runId) {
        String base = "trial-" + sessionId;
        return WorkspaceScope.root(base, base, WorkspaceRunKind.WORKFLOW, workflowId, runId);
    }

    /**
     * @param sessionId 会话主键
     * @param planId    方案主键
     * @return 方案运行根
     */
    private static WorkspaceScope plan(long sessionId, String planId) {
        String base = "trial-" + sessionId;
        return WorkspaceScope.root(base, base, WorkspaceRunKind.PLAN, planId, String.valueOf(sessionId));
    }

    /**
     * 把正文写进运行沙箱，返回宿主上的文件路径。
     *
     * @param scope 运行作用域
     * @param name  相对短名，可带子目录
     * @param body  正文
     * @return 宿主文件
     */
    private Path write(WorkspaceScope scope, String name, String body) {
        facade.write(scope.scopedSessionId(), name, body.getBytes(StandardCharsets.UTF_8),
                WorkspaceWriteMode.OVERWRITE, 0);
        Path path = sandbox.sessionRoot(scope.scopedSessionId());
        for (String part : name.split("/")) {
            path = path.resolve(part);
        }
        return path;
    }

    /**
     * @param sessionId 会话主键
     * @return 会话长期根；不存在时创建，方便直接放一份已上交的文件
     */
    private Path sessionRoot(long sessionId) throws IOException {
        return sandbox.longTermSessionRoot("trial-" + sessionId);
    }

    /**
     * 固定修改时间，避免依赖文件系统的时间精度。
     *
     * @param path   已存在的文件
     * @param millis 距纪元的毫秒
     */
    private static void stamp(Path path, long millis) throws IOException {
        Files.setLastModifiedTime(path, FileTime.fromMillis(millis));
    }

    /**
     * @param path 宿主路径
     * @return 统一成正斜杠，方便断言目录段
     */
    private static String normalized(Path path) {
        return path.toString().replace('\\', '/');
    }
}
