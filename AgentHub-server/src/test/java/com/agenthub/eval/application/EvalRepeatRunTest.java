package com.agenthub.eval.application;

import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.agent.domain.model.AgentStatus;
import com.agenthub.agent.domain.model.MaDef;
import com.agenthub.agent.domain.repository.AgentDefRepository;
import com.agenthub.agent.domain.repository.MaDefRepository;
import com.agenthub.audit.domain.OperLogWriter;
import com.agenthub.common.web.OperatorContext;
import com.agenthub.eval.api.dto.EvalResultResp;
import com.agenthub.eval.api.dto.EvalRunCreateReq;
import com.agenthub.eval.api.dto.EvalRunResp;
import com.agenthub.eval.api.dto.EvalSuiteCreateReq;
import com.agenthub.eval.domain.model.EvalArtifact;
import com.agenthub.eval.domain.model.EvalCaseSpec;
import com.agenthub.eval.domain.service.EvalRepeatAggregator;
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
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.DefaultResourceLoader;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 同一条用例重复运行。所属域：eval。
 * <p>内存仓储 + mock 试跑，不连库、不起服务、不真打模型。
 */
class EvalRepeatRunTest {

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
        runner = new EvalRunnerAppService(runs, results, cases, agents, maDefs, workflowDefs, trialPort,
                mock(OpenJudgeScorerPort.class), new ReportBuilder(json, properties), new EvalRunFlight(),
                assembler, () -> 1L, operator, operLog, properties, json, mock(JudgeModelResolver.class));
        runService = new EvalRunAppService(suites, cases, runs, results, assembler,
                () -> 1L, operator, operLog, json, runner, properties, mock(ModelInstanceRepository.class));
        when(agents.findById(7L)).thenReturn(Optional.of(enabledAgent()));
        MaDef ma = new MaDef();
        ma.setId(9L);
        ma.setEnabled(1);
        when(maDefs.findById(9L)).thenReturn(Optional.of(ma));
        WorkflowDef workflow = new WorkflowDef();
        workflow.setId(3L);
        workflow.setDefaultReleaseId(30L);
        when(workflowDefs.findById(3L)).thenReturn(Optional.of(workflow));
    }

    /**
     * 指定重复次数后，同一条用例按该次数运行，每一次单独留下判定、输入、实际输出和追踪。
     */
    @Test
    void specifiedRepeatCountRunsIndependentlyAndKeepsEachVerdict() {
        Long suiteId = caseStore.create(agentSuite("t.repeat.n", true)).getId();
        AtomicInteger seq = new AtomicInteger();
        when(trialPort.runCase(any())).thenAnswer(invocation -> {
            int n = seq.incrementAndGet();
            return okArtifact("s-" + n, "tr-" + n, "答案" + n);
        });

        EvalRunCreateReq req = agentRun(suiteId);
        req.setRepeatCount(3);
        EvalRunResp created = runService.createRun(req);
        assertEquals(3, created.getRepeatCount());
        EvalRunResp finished = runner.execute(created.getId());

        verify(trialPort, times(3)).runCase(any());
        EvalResultResp row = firstResult(created.getId());
        assertEquals(3, row.getRepeats().size());
        assertEquals("PASS", row.getRepeats().get(0).get("verdict").asText());
        assertEquals("PASS", row.getRepeats().get(1).get("verdict").asText());
        assertEquals("PASS", row.getRepeats().get(2).get("verdict").asText());
        assertEquals("s-1", row.getRepeats().get(0).get("session_id").asText());
        assertEquals("s-2", row.getRepeats().get(1).get("session_id").asText());
        assertEquals("s-3", row.getRepeats().get(2).get("session_id").asText());
        assertEquals("tr-1", row.getRepeats().get(0).get("trace_id").asText());
        assertEquals("答案1", row.getRepeats().get(0).get("actual").asText());
        assertTrue(row.getRepeats().get(0).get("input").get("message").asText().contains("你好"));
        assertEquals(EvalRepeatAggregator.ALWAYS_PASS, row.getRepeatSummary());
        assertEquals("PASS", row.getVerdict());
        assertEquals(1, finished.getPassed());
        assertEquals(1, finished.getGatePassed());
        // 三次会话互不相同，说明没有把上一次对话带进下一次
        assertNotEquals(row.getRepeats().get(0).get("session_id").asText(),
                row.getRepeats().get(1).get("session_id").asText());
    }

    /**
     * 没有指定重复次数时，每条用例仍只运行一次。
     */
    @Test
    void unspecifiedRepeatCountRunsOnce() {
        Long suiteId = caseStore.create(agentSuite("t.repeat.once", true)).getId();
        when(trialPort.runCase(any())).thenReturn(okArtifact("s-once", "tr-once", "一次"));

        EvalRunResp created = runService.createRun(agentRun(suiteId));
        assertEquals(1, created.getRepeatCount());
        runner.execute(created.getId());

        verify(trialPort, times(1)).runCase(any());
        EvalResultResp row = firstResult(created.getId());
        assertEquals("PASS", row.getVerdict());
        assertEquals(1, row.getRepeats().size());
        assertEquals(1, results.listByRun(created.getId()).size());
    }

    /**
     * 有通过也有未通过时汇总为部分通过，不能算每次都过，门禁不过。
     */
    @Test
    void mixedRepeatsArePartialPassNotStablePass() {
        Long suiteId = caseStore.create(agentSuite("t.repeat.partial", true)).getId();
        AtomicInteger seq = new AtomicInteger();
        when(trialPort.runCase(any())).thenAnswer(invocation -> {
            int n = seq.incrementAndGet();
            if (n == 2) {
                EvalArtifact fail = okArtifact("s-fail", "tr-fail", "失败那次");
                fail.setStatus(RunStatus.FAILED.name());
                return fail;
            }
            return okArtifact("s-" + n, "tr-" + n, "通过");
        });

        EvalRunCreateReq req = agentRun(suiteId);
        req.setRepeatCount(3);
        EvalRunResp finished = runner.execute(runService.createRun(req).getId());
        EvalResultResp row = firstResult(finished.getId());

        assertEquals(EvalRepeatAggregator.PARTIAL_PASS, row.getRepeatSummary());
        assertNotEquals(EvalRepeatAggregator.ALWAYS_PASS, row.getRepeatSummary());
        assertNotEquals("PASS", row.getVerdict());
        assertEquals(0, finished.getPassed());
        assertEquals(0, finished.getGatePassed());
        assertEquals("PASS", row.getRepeats().get(0).get("verdict").asText());
        assertNotEquals("PASS", row.getRepeats().get(1).get("verdict").asText());
        assertEquals("PASS", row.getRepeats().get(2).get("verdict").asText());
    }

    /**
     * 各次都未通过时汇总为每次都不过。
     */
    @Test
    void allFailedRepeatsAreNeverPass() {
        Long suiteId = caseStore.create(agentSuite("t.repeat.never", true)).getId();
        when(trialPort.runCase(any())).thenAnswer(invocation -> {
            EvalArtifact fail = okArtifact("s-f", "tr-f", "不过");
            fail.setStatus(RunStatus.FAILED.name());
            return fail;
        });

        EvalRunCreateReq req = agentRun(suiteId);
        req.setRepeatCount(2);
        EvalRunResp finished = runner.execute(runService.createRun(req).getId());
        EvalResultResp row = firstResult(finished.getId());

        assertEquals(EvalRepeatAggregator.NEVER_PASS, row.getRepeatSummary());
        assertNotEquals("PASS", row.getVerdict());
        assertEquals(0, finished.getPassed());
        assertEquals(0, finished.getGatePassed());
    }

    /**
     * 没有断言的用例每一次仍是待补断言，汇总不能写成每次都过。
     */
    @Test
    void missingAssertionsStayPendingAssertWhenRepeated() {
        Long suiteId = caseStore.create(agentSuite("t.repeat.pending", false)).getId();
        when(trialPort.runCase(any())).thenReturn(okArtifact("s-p", "tr-p", "有产物"));

        EvalRunCreateReq req = agentRun(suiteId);
        req.setRepeatCount(3);
        EvalRunResp finished = runner.execute(runService.createRun(req).getId());
        EvalResultResp row = firstResult(finished.getId());

        verify(trialPort, times(3)).runCase(any());
        assertEquals("PENDING_ASSERT", row.getVerdict());
        assertEquals(EvalRepeatAggregator.PENDING_ASSERT, row.getRepeatSummary());
        assertNotEquals(EvalRepeatAggregator.ALWAYS_PASS, row.getRepeatSummary());
        assertNotEquals("PASS", row.getVerdict());
        for (JsonNode one : row.getRepeats()) {
            assertEquals("PENDING_ASSERT", one.get("verdict").asText());
        }
        assertEquals(0, finished.getPassed());
        assertEquals(0, finished.getGatePassed());
    }

    /**
     * 单 Agent、方案、工作流都可以重复运行，且一次跑批仍只执行同类用例。
     */
    @Test
    void agentMaAndWorkflowCanRepeatAndKeepSameTargetType() {
        Long mixedId = caseStore.create(mixedSuite()).getId();
        when(trialPort.runCase(any())).thenAnswer(invocation -> {
            com.agenthub.eval.domain.model.EvalTrialRequest request = invocation.getArgument(0);
            EvalArtifact artifact = okArtifact("sess-" + request.getTargetType(),
                    "tr-" + request.getTargetType(), "同类");
            if ("WORKFLOW".equals(request.getTargetType())) {
                artifact.setWorkflowRunId(901L);
                artifact.setReachedTerminal(true);
            }
            return artifact;
        });

        assertRepeatKeepsType(mixedId, "AGENT", 7L, "agent-1");
        assertRepeatKeepsType(mixedId, "MA", 9L, "ma-1");
        assertRepeatKeepsType(mixedId, "WORKFLOW", 3L, "wf-1");
    }

    private void assertRepeatKeepsType(Long suiteId, String targetType, Long targetId, String expectedKey) {
        EvalRunCreateReq req = new EvalRunCreateReq();
        req.setSuiteId(suiteId);
        req.setTargetType(targetType);
        req.setTargetId(targetId);
        req.setRepeatCount(2);
        EvalRunResp created = runService.createRun(req);
        assertEquals(1, created.getTotalCases());
        runner.execute(created.getId());
        List<EvalResultResp> rows = runService.listResults(created.getId(), pageReq()).getRecords();
        assertEquals(1, rows.size());
        assertEquals(expectedKey, rows.get(0).getCaseKey());
        assertEquals(2, rows.get(0).getRepeats().size());
        assertEquals("PASS", rows.get(0).getVerdict());
        assertEquals(EvalRepeatAggregator.ALWAYS_PASS, rows.get(0).getRepeatSummary());
    }

    private EvalResultResp firstResult(Long runId) {
        EvalResultResp row = runService.listResults(runId, pageReq()).getRecords().get(0);
        assertNotNull(row.getRepeats());
        return row;
    }

    private com.agenthub.eval.api.dto.EvalResultPageReq pageReq() {
        com.agenthub.eval.api.dto.EvalResultPageReq req = new com.agenthub.eval.api.dto.EvalResultPageReq();
        req.setSize(50);
        return req;
    }

    private EvalRunCreateReq agentRun(Long suiteId) {
        EvalRunCreateReq req = new EvalRunCreateReq();
        req.setSuiteId(suiteId);
        req.setAgentId(7L);
        return req;
    }

    private EvalSuiteCreateReq agentSuite(String key, boolean withAssert) {
        EvalSuiteCreateReq req = new EvalSuiteCreateReq();
        req.setSuiteKey(key);
        req.setName("重复套件");
        req.setCases(List.of(caseSpec("agent-1", "AGENT", withAssert)));
        return req;
    }

    private EvalSuiteCreateReq mixedSuite() {
        EvalSuiteCreateReq req = new EvalSuiteCreateReq();
        req.setSuiteKey("t.repeat.mixed");
        req.setName("混合套件");
        req.setCases(List.of(
                caseSpec("agent-1", "AGENT", true),
                caseSpec("ma-1", "MA", true),
                caseSpec("wf-1", "WORKFLOW", true)));
        return req;
    }

    private EvalCaseSpec caseSpec(String key, String targetType, boolean withAssert) {
        EvalCaseSpec one = new EvalCaseSpec();
        one.setCaseKey(key);
        one.setTitle("用例 " + key);
        one.setTargetType(targetType);
        one.setInput(json.createObjectNode().put("message", "你好"));
        one.setEnabled(1);
        if (withAssert) {
            one.setAssertions(json.createArrayNode().add(json.createObjectNode()
                    .put("type", "status_equals")
                    .set("args", json.createObjectNode().put("status", "SUCCESS"))));
        }
        return one;
    }

    private static AgentDef enabledAgent() {
        AgentDef agent = new AgentDef();
        agent.setId(7L);
        agent.setStatus(AgentStatus.ENABLED);
        return agent;
    }

    private static EvalArtifact okArtifact(String sessionId, String traceId, String answer) {
        EvalArtifact artifact = new EvalArtifact();
        artifact.setSessionId(sessionId);
        artifact.setTraceId(traceId);
        artifact.setStatus(RunStatus.SUCCESS.name());
        artifact.setFinalAnswer(answer);
        return artifact;
    }
}
