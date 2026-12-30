package com.agenthub.eval.application;

import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.agent.domain.model.AgentStatus;
import com.agenthub.agent.domain.repository.AgentDefRepository;
import com.agenthub.agent.domain.repository.MaDefRepository;
import com.agenthub.audit.domain.OperLogWriter;
import com.agenthub.common.web.OperatorContext;
import com.agenthub.eval.api.dto.EvalImportResp;
import com.agenthub.eval.api.dto.EvalOnlinePromoteReq;
import com.agenthub.eval.api.dto.EvalOnlineScorePageReq;
import com.agenthub.eval.api.dto.EvalOnlineSummaryReq;
import com.agenthub.eval.api.dto.EvalOnlineSummaryResp;
import com.agenthub.eval.api.dto.EvalResultPageReq;
import com.agenthub.eval.api.dto.EvalResultResp;
import com.agenthub.eval.api.dto.EvalRunCreateReq;
import com.agenthub.eval.api.dto.EvalRunResp;
import com.agenthub.eval.api.dto.EvalSuiteCreateReq;
import com.agenthub.eval.domain.model.EvalArtifact;
import com.agenthub.eval.domain.model.EvalCase;
import com.agenthub.eval.domain.model.EvalOnlineScore;
import com.agenthub.eval.domain.service.EvalAssertions;
import com.agenthub.eval.domain.service.JudgeModelResolver;
import com.agenthub.eval.domain.service.OpenJudgeScorerPort;
import com.agenthub.eval.domain.service.TrialEvalPort;
import com.agenthub.eval.infra.EvalProperties;
import com.agenthub.eval.infra.EvalTraceArtifactReader;
import com.agenthub.eval.infra.EvalWorkspaceFileReader;
import com.agenthub.eval.support.InMemoryEvalCaseRepository;
import com.agenthub.eval.support.InMemoryEvalOnlineScoreRepository;
import com.agenthub.eval.support.InMemoryEvalResultRepository;
import com.agenthub.eval.support.InMemoryEvalRunRepository;
import com.agenthub.eval.support.InMemoryEvalSuiteRepository;
import com.agenthub.model.domain.repository.ModelInstanceRepository;
import com.agenthub.obs.domain.model.ObsStatus;
import com.agenthub.obs.domain.model.ObsTrace;
import com.agenthub.obs.domain.repository.ObsSpanRepository;
import com.agenthub.obs.domain.repository.ObsTraceRepository;
import com.agenthub.runtime.domain.model.EntryChannel;
import com.agenthub.runtime.domain.model.EventType;
import com.agenthub.runtime.domain.model.RunEvent;
import com.agenthub.runtime.domain.model.RunSession;
import com.agenthub.runtime.domain.model.RunStatus;
import com.agenthub.runtime.domain.repository.RunEventRepository;
import com.agenthub.runtime.domain.repository.RunSessionRepository;
import com.agenthub.workflow.domain.repository.WorkflowDefRepository;
import com.fasterxml.jackson.databind.JsonNode;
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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 线上异步打分、按时间汇总、失败留进回归。所属域：eval。
 * <p>全程内存仓储 + mock 追踪，不连库、不起服务、不真打模型。
 */
class EvalOnlineScoreTest {

    private final ObjectMapper json = new ObjectMapper();
    private final InMemoryEvalOnlineScoreRepository scores = new InMemoryEvalOnlineScoreRepository();
    private final InMemoryEvalSuiteRepository suites = new InMemoryEvalSuiteRepository();
    private final InMemoryEvalCaseRepository cases = new InMemoryEvalCaseRepository();
    private final InMemoryEvalRunRepository runs = new InMemoryEvalRunRepository();
    private final InMemoryEvalResultRepository results = new InMemoryEvalResultRepository();
    private final OperLogWriter operLog = mock(OperLogWriter.class);
    private final ObsTraceRepository traces = mock(ObsTraceRepository.class);
    private final ObsSpanRepository spans = mock(ObsSpanRepository.class);
    private final RunSessionRepository sessions = mock(RunSessionRepository.class);
    private final RunEventRepository events = mock(RunEventRepository.class);
    private final EvalTraceArtifactReader traceReader = mock(EvalTraceArtifactReader.class);
    private final EvalWorkspaceFileReader fileReader = mock(EvalWorkspaceFileReader.class);
    private final TrialEvalPort trialPort = mock(TrialEvalPort.class);
    private final AgentDefRepository agents = mock(AgentDefRepository.class);
    private final MaDefRepository maDefs = mock(MaDefRepository.class);
    private final WorkflowDefRepository workflowDefs = mock(WorkflowDefRepository.class);

    @TempDir
    Path tempWorkspace;

    private OnlineEvalScorerAppService scorer;
    private OnlineEvalAppService online;
    private CaseStoreAppService caseStore;
    private EvalRunAppService runService;
    private EvalRunnerAppService runner;
    private RunSession session;

    @BeforeEach
    void setUp() {
        EvalProperties properties = new EvalProperties();
        properties.getReport().setWorkspaceDir(tempWorkspace.toString());
        properties.getReport().setWriteWorkspace(false);
        OperatorContext operator = mock(OperatorContext.class);
        when(operator.requireUserId()).thenReturn(100L);
        when(operator.userIdOrNull()).thenReturn(100L);

        EvalAssembler assembler = new EvalAssembler(json);
        scorer = new OnlineEvalScorerAppService(scores, traces, spans, sessions, events,
                traceReader, fileReader, () -> 1L, json, properties);
        caseStore = new CaseStoreAppService(suites, cases, assembler,
                new EvalSampleCatalog(new DefaultResourceLoader(), json, properties),
                () -> 1L, operator, operLog, json);
        online = new OnlineEvalAppService(scores, caseStore, assembler, () -> 1L, operLog, json);
        runner = new EvalRunnerAppService(runs, results, cases, agents, maDefs, workflowDefs, trialPort,
                mock(OpenJudgeScorerPort.class), new ReportBuilder(json, properties), new EvalRunFlight(),
                assembler, () -> 1L, operator, operLog, properties, json, mock(JudgeModelResolver.class));
        runService = new EvalRunAppService(suites, cases, runs, results, assembler,
                () -> 1L, operator, operLog, json, runner, properties, mock(ModelInstanceRepository.class));

        session = workbenchSession();
        when(sessions.findById(88L)).thenReturn(Optional.of(session));
        when(events.findLatestWaitingChoice(anyLong())).thenReturn(Optional.empty());
        when(events.listBySessionId(88L)).thenReturn(List.of(userEvent("这一轮原话", LocalDateTime.of(2026, 12, 30, 10, 5))));
        when(spans.listByTraceId(anyString())).thenReturn(List.of());
        when(agents.findById(7L)).thenReturn(Optional.of(enabledAgent(7L)));
        when(trialPort.runCase(any())).thenReturn(okArtifact());
    }

    /**
     * 对话页一轮到达终态后留下线上打分，记录指向这次的 trace_id。
     */
    @Test
    void terminalWorkbenchTurnLeavesScorePointingAtTrace() {
        ObsTrace trace = finishedTrace("t-live", ObsStatus.OK, LocalDateTime.of(2026, 12, 30, 10, 6));
        when(traces.findByTraceId("t-live")).thenReturn(Optional.of(trace));

        scorer.scoreTrace("t-live");

        EvalOnlineScore row = scores.findByTraceId("t-live").orElseThrow();
        assertEquals("t-live", row.getTraceId());
        assertEquals(88L, row.getSessionId());
        assertEquals("PASS", row.getVerdict());
        assertEquals("AGENT", row.getTargetType());
        assertEquals(7L, row.getTargetId());
        assertTrue(row.getChecksJson().contains("finished_normally"));
        assertTrue(row.getInputJson().contains("这一轮原话"));
        assertEquals("SUCCESS", session.getStatus());
    }

    /**
     * 打分出错时写 ERROR 行，这一轮对话终态保持不变。
     */
    @Test
    void scoringErrorDoesNotChangeChatTerminalState() {
        session.setStatus(RunStatus.SUCCESS.name());
        ObsTrace trace = finishedTrace("t-err", ObsStatus.OK, LocalDateTime.of(2026, 12, 30, 11, 0));
        when(traces.findByTraceId("t-err")).thenReturn(Optional.of(trace));
        when(events.listBySessionId(88L)).thenThrow(new IllegalStateException("事件读失败"));

        scorer.scoreTrace("t-err");

        EvalOnlineScore row = scores.findByTraceId("t-err").orElseThrow();
        assertEquals("ERROR", row.getVerdict());
        assertEquals("t-err", row.getTraceId());
        assertEquals(RunStatus.SUCCESS.name(), session.getStatus());
    }

    /**
     * 按天或按周的汇总给出通过情况、失败原因、耗时和调用次数，并能按被测对象筛选。
     */
    @Test
    void summaryByDayOrWeekFiltersByTarget() {
        scores.insertIfAbsent(scoreRow("t-d1", "AGENT", 7L, "PASS",
                LocalDateTime.of(2026, 12, 28, 9, 0), 10, 1, 0, null));
        scores.insertIfAbsent(scoreRow("t-d2", "AGENT", 7L, "FAIL",
                LocalDateTime.of(2026, 12, 29, 9, 0), 30, 2, 1, "[\"这一轮没有正常结束\"]"));
        scores.insertIfAbsent(scoreRow("t-d3", "MA", 3L, "FAIL",
                LocalDateTime.of(2026, 12, 29, 10, 0), 40, 3, 2, "[\"过程中有出错的工具或步骤\"]"));
        scores.insertIfAbsent(scoreRow("t-w0", "AGENT", 7L, "PASS",
                LocalDateTime.of(2026, 12, 22, 9, 0), 8, 1, 0, null));

        EvalOnlineSummaryReq day = new EvalOnlineSummaryReq();
        day.setGrain("day");
        day.setFrom("2026-12-28");
        day.setTo("2026-12-29");
        day.setTargetType("AGENT");
        day.setTargetId(7L);
        EvalOnlineSummaryResp dayResp = online.summarize(day);
        assertEquals("day", dayResp.getGrain());
        assertEquals(2, dayResp.getBuckets().size());
        EvalOnlineSummaryResp.Bucket day28 = dayResp.getBuckets().get(0);
        assertEquals("2026-12-28", day28.getPeriod());
        assertEquals(1, day28.getPassed());
        assertEquals(1.0, day28.getPassRate());
        assertEquals(10.0, day28.getAvgLatencyMs());
        assertEquals(1.0, day28.getAvgLlmCallCount());
        EvalOnlineSummaryResp.Bucket day29 = dayResp.getBuckets().get(1);
        assertEquals("2026-12-29", day29.getPeriod());
        assertEquals(1, day29.getFailed());
        assertEquals(1, day29.getFailReasons().get("这一轮没有正常结束"));
        assertEquals(30.0, day29.getAvgLatencyMs());
        assertEquals(2.0, day29.getAvgLlmCallCount());
        assertEquals(1.0, day29.getAvgToolCallCount());

        EvalOnlineSummaryReq week = new EvalOnlineSummaryReq();
        week.setGrain("week");
        week.setTargetType("AGENT");
        week.setTargetId(7L);
        EvalOnlineSummaryResp weekResp = online.summarize(week);
        assertEquals("week", weekResp.getGrain());
        assertEquals(2, weekResp.getBuckets().size());
        assertEquals("2026-12-21", weekResp.getBuckets().get(0).getPeriod());
        assertEquals(1, weekResp.getBuckets().get(0).getPassed());
        assertEquals("2026-12-28", weekResp.getBuckets().get(1).getPeriod());
        assertEquals(2, weekResp.getBuckets().get(1).getTotal());
        assertEquals(1, weekResp.getBuckets().get(1).getPassed());
        assertEquals(1, weekResp.getBuckets().get(1).getFailed());

        EvalOnlineScorePageReq page = new EvalOnlineScorePageReq();
        page.setTargetType("MA");
        page.setTargetId(3L);
        assertEquals(1, online.page(page).getTotal());
        assertEquals("t-d3", online.page(page).getRecords().get(0).getTraceId());
    }

    /**
     * 线上失败留进回归时带回原始输入；多轮带回前文，并保留对象类型和追踪指针。
     */
    @Test
    void promoteFailedTurnKeepsOriginalInputAndPriorTurns() throws Exception {
        ObsTrace trace = finishedTrace("t-fail", ObsStatus.ERROR, LocalDateTime.of(2026, 12, 30, 10, 6));
        when(traces.findByTraceId("t-fail")).thenReturn(Optional.of(trace));
        when(events.listBySessionId(88L)).thenReturn(List.of(
                userEvent("前文问题", LocalDateTime.of(2026, 12, 30, 10, 0)),
                userEvent("这一轮原话", LocalDateTime.of(2026, 12, 30, 10, 5)),
                userEvent("下一句不该带", LocalDateTime.of(2026, 12, 30, 10, 10))));

        scorer.scoreTrace("t-fail");
        EvalOnlineScore scored = scores.findByTraceId("t-fail").orElseThrow();
        assertEquals("FAIL", scored.getVerdict());

        Long suiteId = emptySuite("t.online.promote");
        EvalOnlinePromoteReq req = new EvalOnlinePromoteReq();
        req.setSuiteId(suiteId);
        req.setCaseKey("ol-fail");
        EvalImportResp promoted = online.promote(scored.getId(), req);
        EvalCase copied = cases.findByKey(suiteId, promoted.getCurrentVersion(), "ol-fail").orElseThrow();

        JsonNode input = json.readTree(copied.getInputJson());
        assertEquals("这一轮原话", input.get("message").asText());
        assertEquals(2, input.get("turns").size());
        assertEquals("前文问题", input.get("turns").get(0).asText());
        assertEquals("这一轮原话", input.get("turns").get(1).asText());
        assertFalse(copied.getInputJson().contains("下一句不该带"));
        assertEquals("AGENT", copied.getTargetType());
        assertTrue(copied.getExpectJson().contains("t-fail"));
        assertTrue(copied.getTagsJson().contains("待补断言"));
        assertTrue(EvalAssertions.missing(copied.getAssertionsJson(), json));
    }

    /**
     * 线上回流写入的用例是待补断言，不计入通过，补好前不进门禁。
     */
    @Test
    void promotedOnlineCaseIsPendingAssertAndFailsGate() {
        ObsTrace trace = finishedTrace("t-gate", ObsStatus.ERROR, LocalDateTime.of(2026, 12, 30, 12, 0));
        when(traces.findByTraceId("t-gate")).thenReturn(Optional.of(trace));
        scorer.scoreTrace("t-gate");
        Long scoreId = scores.findByTraceId("t-gate").orElseThrow().getId();

        Long suiteId = emptySuite("t.online.gate");
        EvalOnlinePromoteReq promote = new EvalOnlinePromoteReq();
        promote.setSuiteId(suiteId);
        promote.setCaseKey("ol-gate");
        online.promote(scoreId, promote);

        EvalRunCreateReq req = new EvalRunCreateReq();
        req.setSuiteId(suiteId);
        req.setAgentId(7L);
        EvalRunResp created = runService.createRun(req);
        EvalRunResp finished = runner.execute(created.getId());

        assertEquals(0, finished.getPassed());
        assertEquals(0, finished.getGatePassed());
        EvalResultPageReq pageReq = new EvalResultPageReq();
        pageReq.setSize(50);
        EvalResultResp row = runService.listResults(created.getId(), pageReq).getRecords().get(0);
        assertEquals("PENDING_ASSERT", row.getVerdict());
        assertNotEquals("PASS", row.getVerdict());
    }

    private Long emptySuite(String key) {
        EvalSuiteCreateReq req = new EvalSuiteCreateReq();
        req.setSuiteKey(key);
        req.setName("线上回流套件");
        return caseStore.create(req).getId();
    }

    private RunSession workbenchSession() {
        RunSession one = new RunSession();
        one.setId(88L);
        one.setAgentId(7L);
        one.setEntryChannel(EntryChannel.WORKBENCH.name());
        one.setSessionTitle("工作台对话");
        one.setStatus(RunStatus.SUCCESS.name());
        return one;
    }

    private ObsTrace finishedTrace(String traceId, ObsStatus status, LocalDateTime end) {
        ObsTrace trace = new ObsTrace();
        trace.setTraceId(traceId);
        trace.setSessionId(88L);
        trace.setAgentId(7L);
        trace.setStatus(status);
        trace.setEndTime(end);
        trace.setLatencyMs(18);
        trace.setLlmCallCount(1);
        trace.setToolCallCount(0);
        return trace;
    }

    private RunEvent userEvent(String text, LocalDateTime time) {
        RunEvent event = new RunEvent();
        event.setEventType(EventType.USER.code());
        event.setContentText(text);
        event.setCreateTime(time);
        return event;
    }

    private EvalOnlineScore scoreRow(String traceId, String targetType, Long targetId, String verdict,
                                     LocalDateTime finished, int latency, int llm, int tool, String reasons) {
        EvalOnlineScore row = new EvalOnlineScore();
        row.setTenantId(1L);
        row.setSessionId(88L);
        row.setTraceId(traceId);
        row.setTargetType(targetType);
        row.setTargetId(targetId);
        row.setVerdict(verdict);
        row.setRulePassed("PASS".equals(verdict) ? 1 : 0);
        row.setFailReasonsJson(reasons);
        row.setLatencyMs(latency);
        row.setLlmCallCount(llm);
        row.setToolCallCount(tool);
        row.setFinishedTime(finished);
        row.setInputJson("{\"message\":\"原话\"}");
        return row;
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
}
