package com.agenthub.workflow.application;

import com.agenthub.common.web.OperatorContext;
import com.agenthub.runtime.application.workspace.WorkspaceRunArtifacts;
import com.agenthub.workflow.application.config.WorkflowGraphCodec;
import com.agenthub.workflow.application.schedule.WorkflowContinuationPlanner;
import com.agenthub.workflow.application.schedule.WorkflowEngine;
import com.agenthub.workflow.application.schedule.WorkflowHumanTaskAppService;
import com.agenthub.workflow.application.schedule.WorkflowRunAppService;
import com.agenthub.workflow.application.schedule.WorkflowRunAssembler;
import com.agenthub.workflow.application.schedule.WorkflowTrialDispatcher;
import com.agenthub.workflow.domain.enums.WorkflowRunStatus;
import com.agenthub.workflow.domain.model.WorkflowDef;
import com.agenthub.workflow.domain.model.WorkflowRelease;
import com.agenthub.workflow.domain.model.WorkflowRun;
import com.agenthub.workflow.domain.model.WorkflowWorkbenchOutcome;
import com.agenthub.workflow.domain.repository.WorkflowReleaseRepository;
import com.agenthub.workflow.domain.service.WorkflowContinuation;
import com.agenthub.workflow.infra.WorkflowProperties;
import com.agenthub.workflow.support.InMemoryWorkflowStore;
import com.agenthub.workflow.support.RecordingTraceWriter;
import com.agenthub.workflow.support.RecordingWorkbenchTimeline;
import com.agenthub.workflow.support.WorkflowTestGraphs;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 再次进入同一工作流的承接口径，以及人工审批等待期间的新提问。所属域：workflow 的 application 测试。
 *
 * <p>钉住五件事（内存仓储 + 假 AGENT 端口，不出站、不连库）：
 * <ol>
 *   <li>上一轮停在人工审批时再发一句普通问题：不新建 run、不送进那条运行、也不把它推成终态；</li>
 *   <li>智能网关判定继续做：不管当前说法是否带旧的改动词、是否点名文件名，都沿用它已确认的答复与文件；</li>
 *   <li>智能网关判定不相干：即使这句话点名了上一轮文件名或带改动词，也不带旧文件与旧选择；</li>
 *   <li>没有经过网关意图识别 / 拿不到沿用结论（默认入口）：按不沿用处理，走全新运行；</li>
 *   <li>沿用只认网关的结构化结论，不再用词表或字面相似度做二次判断。</li>
 * </ol>
 */
class WorkflowWorkbenchContinuationTest {

    private static final long WORKFLOW_ID = 8L;
    private static final long SESSION_ID = 1005L;
    private static final long ASK_AGENT = 71L;
    private static final long IMPL_AGENT = 68L;

    private final ObjectMapper json = new ObjectMapper();
    private final List<String> agentCalls = new ArrayList<>();
    /** 清单替身：会话键 → 逻辑路径（来源按运行编号给） */
    private final Map<String, List<String>> produced = new LinkedHashMap<>();

    private InMemoryWorkflowStore store;
    private WorkflowRunAppService service;
    private FakeManifests manifests;

    @BeforeEach
    void setUp() {
        store = new InMemoryWorkflowStore();
        WorkflowDef def = new WorkflowDef();
        def.setId(WORKFLOW_ID);
        def.setTenantId(1L);
        def.setCode("mini_game_dev");
        def.setName("小游戏研发");
        def.setStatus("HAS_RELEASE");
        def.setDefaultReleaseId(25L);
        store.putDef(def);

        WorkflowGraphCodec codec = new WorkflowGraphCodec(json);
        WorkflowProperties properties = new WorkflowProperties();
        properties.setTrialWallMs(5_000L);
        WorkflowEngine engine = new WorkflowEngine(store.runs(), store.nodeRuns(), store.humanTasks(),
                new com.agenthub.workflow.domain.service.WorkflowAgentInvoker() {
                    @Override
                    public String invoke(Long agentId, String message, long userId, long runId) {
                        agentCalls.add(agentId + ":" + message);
                        return "答：" + message;
                    }

                    @Override
                    public Reply invokeForReply(Long agentId, String message, long userId, long runId) {
                        agentCalls.add(agentId + ":" + message);
                        return new Reply("请选择实现语言：" + message, "");
                    }
                },
                (toolId, args) -> "工具结果", codec, properties, json, new RecordingTraceWriter());
        WorkflowRunAssembler assembler = new WorkflowRunAssembler(store.nodeRuns(), store.humanTasks());
        WorkflowHumanTaskAppService human = new WorkflowHumanTaskAppService(store.humanTasks(), store.nodeRuns(),
                store.runs(), engine, codec, assembler, () -> 1L, OPERATOR,
                (module, action, targetType, targetId, summary) -> {
                }, store.defs(), json, new RecordingTraceWriter(), new RecordingWorkbenchTimeline());
        WorkflowTrialDispatcher dispatcher = new WorkflowTrialDispatcher(engine, store.runs(), Runnable::run);
        MemoryReleases releases = new MemoryReleases();
        releases.put(release(25L, 15, askGraph()));
        service = new WorkflowRunAppService(store.runs(), store.nodeRuns(), store.humanTasks(),
                releases, store.defs(), () -> 1L, OPERATOR, codec, engine, assembler, human,
                (module, action, targetType, targetId, summary) -> {
                }, properties, json, new RecordingTraceWriter(), dispatcher, new EmptyDraftRepository(), null);
        WorkflowContinuationPlanner planner = new WorkflowContinuationPlanner(store.runs(), store.nodeRuns());
        manifests = new FakeManifests(produced);
        planner.setArtifacts(new WorkspaceRunArtifacts(manifests));
        service.setContinuationPlanner(planner);
    }

    /**
     * 人工审批等待期间再发一句：只复用在途 run 并说明「这句还没处理」，不新建、不收口。
     */
    @Test
    @DisplayName("人工审批等待中的新提问：不新建、不送进那条运行、旧运行也不被推成终态")
    void newQuestionWhileHumanPendingIsNotSwallowed() {
        WorkflowRun paused = remember(seedRun("RUNNING", "{\"query\":\"做一个猜数字的小游戏\"}"));
        paused.setStatus(WorkflowRunStatus.PAUSED_HUMAN.name());
        int before = store.listRuns(WORKFLOW_ID, 10).size();

        WorkflowWorkbenchOutcome outcome = service.runFromWorkbench(
                WORKFLOW_ID, "加点音效", SESSION_ID, 7L);

        // 1) 没有新建运行，也没有把这句话送进那条正在等待的运行
        assertThat(store.listRuns(WORKFLOW_ID, 10)).hasSize(before);
        assertThat(outcome.reused()).isTrue();
        assertThat(outcome.humanWaiting()).isTrue();
        assertThat(outcome.run().getId()).isEqualTo(paused.getId());
        // 2) 旧运行仍是等待人工：不因为这次访问被超时结算推成终态
        assertThat(store.run(paused.getId()).getStatus()).isEqualTo(WorkflowRunStatus.PAUSED_HUMAN.name());
        // 3) 这句话没有被当成回复写进那条运行
        assertThat(store.run(paused.getId()).getInputJson()).doesNotContain("加点音效");
    }

    /**
     * 上一轮已收口、智能网关判定继续做：沿用已确认的答复与上一轮交出的文件，同一个问题不再问。
     *
     * <p>当前说法故意不带旧的改动词、也不点名文件名，证明沿用只认网关结论而不靠文本匹配。
     */
    @Test
    @DisplayName("网关判定继续做：沿用答复与文件，同一问题不再停下来重问")
    void continuationCarriesReplyAndFiles() {
        WorkflowRun previous = remember(seedRun("SUCCESS",
                "{\"query\":\"做一个猜数字的小游戏\",\"request\":\"做一个猜数字的小游戏\","
                        + "\"reply\":\"HTML/CSS/JavaScript 单页\"}"
                        + ""));
        // 上一轮问过「询问实现语言」并被回答：节点行上留了回复
        previous.setOutputJson("{\"end\":{\"answer\":\"已交付猜数字小游戏\"}}");
        produced.put("trial-" + SESSION_ID, List.of("guess-number.html"));
        manifests.sourceRunId(String.valueOf(previous.getId()));
        answerNode(previous.getId(), "ask_language", "HTML/CSS/JavaScript 单页");
        agentCalls.clear();

        WorkflowWorkbenchOutcome outcome = service.runFromWorkbench(
                WORKFLOW_ID, "让声音再丰富一些", SESSION_ID, 7L, true, null);

        assertThat(outcome.reused()).isFalse();
        WorkflowRun run = store.run(outcome.run().getId());
        assertThat(run.getId()).isNotEqualTo(previous.getId());
        JsonNode input = read(run.getInputJson());
        // 1) 已确认的答复沿用了，而且标了它属于哪一步
        assertThat(input.path(WorkflowContinuation.REPLY_KEY).asText()).isEqualTo("HTML/CSS/JavaScript 单页");
        assertThat(input.path(WorkflowContinuation.CARRIED_FLAG_KEY).asBoolean()).isTrue();
        assertThat(input.path(WorkflowContinuation.REPLY_NODES_KEY).toString()).contains("ask_language");
        // 2) 相关文件按上一轮真正交出去的那一份带上
        assertThat(input.path(WorkflowContinuation.FILES_KEY).toString()).contains("guess-number.html");
        // 3) 询问节点没有停下来等第二遍：run 没有停在等待回复
        assertThat(run.getStatus()).isNotEqualTo(WorkflowRunStatus.WAITING_REPLY.name());
        // 4) 用户原话仍单独记着，历史列表显示的是用户自己说的那句
        assertThat(input.path(WorkflowContinuation.REQUEST_KEY).asText()).isEqualTo("让声音再丰富一些");
    }

    /**
     * 网关判定不相干：即使这句话点名了上一轮文件、带旧改动词，也不沿用文件与旧选择。
     */
    @Test
    @DisplayName("网关判定不相干：不沿用文件与旧选择")
    void unrelatedRequestDoesNotCarry() {
        WorkflowRun previous = remember(seedRun("SUCCESS",
                "{\"query\":\"做一个猜数字的小游戏\",\"request\":\"做一个猜数字的小游戏\","
                        + "\"reply\":\"HTML/CSS/JavaScript 单页\"}"));
        produced.put("trial-" + SESSION_ID, List.of("guess-number.html"));
        answerNode(previous.getId(), "ask_language", "HTML/CSS/JavaScript 单页");

        WorkflowWorkbenchOutcome outcome = service.runFromWorkbench(
                WORKFLOW_ID, "把 guess-number.html 加上音效", SESSION_ID, 7L, false, null);

        JsonNode input = read(store.run(outcome.run().getId()).getInputJson());
        assertThat(input.path(WorkflowContinuation.FILES_KEY).isMissingNode()).isTrue();
        assertThat(input.path(WorkflowContinuation.REPLY_KEY).isMissingNode()).isTrue();
        assertThat(input.path(WorkflowContinuation.CARRIED_FLAG_KEY).isMissingNode()).isTrue();
        // 不相干就意味着询问节点会照常问：这时停在等待回复是正确行为
        assertThat(store.run(outcome.run().getId()).getStatus())
                .isEqualTo(WorkflowRunStatus.WAITING_REPLY.name());
    }

    /**
     * 没有经过网关意图识别 / 拿不到沿用结论：默认按不沿用处理，走全新运行。
     */
    @Test
    @DisplayName("拿不到网关沿用结论：按不沿用处理，走全新运行")
    void missingGatewayConclusionStartsFreshRun() {
        WorkflowRun previous = remember(seedRun("SUCCESS",
                "{\"query\":\"做一个猜数字的小游戏\",\"request\":\"做一个猜数字的小游戏\","
                        + "\"reply\":\"HTML/CSS/JavaScript 单页\"}"));
        produced.put("trial-" + SESSION_ID, List.of("guess-number.html"));
        answerNode(previous.getId(), "ask_language", "HTML/CSS/JavaScript 单页");

        // 老入口 / 直接调用没带网关结论，即使这句话本身像在改上一轮内容也不能沿用
        WorkflowWorkbenchOutcome outcome = service.runFromWorkbench(
                WORKFLOW_ID, "加点音效", SESSION_ID, 7L);

        JsonNode input = read(store.run(outcome.run().getId()).getInputJson());
        assertThat(input.path(WorkflowContinuation.FILES_KEY).isMissingNode()).isTrue();
        assertThat(input.path(WorkflowContinuation.REPLY_KEY).isMissingNode()).isTrue();
        assertThat(input.path(WorkflowContinuation.CARRIED_FLAG_KEY).isMissingNode()).isTrue();
        assertThat(store.run(outcome.run().getId()).getStatus())
                .isEqualTo(WorkflowRunStatus.WAITING_REPLY.name());
    }

    // ---------------------------------------------------------------------
    // 图与数据准备
    // ---------------------------------------------------------------------

    /**
     * 「询问实现语言 → 条件边（已有答复就往下）→ 实现 → 结束」的图。
     *
     * <p>条件读 {@code input.reply}：沿用答复走的就是这个字段，与用户当场作答同一条路径。
     */
    private static String askGraph() {
        return WorkflowTestGraphs.graph(
                WorkflowTestGraphs.node("n1", "start", "START", "{}") + ","
                        + WorkflowTestGraphs.node("n2", "ask_language", "AGENT",
                        "{\"agentId\":71,\"awaitReply\":true,\"outputMapping\":{\"text\":\"$.output.text\"}}") + ","
                        + WorkflowTestGraphs.node("n3", "cond", "CONDITION", "{}") + ","
                        + WorkflowTestGraphs.node("n4", "impl_agent", "AGENT",
                        "{\"agentId\":68,\"inputMapping\":{\"message\":\"$.input.query\"}}") + ","
                        + WorkflowTestGraphs.node("n5", "end", "END", "{}"),
                WorkflowTestGraphs.edge("e1", "n1", "n2", "NORMAL", null) + ","
                        + WorkflowTestGraphs.edge("e2", "n2", "n3", "NORMAL", null) + ","
                        + WorkflowTestGraphs.edge("e3", "n3", "n4", "COND",
                        "{\"condition\":{\"!!\":[{\"var\":\"input.reply\"}]}}") + ","
                        + WorkflowTestGraphs.edge("e4", "n3", "n5", "DEFAULT", null) + ","
                        + WorkflowTestGraphs.edge("e5", "n4", "n5", "NORMAL", null));
    }

    /**
     * 预置一条已落库的 run，并按图预建 PENDING 节点行。
     *
     * @param status    初始状态
     * @param inputJson 输入快照
     * @return 已落库的 run
     */
    private WorkflowRun seedRun(String status, String inputJson) {
        WorkflowRun run = new WorkflowRun();
        run.setTenantId(1L);
        run.setWorkflowId(WORKFLOW_ID);
        run.setReleaseId(25L);
        run.setReleaseVersion(15);
        run.setStatus(status);
        run.setTriggerType("WORKBENCH");
        run.setTriggeredBy(7L);
        run.setWorkbenchSessionId(SESSION_ID);
        run.setStartTime(LocalDateTime.now().minusMinutes(5));
        WorkflowTestGraphs.run(run, askGraph(), inputJson);
        Long id = store.insertRun(run);
        List<com.agenthub.workflow.domain.model.WorkflowNodeRun> rows = new ArrayList<>();
        for (String[] node : new String[][]{
                {"n1", "start", "START"}, {"n2", "ask_language", "AGENT"}, {"n3", "cond", "CONDITION"},
                {"n4", "impl_agent", "AGENT"}, {"n5", "end", "END"}}) {
            com.agenthub.workflow.domain.model.WorkflowNodeRun row =
                    new com.agenthub.workflow.domain.model.WorkflowNodeRun();
            row.setRunId(id);
            row.setNodeId(node[0]);
            row.setNodeCode(node[1]);
            row.setNodeType(node[2]);
            row.setAttempt(1);
            row.setStatus("SUCCESS");
            rows.add(row);
        }
        store.insertNodeRuns(rows);
        return store.run(id);
    }

    /**
     * 给上一轮某个询问节点补上「用户答了什么」，模拟真实走过的询问。
     *
     * @param runId    运行主键
     * @param nodeCode 询问节点编码
     * @param reply    用户答复
     */
    private void answerNode(Long runId, String nodeCode, String reply) {
        store.markReply(runId, nodeCode, reply);
    }

    private WorkflowRun remember(WorkflowRun run) {
        return store.run(run.getId());
    }

    private JsonNode read(String raw) {
        try {
            return json.readTree(raw);
        } catch (Exception ex) {
            throw new AssertionError("输入必须是合法 JSON：" + raw, ex);
        }
    }

    private static WorkflowRelease release(long id, int version, String graph) {
        WorkflowRelease release = new WorkflowRelease();
        release.setId(id);
        release.setWorkflowId(WORKFLOW_ID);
        release.setVersion(version);
        release.setGraphJson(graph);
        release.setFingerprint("fp-" + version);
        return release;
    }

    /** 单测操作人：固定用户 7，不碰 Sa-Token。 */
    private static final OperatorContext OPERATOR = new OperatorContext() {
        @Override
        public Long userIdOrNull() {
            return 7L;
        }

        @Override
        public long requireUserId() {
            return 7L;
        }

        @Override
        public String usernameOrNull() {
            return "tester";
        }

        @Override
        public String clientIp() {
            return "127.0.0.1";
        }

        @Override
        public String userAgent() {
            return "test";
        }

        @Override
        public String requestMethod() {
            return "POST";
        }

        @Override
        public String requestUri() {
            return "/api/workflow/runs/trial";
        }
    };

    /** 只回答 findById 的发布版本仓储。 */
    private static final class MemoryReleases implements WorkflowReleaseRepository {

        private final Map<Long, WorkflowRelease> byId = new LinkedHashMap<>();

        void put(WorkflowRelease release) {
            byId.put(release.getId(), release);
        }

        @Override
        public int maxVersion(Long workflowId) {
            return byId.values().stream()
                    .filter(item -> workflowId.equals(item.getWorkflowId()))
                    .map(WorkflowRelease::getVersion)
                    .max(Integer::compareTo)
                    .orElse(0);
        }

        @Override
        public Long insert(WorkflowRelease release) {
            byId.put(release.getId(), release);
            return release.getId();
        }

        @Override
        public Optional<WorkflowRelease> findById(Long id) {
            return Optional.ofNullable(byId.get(id));
        }

        @Override
        public List<WorkflowRelease> listByWorkflowId(Long workflowId) {
            return byId.values().stream()
                    .filter(item -> workflowId.equals(item.getWorkflowId()))
                    .toList();
        }
    }

    /**
     * 清单替身：按会话键给出上一轮交出去的文件，来源信息固定为工作流运行。
     *
     * <p>只为验证「沿用哪些文件」这一层的接线；清单本身的读写由工作区自己的用例覆盖。
     */
    private static final class FakeManifests
            implements com.agenthub.runtime.domain.repository.WorkspaceManifestRepository {

        private final Map<String, List<String>> produced;
        /** 清单行署名的来源运行编号：由用例在预置上一轮后写入 */
        private String sourceRunId = "";

        private FakeManifests(Map<String, List<String>> produced) {
            this.produced = produced;
        }

        private void sourceRunId(String runId) {
            this.sourceRunId = runId == null ? "" : runId;
        }

        @Override
        public List<com.agenthub.runtime.domain.model.WorkspaceManifestEntry> activeBySession(String sessionKey) {
            List<com.agenthub.runtime.domain.model.WorkspaceManifestEntry> rows = new ArrayList<>();
            long id = 1L;
            for (String path : produced.getOrDefault(sessionKey, List.of())) {
                com.agenthub.runtime.domain.model.WorkspaceManifestEntry entry =
                        new com.agenthub.runtime.domain.model.WorkspaceManifestEntry();
                entry.setId(id++);
                entry.setSessionKey(sessionKey);
                entry.setLogicalPath(path);
                entry.setStoragePath(path);
                entry.setSourceRunKind("WORKFLOW");
                entry.setSourceRunCode(String.valueOf(WORKFLOW_ID));
                entry.setSourceRunId(sourceRunId);
                entry.setStatus(com.agenthub.runtime.domain.model.WorkspaceManifestEntry.Status.ACTIVE);
                rows.add(entry);
            }
            return rows;
        }

        @Override
        public List<com.agenthub.runtime.domain.model.WorkspaceManifestEntry> currentBySession(String sessionKey) {
            return activeBySession(sessionKey);
        }

        @Override
        public List<com.agenthub.runtime.domain.model.WorkspaceManifestEntry> conflictsBySession(String sessionKey) {
            return List.of();
        }

        @Override
        public List<com.agenthub.runtime.domain.model.WorkspaceManifestEntry> allBySession(String sessionKey) {
            return activeBySession(sessionKey);
        }

        @Override
        public Optional<com.agenthub.runtime.domain.model.WorkspaceManifestEntry> activeByPath(
                String sessionKey, String logicalPath) {
            return activeBySession(sessionKey).stream()
                    .filter(entry -> logicalPath.equals(entry.getLogicalPath()))
                    .findFirst();
        }

        @Override
        public Optional<com.agenthub.runtime.domain.model.WorkspaceManifestEntry> findById(Long id) {
            return activeBySession("trial-" + SESSION_ID).stream()
                    .filter(entry -> id != null && id.equals(entry.getId()))
                    .findFirst();
        }

        @Override
        public boolean hasAny(String sessionKey) {
            return !produced.getOrDefault(sessionKey, List.of()).isEmpty();
        }

        @Override
        public void insert(com.agenthub.runtime.domain.model.WorkspaceManifestEntry entry) {
            // 只读替身：用例不写入清单
        }

        @Override
        public int maxVersion(String sessionKey, String logicalPath) {
            return 1;
        }

        @Override
        public void supersedeActive(String sessionKey, String logicalPath) {
            // 只读替身
        }

        @Override
        public void updateStatus(Long id, com.agenthub.runtime.domain.model.WorkspaceManifestEntry.Status status) {
            // 只读替身
        }

        @Override
        public void updateStoragePath(Long id, String storagePath,
                                      com.agenthub.runtime.domain.model.WorkspaceManifestEntry.Status status) {
            // 只读替身
        }

        @Override
        public void updatePaths(Long id, String logicalPath, String storagePath,
                                com.agenthub.runtime.domain.model.WorkspaceManifestEntry.Status status) {
            // 只读替身
        }

        @Override
        public void updateContent(Long id, String contentHash, long sizeBytes) {
            // 只读替身
        }
    }
}
