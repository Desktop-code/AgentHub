package com.agenthub.runtime.application.workspace;

import com.agenthub.common.error.BizException;
import com.agenthub.runtime.api.dto.WorkspaceConflictReceiptResp;
import com.agenthub.runtime.application.TrialAccess;
import com.agenthub.runtime.application.TrialEventWriter;
import com.agenthub.runtime.domain.model.RunEvent;
import com.agenthub.runtime.domain.model.RunSession;
import com.agenthub.runtime.domain.model.WorkspaceManifestEntry;
import com.agenthub.runtime.domain.model.WorkspaceRunKind;
import com.agenthub.runtime.domain.repository.RunEventRepository;
import com.agenthub.runtime.domain.repository.RunSessionRepository;
import com.agenthub.runtime.domain.repository.WorkspaceManifestRepository;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceParentLock;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceSandboxFacade;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceScope;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceWriteMode;
import com.agenthub.runtime.infra.agentscope.TrialProperties;
import com.agenthub.runtime.infra.agentscope.builtin.WorkspaceSandbox;
import com.agenthub.runtime.infra.sandbox.DefaultWorkspaceSandboxFacade;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 冲突回执写会话正本。所属域：runtime 的 application 测试。
 *
 * <p>钉住本刀口径：选完之后除了解除冲突，还要把同一份回执（方式、签名、文案、真实落盘的新名）
 * 追加成 {@code workspace_conflict} 事件，刷新 / 回放才能像成员选项卡一样重建；
 * 画布调试的运行没有会话正本，只返回回执、不写事件。
 */
class WorkspaceConflictReceiptTest {

    private static final String SESSION_KEY = "trial-858";
    private static final long SESSION_ID = 858L;

    @TempDir
    Path tempDir;

    private WorkspaceSandbox sandbox;
    private WorkspaceSandboxFacade facade;
    private InMemoryManifestRepository manifests;
    private InMemoryRunEvents events;
    private final ObjectMapper json = new ObjectMapper();
    private WorkspaceConflictService conflicts;
    private WorkspaceConflictAppService app;
    private final List<WorkspaceScope> started = new ArrayList<>();

    /**
     * 每个用例独立随机根与内存清单 / 事件；只用真实冲突服务，不起 Spring。
     */
    @BeforeEach
    void setUp() {
        sandbox = new WorkspaceSandbox(tempDir.toString());
        facade = DefaultWorkspaceSandboxFacade.directoryOnly(sandbox);
        manifests = new InMemoryManifestRepository();
        events = new InMemoryRunEvents();
        conflicts = new WorkspaceConflictService(
                facade, manifests, WorkspaceParentLock.noop(), memberNames());
        TrialAccess access = mock(TrialAccess.class);
        RunSessionRepository sessions = mock(RunSessionRepository.class);
        when(sessions.findById(SESSION_ID)).thenReturn(Optional.of(new RunSession()));
        app = new WorkspaceConflictAppService(access, conflicts, sessions, events,
                new TrialEventWriter(events, new TrialProperties()), json);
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
     * 两份都保留、分别改名：回执写进会话正本，并带上真正落盘的两个新名。
     */
    @Test
    void keepBothWritesReceiptEventWithActualRenames() throws Exception {
        seedNamedConflict();

        WorkspaceConflictReceiptResp receipt = app.resolve(SESSION_ID, "周末市集方案.md", null, "KEEP_BOTH");

        assertNotNull(receipt);
        assertEquals("KEEP_BOTH", receipt.getAction());
        assertTrue(receipt.getSignature().startsWith("周末市集方案.md#"), "签名与前端同口径：小写路径 + 候选主键");
        assertEquals(2, receipt.getRenames().size());
        assertEquals("周末市集方案-家庭类文案写手.md", receipt.getRenames().get(0).getToPath());
        assertEquals("周末市集方案-招商类文案写手.md", receipt.getRenames().get(1).getToPath());
        assertTrue(receipt.getReceipt().contains("周末市集方案-家庭类文案写手.md"));
        assertTrue(receipt.getReceipt().contains("周末市集方案-招商类文案写手.md"));

        assertEquals(1, events.rows.size(), "选完必须追加一条会话正本事件");
        RunEvent event = events.rows.get(0);
        assertEquals("workspace_conflict", event.getEventType());
        assertEquals(receipt.getReceipt(), event.getSummary());
        JsonNode body = json.readTree(event.getContentText());
        assertEquals("周末市集方案.md", body.path("logicalPath").asText());
        assertEquals(receipt.getSignature(), body.path("signature").asText());
        assertEquals("KEEP_BOTH", body.path("action").asText());
        assertEquals(2, body.path("renames").size());
        assertEquals(receipt.getRenames().get(0).getEntryId().intValue(),
                body.path("renames").get(0).path("entryId").asInt());
        assertEquals(receipt.getRenames().get(0).getSize(), body.path("renames").get(0).path("size").asLong());
        assertEquals("家庭类文案写手", body.path("renames").get(0).path("displayName").asText());
    }

    /**
     * 采用一份：回执写正本、不产生改名映射；历史行继续显示当时短名。
     */
    @Test
    void adoptWritesReceiptEventWithoutRenames() throws Exception {
        seedNamedConflict();
        Long sidecarId = manifests.conflictsBySession(SESSION_KEY).stream()
                .filter(entry -> entry.getStoragePath() != null
                        && entry.getStoragePath().startsWith(".ah-conflict/"))
                .map(WorkspaceManifestEntry::getId)
                .findFirst()
                .orElseThrow();

        WorkspaceConflictReceiptResp receipt = app.resolve(SESSION_ID, "周末市集方案.md", sidecarId, "ADOPT");

        assertNotNull(receipt);
        assertEquals("ADOPT", receipt.getAction());
        assertTrue(receipt.getReceipt().contains("招商类文案写手"));
        assertTrue(receipt.getRenames().isEmpty(), "采用一份不是改名，不能生成改名映射");

        assertEquals(1, events.rows.size());
        JsonNode body = json.readTree(events.rows.get(0).getContentText());
        assertEquals("ADOPT", body.path("action").asText());
        assertEquals(0, body.path("renames").size());
        assertFalse(body.path("receipt").asText().isBlank());
    }

    /**
     * 画布调试没有会话行：冲突仍可解除、回执照常返回，但不写不存在的会话正本。
     */
    @Test
    void workflowDebugRunWithoutSessionSkipsCanonicalEvent() {
        seedNamedConflict();
        // 会话键仍是 trial-858（冲突能找到），但会话仓储里没有这一行，模拟画布调试运行
        RunSessionRepository noRows = mock(RunSessionRepository.class);
        WorkspaceConflictAppService debugApp = new WorkspaceConflictAppService(
                mock(TrialAccess.class), conflicts, noRows, events,
                new TrialEventWriter(events, new TrialProperties()), json);

        WorkspaceConflictReceiptResp receipt = debugApp.resolve(SESSION_ID, "周末市集方案.md", null, "KEEP_BOTH");

        assertNotNull(receipt, "回执仍要返回，页面才能即时收起选项卡");
        assertTrue(events.rows.isEmpty(), "没有会话行就没有正本可写，不能凭空造一条");
    }

    /**
     * 冲突已在别处解除（重复点击）：第二次裁决被领域服务拒绝，也不重复追加回执事件。
     */
    @Test
    void repeatedResolveThrowsAndDoesNotAppendAnotherReceipt() {
        seedNamedConflict();
        app.resolve(SESSION_ID, "周末市集方案.md", null, "KEEP_BOTH");
        assertEquals(1, events.rows.size());

        assertThrows(BizException.class,
                () -> app.resolve(SESSION_ID, "周末市集方案.md", null, "KEEP_BOTH"),
                "冲突已不存在时沿用领域服务既有口径：拒绝并提示刷新");
        assertEquals(1, events.rows.size(), "同一份处置只写一次正本");
    }

    /**
     * 两条线路各写同名异内容，用于本类回执用例。
     */
    private void seedNamedConflict() {
        WorkspaceScope first = root("1").lane(1, "wa_xs_jt");
        WorkspaceScope second = root("2").lane(2, "wa_xs_zs");
        begin(first, "wave-named");
        begin(second, "wave-named");
        write(first, "周末市集方案.md", "家庭版");
        write(second, "周末市集方案.md", "招商版");
        WorkspaceConflictService conflicts = new WorkspaceConflictService(
                facade, manifests, WorkspaceParentLock.noop(), memberNames());
        new WorkspaceHandoverService(facade, manifests, WorkspaceParentLock.noop(), conflicts)
                .handover(first, Set.of(first), "wave-named");
        new WorkspaceHandoverService(facade, manifests, WorkspaceParentLock.noop(), conflicts)
                .handover(second, Set.of(second), "wave-named");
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

    /**
     * 内存事件仓储：只实现回执写入用得到的取号与插入，其余查询返回空表。
     */
    private static final class InMemoryRunEvents implements RunEventRepository {

        private final List<RunEvent> rows = new ArrayList<>();
        private int seq = 0;

        @Override
        public List<RunEvent> listBySessionId(Long sessionId) {
            return List.copyOf(rows);
        }

        @Override
        public List<RunEvent> listSummariesBySessionId(Long sessionId) {
            return List.of();
        }

        @Override
        public List<RunEvent> listClosureMarks(Collection<Long> sessionIds) {
            return List.of();
        }

        @Override
        public int nextSeq(Long sessionId) {
            return ++seq;
        }

        @Override
        public Long insert(RunEvent event) {
            event.setId((long) rows.size() + 1);
            rows.add(event);
            return event.getId();
        }

        @Override
        public void deleteBySessionId(Long sessionId) {
            rows.clear();
        }
    }

    /**
     * 内存清单仓储：与冲突裁决用例同形，只服务本类。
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
