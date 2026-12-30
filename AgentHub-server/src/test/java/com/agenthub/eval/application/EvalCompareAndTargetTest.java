package com.agenthub.eval.application;

import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.agent.domain.model.AgentStatus;
import com.agenthub.agent.domain.repository.AgentDefRepository;
import com.agenthub.agent.domain.repository.MaDefRepository;
import com.agenthub.audit.domain.OperLogWriter;
import com.agenthub.common.web.OperatorContext;
import com.agenthub.eval.api.dto.EvalBadCasePageReq;
import com.agenthub.eval.api.dto.EvalCompareReq;
import com.agenthub.eval.api.dto.EvalCompareResp;
import com.agenthub.eval.api.dto.EvalFillAssertionsReq;
import com.agenthub.eval.api.dto.EvalImportResp;
import com.agenthub.eval.api.dto.EvalPromoteFromResultReq;
import com.agenthub.eval.api.dto.EvalResultResp;
import com.agenthub.eval.api.dto.EvalRunCreateReq;
import com.agenthub.eval.api.dto.EvalRunResp;
import com.agenthub.eval.api.dto.EvalSuiteCreateReq;
import com.agenthub.eval.domain.model.EvalArtifact;
import com.agenthub.eval.domain.model.EvalCase;
import com.agenthub.eval.domain.model.EvalCaseSpec;
import com.agenthub.eval.domain.model.EvalRun;
import com.agenthub.eval.domain.model.EvalRunStatus;
import com.agenthub.eval.domain.model.EvalVerdict;
import com.agenthub.eval.domain.service.EvalCompareClassifier;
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
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.DefaultResourceLoader;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 被测对象对齐、对比、待补断言与回流输入。所属域：eval。
 * <p>全程内存仓储 + mock 试跑，不连库、不起服务、不真打模型。
 */
class EvalCompareAndTargetTest {

    private final ObjectMapper json = new ObjectMapper();
    private final InMemoryEvalSuiteRepository suites = new InMemoryEvalSuiteRepository();
    private final InMemoryEvalCaseRepository cases = new InMemoryEvalCaseRepository();
    private final InMemoryEvalRunRepository runs = new InMemoryEvalRunRepository();
    private final InMemoryEvalResultRepository results = new InMemoryEvalResultRepository();
    private final OperLogWriter operLog = mock(OperLogWriter.class);
    private final TrialEvalPort trialPort = mock(TrialEvalPort.class);
    private final AgentDefRepository agents = mock(AgentDefRepository.class);
    private final MaDefRepository maDefs = mock(MaDefRepository.class);
    private final com.agenthub.workflow.domain.repository.WorkflowDefRepository workflowDefs =
            mock(com.agenthub.workflow.domain.repository.WorkflowDefRepository.class);

    @TempDir
    Path tempWorkspace;

    private CaseStoreAppService caseStore;
    private EvalRunAppService runService;
    private EvalRunnerAppService runner;
    private EvalCompareAppService compare;
    private EvalBadCaseAppService badCases;
    private Long mixedSuiteId;

    @BeforeEach
    void setUp() {
        EvalProperties properties = new EvalProperties();
        properties.getReport().setWorkspaceDir(tempWorkspace.toString());
        properties.getReport().setWriteWorkspace(false);
        OperatorContext operator = mock(OperatorContext.class);
        when(operator.requireUserId()).thenReturn(100L);
        when(operator.userIdOrNull()).thenReturn(100L);

        EvalAssembler assembler = new EvalAssembler(json);
        caseStore = new CaseStoreAppService(suites, cases, assembler,
                new EvalSampleCatalog(new DefaultResourceLoader(), json, properties),
                () -> 1L, operator, operLog, json);
        runner = new EvalRunnerAppService(runs, results, cases, agents, maDefs, workflowDefs, trialPort,
                mock(OpenJudgeScorerPort.class), new ReportBuilder(json, properties), new EvalRunFlight(),
                assembler, () -> 1L, operator, operLog, properties, json, mock(JudgeModelResolver.class));
        runService = new EvalRunAppService(suites, cases, runs, results, assembler,
                () -> 1L, operator, operLog, json, runner, properties, mock(ModelInstanceRepository.class));
        compare = new EvalCompareAppService(runs, results, cases, assembler, () -> 1L);
        badCases = new EvalBadCaseAppService(results, runs, cases, caseStore, assembler,
                () -> 1L, operator, operLog, json);

        mixedSuiteId = caseStore.create(mixedSuite()).getId();
        when(agents.findById(7L)).thenReturn(Optional.of(enabledAgent(7L)));
        when(trialPort.runCase(any())).thenReturn(okArtifact());
        com.agenthub.workflow.domain.model.WorkflowDef workflow = new com.agenthub.workflow.domain.model.WorkflowDef();
        workflow.setId(3L);
        workflow.setDefaultReleaseId(30L);
        when(workflowDefs.findById(3L)).thenReturn(Optional.of(workflow));
    }

    /**
     * 同一套件混放三类用例时，一次 Agent 跑批只收 Agent 用例，其它类型不进本 run、也不算通过。
     */
    @Test
    void createRunOnlyKeepsCasesOfSameTargetType() {
        EvalRunCreateReq req = new EvalRunCreateReq();
        req.setSuiteId(mixedSuiteId);
        req.setTargetType("AGENT");
        req.setTargetId(7L);
        EvalRunResp created = runService.createRun(req);

        assertEquals("AGENT", created.getTargetType());
        assertEquals(7L, created.getTargetId());
        assertEquals(1, created.getTotalCases());
        List<EvalResultResp> rows = runService.listResults(created.getId(), pageReq()).getRecords();
        assertEquals(List.of("agent-1"), rows.stream().map(EvalResultResp::getCaseKey).toList());
        assertEquals(0, created.getPassed());
    }

    /**
     * 同一套件版本、同一被测对象的两次跑批，按用例分成变差 / 修复 / 不变 / 出错。
     */
    @Test
    void compareSameObjectClassifiesWorseFixedSameError() {
        Long suiteId = caseStore.create(fourAgentCases("t.cmp")).getId();
        Long beforeId = finishRun(suiteId, 7L, "AGENT",
                EvalVerdict.PASS, EvalVerdict.FAIL, EvalVerdict.PASS, EvalVerdict.ERROR);
        Long afterId = finishRun(suiteId, 7L, "AGENT",
                EvalVerdict.FAIL, EvalVerdict.PASS, EvalVerdict.PASS, EvalVerdict.PASS);

        EvalCompareReq req = new EvalCompareReq();
        req.setBeforeRunId(beforeId);
        req.setAfterRunId(afterId);
        EvalCompareResp resp = compare.compare(req);

        assertTrue(resp.isComparable());
        assertEquals(1, resp.getWorseCount());
        assertEquals(1, resp.getFixedCount());
        assertEquals(1, resp.getSameCount());
        assertEquals(1, resp.getErrorCount());
        assertEquals(EvalCompareClassifier.WORSE, changeOf(resp, "c0"));
        assertEquals(EvalCompareClassifier.FIXED, changeOf(resp, "c1"));
        assertEquals(EvalCompareClassifier.SAME, changeOf(resp, "c2"));
        assertEquals(EvalCompareClassifier.ERROR, changeOf(resp, "c3"));
    }

    /**
     * 被测对象不同，或套件版本不同时，对比被拦住并写明原因。
     */
    @Test
    void compareBlocksDifferentObjectOrSuiteVersion() {
        Long suiteId = caseStore.create(fourAgentCases("t.block")).getId();
        Long agentRun = finishRun(suiteId, 7L, "AGENT",
                EvalVerdict.PASS, EvalVerdict.PASS, EvalVerdict.PASS, EvalVerdict.PASS);
        Long otherAgent = finishRun(suiteId, 8L, "AGENT",
                EvalVerdict.PASS, EvalVerdict.PASS, EvalVerdict.PASS, EvalVerdict.PASS);

        EvalCompareReq objectDiff = new EvalCompareReq();
        objectDiff.setBeforeRunId(agentRun);
        objectDiff.setAfterRunId(otherAgent);
        EvalCompareResp blockedObject = compare.compare(objectDiff);
        assertFalse(blockedObject.isComparable());
        assertTrue(blockedObject.getReason().contains("被测对象不同"));

        caseStore.importSuite(suiteId, fourAgentSpec("t.block"));
        Long v2 = finishRun(suiteId, 7L, "AGENT",
                EvalVerdict.PASS, EvalVerdict.PASS, EvalVerdict.PASS, EvalVerdict.PASS);
        EvalCompareReq versionDiff = new EvalCompareReq();
        versionDiff.setBeforeRunId(agentRun);
        versionDiff.setAfterRunId(v2);
        EvalCompareResp blockedVersion = compare.compare(versionDiff);
        assertFalse(blockedVersion.isComparable());
        assertTrue(blockedVersion.getReason().contains("套件版本不同"));
    }

    /**
     * 没有断言的用例跑完是待补断言，不计入通过，门禁不过。
     */
    @Test
    void missingAssertionsArePendingAssertNotPassAndFailGate() {
        Long suiteId = caseStore.create(noAssertSuite("t.pending")).getId();
        EvalRunCreateReq req = new EvalRunCreateReq();
        req.setSuiteId(suiteId);
        req.setAgentId(7L);
        EvalRunResp created = runService.createRun(req);
        EvalRunResp finished = runner.execute(created.getId());

        assertEquals(0, finished.getPassed());
        assertEquals(0, finished.getGatePassed());
        EvalResultResp row = runService.listResults(created.getId(), pageReq()).getRecords().get(0);
        assertEquals("PENDING_ASSERT", row.getVerdict());
        assertNotEquals("PASS", row.getVerdict());

        EvalBadCasePageReq badReq = new EvalBadCasePageReq();
        badReq.setKind("PENDING_ASSERT");
        assertEquals(1, badCases.pageBadCases(badReq).getTotal());
        assertEquals("PENDING_ASSERT", badCases.pageBadCases(badReq).getRecords().get(0).getVerdict());
    }

    /**
     * 回流带回原始输入；没有断言时写入后仍无断言。补断言升版后，旧结果仍是待补断言。
     */
    @Test
    void promoteKeepsOriginalInputAndFillAssertDoesNotRewriteOldVerdict() {
        Long suiteId = caseStore.create(noAssertSuite("t.promote")).getId();
        EvalRunCreateReq req = new EvalRunCreateReq();
        req.setSuiteId(suiteId);
        req.setAgentId(7L);
        EvalRunResp created = runService.createRun(req);
        runner.execute(created.getId());
        Long resultId = results.listByRun(created.getId()).get(0).getId();

        EvalPromoteFromResultReq promote = new EvalPromoteFromResultReq();
        promote.setResultId(resultId);
        promote.setCaseKey("bc-origin");
        EvalImportResp promoted = badCases.promoteFromResult(suiteId, promote);
        EvalCase copied = cases.findByKey(suiteId, promoted.getCurrentVersion(), "bc-origin").orElseThrow();
        assertTrue(copied.getInputJson().contains("用户当时的原话"));
        assertFalse(copied.getInputJson().contains("占位"));
        assertTrue(copied.getAssertionsJson() == null
                || copied.getAssertionsJson().isBlank()
                || "[]".equals(copied.getAssertionsJson())
                || "null".equals(copied.getAssertionsJson()));

        ArrayNode assertions = json.createArrayNode();
        assertions.add(json.createObjectNode().put("type", "status_equals")
                .set("args", json.createObjectNode().put("status", "SUCCESS")));
        EvalFillAssertionsReq fill = new EvalFillAssertionsReq();
        fill.setResultId(resultId);
        fill.setAssertions(assertions);
        badCases.fillAssertions(fill);
        assertEquals(EvalVerdict.PENDING_ASSERT, results.findById(resultId).orElseThrow().getVerdict());
    }

    /**
     * 工作流作为被测对象时，跑批真正执行，不再以「还不能作为评测对象运行」失败。
     */
    @Test
    void workflowRunExecutesViaTrialPort() {
        EvalRunCreateReq req = new EvalRunCreateReq();
        req.setSuiteId(mixedSuiteId);
        req.setTargetType("WORKFLOW");
        req.setTargetId(3L);
        EvalRunResp created = runService.createRun(req);
        assertEquals("WORKFLOW", created.getTargetType());
        assertEquals(1, created.getTotalCases());

        EvalArtifact artifact = okArtifact();
        artifact.setWorkflowRunId(901L);
        artifact.setReachedTerminal(true);
        artifact.setSessionId("wf-901");
        artifact.setTraceId("wf-trace-1");
        when(trialPort.runCase(any())).thenReturn(artifact);

        EvalRunResp finished = runner.execute(created.getId());
        assertEquals("SUCCEEDED", finished.getStatus());
        assertEquals(1, finished.getPassed());
        if (finished.getErrorMessage() != null) {
            assertFalse(finished.getErrorMessage().contains("工作流目前还不能作为评测对象运行"));
        }
        EvalResultResp row = runService.listResults(created.getId(), pageReq()).getRecords().get(0);
        assertEquals("wf-901", row.getSessionId());
        assertEquals("wf-trace-1", row.getTraceId());
        assertEquals("PASS", row.getVerdict());
    }

    private Long finishRun(Long suiteId, Long agentId, String targetType, EvalVerdict... verdicts) {
        when(agents.findById(agentId)).thenReturn(Optional.of(enabledAgent(agentId)));
        EvalRunCreateReq req = new EvalRunCreateReq();
        req.setSuiteId(suiteId);
        req.setTargetType(targetType);
        req.setTargetId(agentId);
        EvalRunResp created = runService.createRun(req);
        List<String> keys = List.of("c0", "c1", "c2", "c3");
        for (int i = 0; i < verdicts.length; i++) {
            results.forceVerdict(created.getId(), keys.get(i), verdicts[i]);
        }
        EvalRun run = runs.findById(created.getId()).orElseThrow();
        run.setStatus(EvalRunStatus.FAILED);
        runs.updateState(run, 100L);
        return created.getId();
    }

    private static String changeOf(EvalCompareResp resp, String caseKey) {
        return resp.getItems().stream()
                .filter(one -> caseKey.equals(one.getCaseKey()))
                .findFirst()
                .orElseThrow()
                .getChange();
    }

    private EvalSuiteCreateReq mixedSuite() {
        EvalSuiteCreateReq req = new EvalSuiteCreateReq();
        req.setSuiteKey("t.mixed");
        req.setName("混合套件");
        req.setCases(List.of(
                typedCase("agent-1", "AGENT", "问题甲"),
                typedCase("ma-1", "MA", "问题乙"),
                typedCase("wf-1", "WORKFLOW", "问题丙")));
        return req;
    }

    private EvalSuiteCreateReq fourAgentCases(String key) {
        EvalSuiteCreateReq req = new EvalSuiteCreateReq();
        req.setSuiteKey(key);
        req.setName("对比套件");
        req.setCases(List.of(
                typedCase("c0", "AGENT", "问0"),
                typedCase("c1", "AGENT", "问1"),
                typedCase("c2", "AGENT", "问2"),
                typedCase("c3", "AGENT", "问3")));
        return req;
    }

    private com.agenthub.eval.domain.model.EvalSuiteSpec fourAgentSpec(String key) {
        com.agenthub.eval.domain.model.EvalSuiteSpec spec = new com.agenthub.eval.domain.model.EvalSuiteSpec();
        spec.setSuiteKey(key);
        spec.setName("对比套件");
        spec.setCases(fourAgentCases(key).getCases());
        return spec;
    }

    private EvalSuiteCreateReq noAssertSuite(String key) {
        EvalSuiteCreateReq req = new EvalSuiteCreateReq();
        req.setSuiteKey(key);
        req.setName("无断言套件");
        EvalCaseSpec one = new EvalCaseSpec();
        one.setCaseKey("need-assert");
        one.setTitle("待补断言用例");
        one.setTargetType("AGENT");
        one.setInput(json.createObjectNode().put("message", "用户当时的原话"));
        one.setEnabled(1);
        req.setCases(List.of(one));
        return req;
    }

    private EvalCaseSpec typedCase(String key, String targetType, String message) {
        EvalCaseSpec one = new EvalCaseSpec();
        one.setCaseKey(key);
        one.setTitle("用例 " + key);
        one.setTargetType(targetType);
        one.setInput(json.createObjectNode().put("message", message));
        one.setEnabled(1);
        one.setAssertions(json.createArrayNode().add(json.createObjectNode()
                .put("type", "status_equals")
                .set("args", json.createObjectNode().put("status", "SUCCESS"))));
        return one;
    }

    private AgentDef enabledAgent(Long id) {
        AgentDef agent = new AgentDef();
        agent.setId(id);
        agent.setName("评测 Agent");
        agent.setStatus(AgentStatus.ENABLED);
        agent.setRunMode("REACT");
        agent.setUpdateTime(LocalDateTime.of(2026, 11, 3, 12, 0));
        return agent;
    }

    private EvalArtifact okArtifact() {
        EvalArtifact artifact = new EvalArtifact();
        artifact.setSessionId("88");
        artifact.setTraceId("trace-1");
        artifact.setStatus(RunStatus.SUCCESS.name());
        artifact.setFinalAnswer("答案");
        artifact.setCacheHit(false);
        artifact.setLatencyMs(12);
        return artifact;
    }

    private com.agenthub.eval.api.dto.EvalResultPageReq pageReq() {
        com.agenthub.eval.api.dto.EvalResultPageReq req = new com.agenthub.eval.api.dto.EvalResultPageReq();
        req.setSize(50);
        return req;
    }
}
