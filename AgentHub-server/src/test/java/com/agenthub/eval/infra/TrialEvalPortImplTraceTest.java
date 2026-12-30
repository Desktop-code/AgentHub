package com.agenthub.eval.infra;

import com.agenthub.common.api.PageResult;
import com.agenthub.eval.application.EvalRunFlight;
import com.agenthub.eval.domain.model.EvalArtifact;
import com.agenthub.eval.domain.model.EvalTrialRequest;
import com.agenthub.obs.domain.model.ObsSpan;
import com.agenthub.obs.domain.model.ObsStatus;
import com.agenthub.obs.domain.model.ObsTrace;
import com.agenthub.obs.domain.model.SpanType;
import com.agenthub.obs.domain.repository.ObsSpanRepository;
import com.agenthub.obs.domain.repository.ObsTraceRepository;
import com.agenthub.runtime.api.dto.EventResp;
import com.agenthub.runtime.api.dto.MessageResp;
import com.agenthub.runtime.api.dto.SessionResp;
import com.agenthub.runtime.application.TrialRunAppService;
import com.agenthub.runtime.application.session.TrialSessionAppService;
import com.agenthub.runtime.domain.model.RunStatus;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * TrialEvalPort 产物改从调用追踪读取。所属域：eval。
 * <p>事件摘要里即使有工具名，成败仍以追踪 toolSuccess 为准。mock trial / obs，不起服务。
 */
class TrialEvalPortImplTraceTest {

    private TrialSessionAppService sessions;
    private TrialRunAppService runs;
    private ObsTraceRepository traces;
    private ObsSpanRepository spans;
    private TrialEvalPortImpl port;

    @BeforeEach
    void setUp() {
        sessions = mock(TrialSessionAppService.class);
        runs = mock(TrialRunAppService.class);
        traces = mock(ObsTraceRepository.class);
        spans = mock(ObsSpanRepository.class);
        EvalTraceArtifactReader reader = new EvalTraceArtifactReader(traces, spans, new ObjectMapper());
        port = new TrialEvalPortImpl(sessions, runs, reader, mock(EvalWorkspaceFileReader.class), new EvalRunFlight());
        bindWebContext();
    }

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
    }

    /**
     * 事件摘要只有工具名时，产物仍按追踪写出失败，且不把缓存命中写成否。
     */
    @Test
    void runCaseReadsToolFailureFromTraceNotEvents() {
        SessionResp session = new SessionResp();
        session.setId(42L);
        when(sessions.create(7L)).thenReturn(session);
        when(sessions.rename(eq(42L), anyString())).thenReturn(session);

        MessageResp ok = new MessageResp();
        ok.setStatus(RunStatus.SUCCESS.name());
        ok.setAssistantPreview("done");
        EventResp event = new EventResp();
        event.setEventType("TOOL");
        event.setSummary("search");
        ok.setEvents(List.of(event));
        when(runs.send(eq(42L), eq("ping"))).thenReturn(ok);

        ObsTrace trace = new ObsTrace();
        trace.setTraceId("tr-eval");
        trace.setLlmCallCount(2);
        trace.setToolCallCount(1);
        when(traces.page(any())).thenReturn(PageResult.of(1, 1, 100, List.of(trace)));

        ObsSpan tool = new ObsSpan();
        tool.setSpanType(SpanType.TOOL);
        tool.setToolName("search");
        tool.setToolSuccess(0);
        tool.setStatus(ObsStatus.ERROR);
        tool.setInputText("{\"api_key\":\"sk-abcdefg\"}");
        when(spans.listByTraceId("tr-eval")).thenReturn(List.of(tool));

        EvalArtifact artifact = port.runCase(req());
        assertEquals("tr-eval", artifact.getTraceId());
        assertEquals(1, artifact.getToolCalls().size());
        assertEquals("search", artifact.getToolCalls().get(0).getName());
        assertEquals(Boolean.FALSE, artifact.getToolCalls().get(0).getSuccess());
        assertFalse(artifact.getToolCalls().get(0).getArgsDigest().contains("sk-abcdefg"));
        assertEquals(2, artifact.getLlmCallCount());
        assertEquals(1, artifact.getToolCallCount());
        assertNull(artifact.getCacheHit());
        assertNull(artifact.getFinishReason());
        assertNull(artifact.getPromptBreakdown());
    }

    private static void bindWebContext() {
        HttpServletRequest request = mock(HttpServletRequest.class);
        HttpServletResponse response = mock(HttpServletResponse.class);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request, response));
    }

    private static EvalTrialRequest req() {
        EvalTrialRequest request = new EvalTrialRequest();
        request.setAgentId(7L);
        request.setEvalRunId(1L);
        request.setCaseKey("c0");
        request.setMessage("ping");
        request.setTimeoutMs(5_000L);
        return request;
    }
}
