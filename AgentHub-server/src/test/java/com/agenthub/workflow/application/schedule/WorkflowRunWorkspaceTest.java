package com.agenthub.workflow.application.schedule;

import com.agenthub.runtime.application.workspace.WorkspaceActiveRunRegistry;
import com.agenthub.runtime.application.workspace.WorkspaceHandoverService;
import com.agenthub.runtime.application.workspace.WorkspaceSeedService;
import com.agenthub.runtime.domain.model.WorkspaceManifestEntry;
import com.agenthub.runtime.domain.model.WorkspaceRunKind;
import com.agenthub.runtime.domain.repository.WorkspaceManifestRepository;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceSandboxFacade;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceScope;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceScopeContext;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceWriteMode;
import com.agenthub.runtime.infra.agentscope.builtin.WorkspaceSandbox;
import com.agenthub.runtime.infra.sandbox.DefaultWorkspaceSandboxFacade;
import com.agenthub.workflow.domain.model.WorkflowRun;
import com.agenthub.workflow.domain.repository.WorkflowRunRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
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
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 工作流共享运行目录。所属域：workflow 的 application 测试。
 *
 * <p>只落系统临时目录，不连数据库、不起 Spring。覆盖：节点共用
 * {@code .run/workflow-{工作流主键}-{运行编号}}、续跑不覆盖已写文件、
 * 等待回复不上交、整段成功才交到会话根、失败不上交、外层作用域会被还原。
 */
class WorkflowRunWorkspaceTest {

    private static final Path ROOT = Path.of(System.getProperty("java.io.tmpdir"),
            "agenthub_wf_workspace_" + UUID.randomUUID());

    private final WorkspaceSandbox sandbox = new WorkspaceSandbox(ROOT.toString());
    private final WorkspaceSandboxFacade facade = DefaultWorkspaceSandboxFacade.directoryOnly(sandbox);
    private final InMemoryManifestRepository manifests = new InMemoryManifestRepository();
    private final Map<Long, WorkflowRun> stored = new LinkedHashMap<>();

    private WorkflowRunRepository runs;
    private WorkflowRunWorkspace workspace;

    /**
     * 仓储按主键回读同一份运行对象，收口才能看见用例刚写下的状态。
     */
    @BeforeEach
    void setUp() {
        runs = mock(WorkflowRunRepository.class);
        when(runs.findById(anyLong())).thenAnswer(invocation ->
                Optional.ofNullable(stored.get(invocation.getArgument(0))));
        WorkspaceSeedService seed = new WorkspaceSeedService(facade, manifests);
        WorkspaceHandoverService handover = new WorkspaceHandoverService(facade, manifests);
        workspace = new WorkflowRunWorkspace(runs, seed, handover, facade);
    }

    /** 每个用例清自己的临时根、线程作用域和活动运行登记。 */
    @AfterEach
    void cleanup() {
        WorkspaceScopeContext.clear();
        WorkspaceActiveRunRegistry.clear(994L);
        WorkspaceActiveRunRegistry.clear(995L);
        for (WorkflowRun run : stored.values()) {
            workspace.discard(run);
        }
        deleteTree(ROOT);
    }

    /**
     * 续跑仍用 workflow-8-10，不把会话根的旧内容灌回去；等回复时会话根不变，成功后才交上去。
     */
    @Test
    @DisplayName("续跑沿用同一目录，等待不上交，成功才交到会话根")
    void resumeKeepsSharedDirAndPromotesOnlyOnSuccess() throws Exception {
        WorkflowRun run = remember(run(10L, 8L, 994L));
        run.setInputJson("{\"query\":\"请修改 gomoku.html\"}");
        run.setStatus("RUNNING");
        Path sessionRoot = sandbox.longTermSessionRoot("trial-994");
        Files.writeString(sessionRoot.resolve("gomoku.html"), "from-root", StandardCharsets.UTF_8);

        Path[] runDir = new Path[1];
        workspace.around(run, () -> {
            WorkspaceScope current = WorkspaceScopeContext.current();
            assertThat(current).isNotNull();
            assertThat(current.runCode()).isEqualTo("8");
            assertThat(current.runId()).isEqualTo("10");
            runDir[0] = sandbox.sessionRoot(current.scopedSessionId());
            assertThat(runDir[0].getFileName().toString()).isEqualTo("workflow-8-10");
            facade.write(current.scopedSessionId(), "gomoku.html",
                    "edited".getBytes(StandardCharsets.UTF_8), WorkspaceWriteMode.OVERWRITE, 0);
            run.setStatus("WAITING_REPLY");
        });

        assertThat(Files.readString(sessionRoot.resolve("gomoku.html"), StandardCharsets.UTF_8))
                .isEqualTo("from-root");
        assertThat(Files.readString(runDir[0].resolve("gomoku.html"), StandardCharsets.UTF_8))
                .isEqualTo("edited");
        assertThat(WorkspaceActiveRunRegistry.get(994L)).isNull();

        workspace.around(run, () -> {
            WorkspaceScope current = WorkspaceScopeContext.current();
            assertThat(current.runCode()).isEqualTo("8");
            assertThat(current.runId()).isEqualTo("10");
            assertThat(read(current, "gomoku.html")).isEqualTo("edited");
            run.setStatus("SUCCESS");
        });

        assertThat(Files.readString(sessionRoot.resolve("gomoku.html"), StandardCharsets.UTF_8))
                .isEqualTo("edited");
        assertThat(Files.exists(runDir[0])).isFalse();
    }

    /** 失败终态留下临时目录，会话根不出现这次新写的文件。 */
    @Test
    @DisplayName("失败不上交，文件留在共享目录")
    void failureDoesNotPromote() throws Exception {
        WorkflowRun run = remember(run(11L, 8L, 995L));
        run.setStatus("RUNNING");
        run.setInputJson("{}");
        Path[] runDir = new Path[1];
        workspace.around(run, () -> {
            WorkspaceScope current = WorkspaceScopeContext.current();
            runDir[0] = sandbox.sessionRoot(current.scopedSessionId());
            facade.write(current.scopedSessionId(), "half.html",
                    "half".getBytes(StandardCharsets.UTF_8), WorkspaceWriteMode.OVERWRITE, 0);
            run.setStatus("FAILED");
        });

        Path sessionRoot = sandbox.longTermSessionRoot("trial-995");
        assertThat(Files.exists(sessionRoot.resolve("half.html"))).isFalse();
        assertThat(Files.readString(runDir[0].resolve("half.html"), StandardCharsets.UTF_8))
                .isEqualTo("half");
    }

    /** 外层已经绑了方案作用域时，工作流只临时换上自己的目录，退出后还原，不清外层登记。 */
    @Test
    @DisplayName("外层作用域在工作流结束后还原")
    void restoresOuterScope() {
        WorkflowRun run = remember(run(12L, 8L, 994L));
        run.setStatus("FAILED");
        run.setInputJson("{}");
        WorkspaceScope outer = WorkspaceScope.root("trial-994", "trial-994",
                WorkspaceRunKind.PLAN, "3", "1");
        WorkspaceScopeContext.bind(outer);
        WorkspaceActiveRunRegistry.bind(994L, outer);
        try {
            workspace.around(run, () -> {
                WorkspaceScope current = WorkspaceScopeContext.current();
                assertThat(current.kind()).isEqualTo(WorkspaceRunKind.WORKFLOW);
                assertThat(current.runCode()).isEqualTo("8");
                assertThat(current.chainKey()).isNotEqualTo(outer.chainKey());
            });
            assertThat(WorkspaceScopeContext.current().chainKey()).isEqualTo(outer.chainKey());
            assertThat(WorkspaceActiveRunRegistry.get(994L)).isNotNull();
        } finally {
            WorkspaceScopeContext.clear();
            WorkspaceActiveRunRegistry.clear(994L);
        }
    }

    private WorkflowRun remember(WorkflowRun run) {
        stored.put(run.getId(), run);
        return run;
    }

    private static WorkflowRun run(long runId, long workflowId, long sessionId) {
        WorkflowRun run = new WorkflowRun();
        run.setId(runId);
        run.setWorkflowId(workflowId);
        run.setWorkbenchSessionId(sessionId);
        return run;
    }

    private String read(WorkspaceScope scope, String name) {
        return new String(facade.read(scope.scopedSessionId(), name, 1024 * 1024), StandardCharsets.UTF_8);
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
     * 内存清单：只给这次播种和上交用，不连数据库。
     */
    private static final class InMemoryManifestRepository implements WorkspaceManifestRepository {

        private final Map<String, List<WorkspaceManifestEntry>> rows = new LinkedHashMap<>();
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
