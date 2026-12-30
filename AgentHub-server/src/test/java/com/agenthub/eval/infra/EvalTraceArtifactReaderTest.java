package com.agenthub.eval.infra;

import com.agenthub.common.api.PageResult;
import com.agenthub.eval.domain.model.EvalArtifact;
import com.agenthub.obs.domain.model.ObsSpan;
import com.agenthub.obs.domain.model.ObsStatus;
import com.agenthub.obs.domain.model.ObsTrace;
import com.agenthub.obs.domain.model.SpanType;
import com.agenthub.obs.domain.repository.ObsSpanRepository;
import com.agenthub.obs.domain.repository.ObsTraceRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 评测产物从调用追踪回填。所属域：eval。
 * <p>覆盖：工具真实成败、入参打码、缓存/分段/结束原因缺失留空、调用次数取追踪汇总。
 * 不连库、不起服务、不打模型。
 */
class EvalTraceArtifactReaderTest {

    private ObsTraceRepository traces;
    private ObsSpanRepository spans;
    private EvalTraceArtifactReader reader;

    @BeforeEach
    void setUp() {
        traces = mock(ObsTraceRepository.class);
        spans = mock(ObsSpanRepository.class);
        reader = new EvalTraceArtifactReader(traces, spans, new ObjectMapper());
    }

    /**
     * 工具成功和失败按追踪 toolSuccess 分开写，失败不得写成成功。
     */
    @Test
    void toolSuccessAndFailureComeFromTrace() {
        ObsTrace trace = trace("tr-1", 2, 2, "stop");
        ObsSpan ok = tool("search", 1, "{\"q\":\"杭州\"}");
        ObsSpan fail = tool("calc", 0, "{\"x\":1}");
        EvalArtifact artifact = new EvalArtifact();
        reader.fillFrom(artifact, List.of(trace), List.of(ok, fail));

        assertEquals(2, artifact.getToolCalls().size());
        assertEquals("search", artifact.getToolCalls().get(0).getName());
        assertEquals(Boolean.TRUE, artifact.getToolCalls().get(0).getSuccess());
        assertEquals("calc", artifact.getToolCalls().get(1).getName());
        assertEquals(Boolean.FALSE, artifact.getToolCalls().get(1).getSuccess());
        assertFalse(Boolean.TRUE.equals(artifact.getToolCalls().get(1).getSuccess()),
                "失败工具不能写成成功");
    }

    /**
     * 追踪写明 cache_hit / 分段 / 结束原因时写入真实值。
     */
    @Test
    void cachePromptAndFinishReasonComeFromTrace() {
        ObsTrace trace = trace("tr-2", 1, 0, "stop");
        trace.setAttrsJson("{\"cache_hit\":true}");
        ObsSpan llm = llm("{\"user_chars\":40,\"user_recent_chars\":10,\"prompt_chars\":80}");
        EvalArtifact artifact = new EvalArtifact();
        reader.fillFrom(artifact, List.of(trace), List.of(llm));

        assertEquals(Boolean.TRUE, artifact.getCacheHit());
        assertEquals("stop", artifact.getFinishReason());
        assertNotNull(artifact.getPromptBreakdown());
        assertEquals(40, artifact.getPromptBreakdown().get("user_total"));
        assertEquals(10, artifact.getPromptBreakdown().get("recent"));
    }

    /**
     * 追踪没有缓存、分段、结束原因时留空，不固定写成否，也不编结束原因。
     */
    @Test
    void missingCachePromptAndFinishReasonStayEmpty() {
        ObsTrace trace = trace("tr-3", 1, 0, null);
        ObsSpan llm = llm("{}");
        EvalArtifact artifact = new EvalArtifact();
        artifact.setCacheHit(Boolean.FALSE);
        artifact.setFinishReason("invented");
        reader.fillFrom(artifact, List.of(trace), List.of(llm));

        assertNull(artifact.getCacheHit(), "追踪没有缓存命中时必须留空");
        assertNull(artifact.getPromptBreakdown());
        assertNull(artifact.getFinishReason(), "追踪没有结束原因时必须留空");
    }

    /**
     * usage 带 prompt_cache_hit_tokens=0 视为真实未命中；字段缺失仍留空。
     */
    @Test
    void promptCacheTokensZeroIsMissAndAbsentStaysEmpty() {
        ObsTrace trace = trace("tr-4", 1, 0, "stop");
        ObsSpan miss = llm("{\"usage\":{\"prompt_tokens\":3,\"prompt_cache_hit_tokens\":0}}");
        EvalArtifact withZero = new EvalArtifact();
        reader.fillFrom(withZero, List.of(trace), List.of(miss));
        assertEquals(Boolean.FALSE, withZero.getCacheHit());

        ObsSpan noUsage = llm("{\"prompt_chars\":12}");
        EvalArtifact absent = new EvalArtifact();
        reader.fillFrom(absent, List.of(trace), List.of(noUsage));
        assertNull(absent.getCacheHit());
    }

    /**
     * 工具入参按调用追踪打码规则脱敏，密钥不得进入产物摘要。
     */
    @Test
    void toolArgsDigestIsMaskedWithObsRules() {
        ObsTrace trace = trace("tr-5", 0, 1, "stop");
        ObsSpan call = tool("http", 1,
                "{\"api_key\":\"sk-secretvalue\",\"city\":\"上海\",\"token\":\"abc123\"}");
        EvalArtifact artifact = new EvalArtifact();
        reader.fillFrom(artifact, List.of(trace), List.of(call));

        String digest = artifact.getToolCalls().get(0).getArgsDigest();
        assertNotNull(digest);
        assertTrue(digest.contains("上海"));
        assertFalse(digest.contains("sk-secretvalue"));
        assertFalse(digest.contains("abc123"));
        assertTrue(digest.contains("***"));
    }

    /**
     * LLM / 工具调用次数取追踪汇总列，不按事件条数重算。
     */
    @Test
    void callCountsComeFromTraceSummary() {
        ObsTrace trace = trace("tr-6", 4, 3, "stop");
        ObsSpan llm = llm("{}");
        ObsSpan tool = tool("search", 1, "{}");
        EvalArtifact artifact = new EvalArtifact();
        reader.fillFrom(artifact, List.of(trace), List.of(llm, tool));

        assertEquals(4, artifact.getLlmCallCount());
        assertEquals(3, artifact.getToolCallCount());
    }

    /**
     * 路由、子 Agent、检索命中：追踪里有就写入。
     */
    @Test
    void routeChildAndRetrieveComeFromTrace() {
        ObsTrace trace = trace("tr-7", 1, 1, "stop");
        ObsSpan route = new ObsSpan();
        route.setSpanType(SpanType.ROUTE);
        route.setRouteDecision("agent-b");
        route.setChildAgentId(22L);
        ObsSpan retrieve = new ObsSpan();
        retrieve.setSpanType(SpanType.RETRIEVE);
        retrieve.setRetrieveQuery("年假几天");
        retrieve.setRetrieveHitCount(3);
        retrieve.setRetrieveKbId(9L);
        retrieve.setRetrieveTopK(5);
        EvalArtifact artifact = new EvalArtifact();
        reader.fillFrom(artifact, List.of(trace), List.of(route, retrieve));

        assertEquals(List.of("agent-b"), artifact.getRouteDecisions());
        assertEquals(List.of(22L), artifact.getChildAgentIds());
        assertEquals(1, artifact.getRetrieveHits().size());
        assertEquals(3, artifact.getRetrieveHits().get(0).getHitCount());
        assertEquals("年假几天", artifact.getRetrieveHits().get(0).getQuery());
    }

    /**
     * 方案成员、交接和失败步骤从追踪 AGENT / 失败步读取。
     */
    @Test
    void membersHandoffsAndFailedStepsComeFromTrace() {
        ObsTrace trace = trace("tr-9", 2, 1, "stop");
        ObsSpan writer = agent("实现写手", 11L, ObsStatus.OK, null);
        ObsSpan checker = agent("体验检查", 12L, ObsStatus.OK, "{\"ma.role\":\"gate\"}");
        ObsSpan failed = tool("search", 0, "{}");
        EvalArtifact artifact = new EvalArtifact();
        reader.fillFrom(artifact, List.of(trace), List.of(writer, checker, failed));

        assertEquals(2, artifact.getMembers().size());
        assertEquals("实现写手", artifact.getMembers().get(0).getName());
        assertEquals("体验检查", artifact.getMembers().get(1).getName());
        assertEquals(Boolean.TRUE, artifact.getMembers().get(1).getCheck());
        assertEquals(1, artifact.getHandoffs().size());
        assertEquals("实现写手", artifact.getHandoffs().get(0).getFrom());
        assertEquals("体验检查", artifact.getHandoffs().get(0).getTo());
        assertTrue(artifact.getSteps().stream().anyMatch(step -> Boolean.FALSE.equals(step.getSuccess())));
    }

    /**
     * 按会话加载追踪后回填；仓储失败不抛，过程字段保持空。
     */
    @Test
    void fillBySessionReadsReposAndTraceFailureLeavesEmpty() {
        ObsTrace trace = trace("tr-8", 1, 1, "length");
        when(traces.page(any())).thenReturn(PageResult.of(1, 1, 100, List.of(trace)));
        when(spans.listByTraceId("tr-8")).thenReturn(List.of(tool("search", 0, "{\"password\":\"p@ss\"}")));

        EvalArtifact artifact = new EvalArtifact();
        reader.fill(artifact, "42");
        assertEquals("tr-8", artifact.getTraceId());
        assertEquals(Boolean.FALSE, artifact.getToolCalls().get(0).getSuccess());
        assertEquals("length", artifact.getFinishReason());
        assertFalse(artifact.getToolCalls().get(0).getArgsDigest().contains("p@ss"));

        when(traces.page(any())).thenThrow(new RuntimeException("obs down"));
        EvalArtifact empty = new EvalArtifact();
        reader.fill(empty, "42");
        assertNull(empty.getTraceId());
        assertTrue(empty.getToolCalls() == null || empty.getToolCalls().isEmpty());
        assertNull(empty.getCacheHit());
    }

    private static ObsTrace trace(String traceId, int llm, int tool, String finishReason) {
        ObsTrace trace = new ObsTrace();
        trace.setTraceId(traceId);
        trace.setLlmCallCount(llm);
        trace.setToolCallCount(tool);
        trace.setFinishReason(finishReason);
        return trace;
    }

    private static ObsSpan tool(String name, int success, String input) {
        ObsSpan span = new ObsSpan();
        span.setSpanType(SpanType.TOOL);
        span.setToolName(name);
        span.setName(name);
        span.setToolSuccess(success);
        span.setStatus(success == 1 ? ObsStatus.OK : ObsStatus.ERROR);
        span.setInputText(input);
        return span;
    }

    private static ObsSpan agent(String name, long agentId, ObsStatus status, String attrs) {
        ObsSpan span = new ObsSpan();
        span.setSpanType(SpanType.AGENT);
        span.setName(name);
        span.setAgentId(agentId);
        span.setStatus(status);
        span.setAttrsJson(attrs);
        return span;
    }

    private static ObsSpan llm(String attrs) {
        ObsSpan span = new ObsSpan();
        span.setSpanType(SpanType.LLM);
        span.setName("llm");
        span.setStatus(ObsStatus.OK);
        span.setAttrsJson(attrs);
        return span;
    }
}
