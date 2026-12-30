package com.agenthub.eval.application;

import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.agent.domain.model.AgentStatus;
import com.agenthub.agent.domain.repository.AgentDefRepository;
import com.agenthub.agent.domain.repository.MaDefRepository;
import com.agenthub.agent.domain.model.MaDef;
import com.agenthub.audit.domain.OperLogWriter;
import com.agenthub.common.web.OperatorContext;
import com.agenthub.eval.api.dto.EvalResultResp;
import com.agenthub.eval.api.dto.EvalRunCreateReq;
import com.agenthub.eval.api.dto.EvalRunResp;
import com.agenthub.eval.api.dto.EvalSuiteCreateReq;
import com.agenthub.eval.domain.model.EvalArtifact;
import com.agenthub.eval.domain.model.EvalCaseSpec;
import com.agenthub.eval.domain.service.JudgeModelResolver;
import com.agenthub.eval.domain.service.OpenJudgeScorerPort;
import com.agenthub.eval.domain.service.TrialEvalPort;
import com.agenthub.eval.infra.EvalProperties;
import com.agenthub.eval.support.InMemoryEvalCaseRepository;
import com.agenthub.eval.support.InMemoryEvalResultRepository;
import com.agenthub.eval.support.InMemoryEvalRunRepository;
import com.agenthub.eval.support.InMemoryEvalSuiteRepository;
import com.agenthub.model.domain.repository.ModelInstanceRepository;
import com.agenthub.runtime.domain.model.RunStatus;
import com.agenthub.workflow.domain.model.WorkflowDef;
import com.agenthub.workflow.domain.repository.WorkflowDefRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.DefaultResourceLoader;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 工作流评测判定：终态、输出、人工节点、待补断言；Agent 原路径不受影响。所属域：eval。
 * <p>内存仓储 + mock 试跑，不连库、不起服务、不真打模型。
 */
class EvalWorkflowRunTest {

    private final ObjectMapper json = new ObjectMapper();
    private final InMemoryEvalSuiteRepository suites = new InMemoryEvalSuiteRepository();
    private final InMemoryEvalCaseRepository cases = new InMemoryEvalCaseRepository();
    private final InMemoryEvalRunRepository runs = new InMemoryEvalRunRepository();
    private final InMemoryEvalResultRepository results = new InMemoryEvalResultRepository();
    private final TrialEvalPort trialPort = mock(TrialEvalPort.class);
    private final AgentDefRepository agents = mock(AgentDefRepository.class);
    private final MaDefRepository maDefs = mock(MaDefRepository.class);
    private final WorkflowDefRepository workflowDefs = mock(WorkflowDefRepository.class);

    @TempDir
    Path tempWorkspace;

    private CaseStoreAppService caseStore;
    private EvalRunAppService runService;
    private EvalRunnerAppService runner;

    @BeforeEach
    void setUp() {
        EvalProperties properties = new EvalProperties();
        properties.getReport().setWorkspaceDir(tempWorkspace.toString());
        properties.getReport().setWriteWorkspace(false);
        OperatorContext operator = mock(OperatorContext.class);
        when(operator.requireUserId()).thenReturn(100L);
        when(operator.userIdOrNull()).thenReturn(100L);
        OperLogWriter operLog = mock(OperLogWriter.class);
        EvalAssembler assembler = new EvalAssembler(json);
        caseStore = new CaseStoreAppService(suites, cases, assembler,
                new EvalSampleCatalog(new DefaultResourceLoader(), json, properties),
                () -> 1L, operator, operLog, json);
        runner = new EvalRunnerAppService(runs, results, cases, agents, maDefs,
                workflowDefs, trialPort, mock(OpenJudgeScorerPort.class), new ReportBuilder(json, properties),
                new EvalRunFlight(), assembler, () -> 1L, operator, operLog, properties, json,
                mock(JudgeModelResolver.class));
        runService = new EvalRunAppService(suites, cases, runs, results, assembler,
                () -> 1L, operator, operLog, json, runner, properties, mock(ModelInstanceRepository.class));
        when(agents.findById(7L)).thenReturn(Optional.of(enabledAgent()));
        WorkflowDef workflow = new WorkflowDef();
        workflow.setId(3L);
        workflow.setDefaultReleaseId(30L);
        when(workflowDefs.findById(3L)).thenReturn(Optional.of(workflow));
    }

    /**
     * 到达终态且输出符合预期：通过。
     */
    @Test
    void workflowPassWhenTerminalAndOutputMatches() {
        Long suiteId = caseStore.create(workflowSuite("t.wf.pass", true, "终稿完成")).getId();
        when(trialPort.runCase(any())).thenReturn(workflowOk("终稿完成", true));
        EvalRunResp finished = executeWorkflow(suiteId);
        assertEquals(1, finished.getPassed());
        assertEquals("PASS", firstVerdict(finished.getId()));
    }

    /**
     * 没到终态：失败。
     */
    @Test
    void workflowFailWhenNotTerminal() {
        Long suiteId = caseStore.create(workflowSuite("t.wf.not-end", true, "终稿完成")).getId();
        EvalArtifact artifact = workflowOk("终稿完成", false);
        artifact.setStatus("RUNNING");
        when(trialPort.runCase(any())).thenReturn(artifact);
        EvalRunResp finished = executeWorkflow(suiteId);
        assertEquals(0, finished.getPassed());
        assertEquals("FAIL", firstVerdict(finished.getId()));
        assertTrue(firstError(finished.getId()).contains("没到终态"));
    }

    /**
     * 输出不符合预期：失败。
     */
    @Test
    void workflowFailWhenOutputMismatch() {
        Long suiteId = caseStore.create(workflowSuite("t.wf.out", true, "终稿完成")).getId();
        when(trialPort.runCase(any())).thenReturn(workflowOk("完全另一段", true));
        EvalRunResp finished = executeWorkflow(suiteId);
        assertEquals("FAIL", firstVerdict(finished.getId()));
        assertEquals(0, finished.getPassed());
    }

    /**
     * 停在人工节点且没有声明：失败，并写明停在人工节点。
     */
    @Test
    void pausedHumanWithoutDeclarationFails() {
        Long suiteId = caseStore.create(workflowSuite("t.wf.human", true, "终稿完成")).getId();
        EvalArtifact artifact = workflowOk("终稿完成", false);
        artifact.setPausedHuman(true);
        artifact.setStatus("PAUSED_HUMAN");
        artifact.setErrorSummary("停在人工节点");
        when(trialPort.runCase(any())).thenReturn(artifact);
        EvalRunResp finished = executeWorkflow(suiteId);
        assertEquals("FAIL", firstVerdict(finished.getId()));
        assertTrue(firstError(finished.getId()).contains("停在人工节点"));
        assertNotEquals("PASS", firstVerdict(finished.getId()));
    }

    /**
     * 没有断言的工作流用例仍是待补断言，不计入通过，门禁不过。
     */
    @Test
    void workflowWithoutAssertionsIsPendingAssert() {
        Long suiteId = caseStore.create(workflowSuite("t.wf.pending", false, null)).getId();
        when(trialPort.runCase(any())).thenReturn(workflowOk("终稿完成", true));
        EvalRunResp finished = executeWorkflow(suiteId);
        assertEquals(0, finished.getPassed());
        assertEquals(0, finished.getGatePassed());
        assertEquals("PENDING_ASSERT", firstVerdict(finished.getId()));
    }

    /**
     * 单 Agent 原有评测：成功且断言命中仍通过。
     */
    @Test
    void agentRunStillPasses() {
        EvalSuiteCreateReq req = new EvalSuiteCreateReq();
        req.setSuiteKey("t.agent.keep");
        req.setName("Agent 套件");
        EvalCaseSpec one = new EvalCaseSpec();
        one.setCaseKey("agent-1");
        one.setTitle("Agent 用例");
        one.setTargetType("AGENT");
        one.setInput(json.createObjectNode().put("message", "你好"));
        one.setEnabled(1);
        one.setAssertions(json.createArrayNode().add(json.createObjectNode()
                .put("type", "status_equals")
                .set("args", json.createObjectNode().put("status", "SUCCESS"))));
        req.setCases(List.of(one));
        Long suiteId = caseStore.create(req).getId();
        EvalArtifact artifact = new EvalArtifact();
        artifact.setSessionId("88");
        artifact.setTraceId("tr-agent");
        artifact.setStatus(RunStatus.SUCCESS.name());
        artifact.setFinalAnswer("答案");
        when(trialPort.runCase(any())).thenReturn(artifact);

        EvalRunCreateReq runReq = new EvalRunCreateReq();
        runReq.setSuiteId(suiteId);
        runReq.setAgentId(7L);
        EvalRunResp created = runService.createRun(runReq);
        EvalRunResp finished = runner.execute(created.getId());
        assertEquals(1, finished.getPassed());
        assertEquals("PASS", firstVerdict(created.getId()));
    }

    /**
     * 方案原有评测：成功且断言命中仍通过。
     */
    @Test
    void maRunStillPasses() {
        com.agenthub.agent.domain.model.MaDef ma = new com.agenthub.agent.domain.model.MaDef();
        ma.setId(9L);
        ma.setEnabled(1);
        when(maDefs.findById(9L)).thenReturn(Optional.of(ma));

        EvalSuiteCreateReq req = new EvalSuiteCreateReq();
        req.setSuiteKey("t.ma.keep");
        req.setName("方案套件");
        EvalCaseSpec one = new EvalCaseSpec();
        one.setCaseKey("ma-1");
        one.setTitle("方案用例");
        one.setTargetType("MA");
        one.setInput(json.createObjectNode().put("message", "你好"));
        one.setEnabled(1);
        one.setAssertions(json.createArrayNode().add(json.createObjectNode()
                .put("type", "status_equals")
                .set("args", json.createObjectNode().put("status", "SUCCESS"))));
        req.setCases(List.of(one));
        Long suiteId = caseStore.create(req).getId();
        EvalArtifact artifact = new EvalArtifact();
        artifact.setSessionId("99");
        artifact.setTraceId("tr-ma");
        artifact.setStatus(RunStatus.SUCCESS.name());
        artifact.setFinalAnswer("方案答案");
        when(trialPort.runCase(any())).thenReturn(artifact);

        EvalRunCreateReq runReq = new EvalRunCreateReq();
        runReq.setSuiteId(suiteId);
        runReq.setTargetType("MA");
        runReq.setTargetId(9L);
        EvalRunResp created = runService.createRun(runReq);
        EvalRunResp finished = runner.execute(created.getId());
        assertEquals(1, finished.getPassed());
        assertEquals("PASS", firstVerdict(created.getId()));
    }

    private EvalRunResp executeWorkflow(Long suiteId) {
        EvalRunCreateReq req = new EvalRunCreateReq();
        req.setSuiteId(suiteId);
        req.setTargetType("WORKFLOW");
        req.setTargetId(3L);
        EvalRunResp created = runService.createRun(req);
        return runner.execute(created.getId());
    }

    private String firstVerdict(Long runId) {
        return runService.listResults(runId, pageReq()).getRecords().get(0).getVerdict();
    }

    private String firstError(Long runId) {
        String message = runService.listResults(runId, pageReq()).getRecords().get(0).getErrorMessage();
        return message == null ? "" : message;
    }

    private EvalSuiteCreateReq workflowSuite(String key, boolean withAssert, String expectText) {
        EvalSuiteCreateReq req = new EvalSuiteCreateReq();
        req.setSuiteKey(key);
        req.setName("工作流套件");
        EvalCaseSpec one = new EvalCaseSpec();
        one.setCaseKey("wf-1");
        one.setTitle("工作流用例");
        one.setTargetType("WORKFLOW");
        one.setInput(json.createObjectNode().put("message", "请汇总"));
        one.setEnabled(1);
        if (withAssert) {
            var assertions = json.createArrayNode();
            assertions.add(json.createObjectNode().put("type", "reached_terminal"));
            assertions.add(json.createObjectNode().put("type", "workflow_output")
                    .set("args", json.createObjectNode().put("text", expectText)));
            one.setAssertions(assertions);
        }
        req.setCases(List.of(one));
        return req;
    }

    private static EvalArtifact workflowOk(String answer, boolean terminal) {
        EvalArtifact artifact = new EvalArtifact();
        artifact.setWorkflowRunId(901L);
        artifact.setSessionId("wf-901");
        artifact.setTraceId("tr-wf");
        artifact.setStatus(terminal ? RunStatus.SUCCESS.name() : "RUNNING");
        artifact.setReachedTerminal(terminal);
        artifact.setPausedHuman(false);
        artifact.setFinalAnswer(answer);
        EvalArtifact.NodeSummary node = new EvalArtifact.NodeSummary();
        node.setNodeCode("end");
        node.setStatus("SUCCESS");
        artifact.setNodes(List.of(node));
        return artifact;
    }

    private static AgentDef enabledAgent() {
        AgentDef agent = new AgentDef();
        agent.setId(7L);
        agent.setName("评测 Agent");
        agent.setStatus(AgentStatus.ENABLED);
        agent.setRunMode("REACT");
        agent.setUpdateTime(LocalDateTime.of(2026, 11, 3, 12, 0));
        return agent;
    }

    private static com.agenthub.eval.api.dto.EvalResultPageReq pageReq() {
        com.agenthub.eval.api.dto.EvalResultPageReq req = new com.agenthub.eval.api.dto.EvalResultPageReq();
        req.setSize(50);
        return req;
    }
}
