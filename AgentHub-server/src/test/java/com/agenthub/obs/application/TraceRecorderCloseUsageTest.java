package com.agenthub.obs.application;

import com.agenthub.obs.domain.ObsTraceScope;
import com.agenthub.obs.domain.model.ObsStatus;
import com.agenthub.obs.domain.model.SpanClose;
import com.agenthub.obs.domain.repository.ObsSpanRepository;
import com.agenthub.obs.domain.repository.ObsTraceRepository;
import com.agenthub.obs.domain.service.ObsAttrs;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * 步骤收尾重建 attrs_json 时保留已经写下的脱敏 usage。所属域：obs。
 *
 * <p>成功 LLM 步骤都会带 brief。收尾若只重建 brief / cause，已经合入的 usage 对象会被丢掉。
 * 本测锁住：有对象就留下，brief 和 cause 也还在；本来没有 usage 时不写该键，也不补「未知」。
 */
class TraceRecorderCloseUsageTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * 已带脱敏 usage 对象和 brief 的 LLM 步：收尾后 usage 仍是对象，brief 也还在。
     * 输入、输出、总 token 和结束原因保持原值。
     */
    @Test
    void closeKeepsSanitizedUsageObjectWhenBriefPresent() throws Exception {
        ObsSpanRepository spans = mock(ObsSpanRepository.class);
        TraceRecorderAppService recorder = new TraceRecorderAppService(mock(ObsTraceRepository.class), spans);
        ObsTraceScope scope = new ObsTraceScope("t-close-usage", recorder);

        String attrs = ObsAttrs.withBrief(null, "模型已给出答复");
        attrs = ObsAttrs.withJson(attrs, "usage",
                "{\"prompt_tokens\":11,\"completion_tokens\":5,\"total_tokens\":16,"
                        + "\"prompt_cache_hit_tokens\":8,\"prompt_cache_miss_tokens\":3}");
        SpanClose close = llmClose(ObsStatus.OK, attrs, 11, 5, 16, "stop");

        recorder.closeSpan(scope, 7L, close);

        SpanClose persisted = capturedClose(spans, "t-close-usage", 7L);
        JsonNode root = JSON.readTree(persisted.getAttrsJson());
        assertEquals("模型已给出答复", root.get("brief").asText());
        JsonNode usage = root.get("usage");
        assertNotNull(usage, "收尾后应留下已经写下的 usage");
        assertTrue(usage.isObject(), "attrs.usage 应为对象，实际 " + usage);
        assertEquals(8, usage.get("prompt_cache_hit_tokens").asInt());
        assertEquals(3, usage.get("prompt_cache_miss_tokens").asInt());
        assertEquals(11, persisted.getTokenPrompt());
        assertEquals(5, persisted.getTokenCompletion());
        assertEquals(16, persisted.getTokenTotal());
        assertEquals("stop", persisted.getFinishReason());
    }

    /**
     * 失败步同时带 brief、cause 和 usage：三者都要留下。
     */
    @Test
    void closeKeepsUsageTogetherWithBriefAndCause() throws Exception {
        ObsSpanRepository spans = mock(ObsSpanRepository.class);
        TraceRecorderAppService recorder = new TraceRecorderAppService(mock(ObsTraceRepository.class), spans);
        ObsTraceScope scope = new ObsTraceScope("t-close-usage-cause", recorder);

        String attrs = ObsAttrs.withBrief(null, "模型调用失败");
        attrs = ObsAttrs.withCause(attrs, "TimeoutException: 60s");
        attrs = ObsAttrs.withJson(attrs, "usage", "{\"prompt_tokens\":4,\"completion_tokens\":0}");
        SpanClose close = llmClose(ObsStatus.ERROR, attrs, 4, 0, 4, "error");

        recorder.closeSpan(scope, 8L, close);

        SpanClose persisted = capturedClose(spans, "t-close-usage-cause", 8L);
        JsonNode root = JSON.readTree(persisted.getAttrsJson());
        assertEquals("模型调用失败", root.get("brief").asText());
        assertEquals("TimeoutException: 60s", root.get("cause").asText());
        JsonNode usage = root.get("usage");
        assertNotNull(usage);
        assertTrue(usage.isObject());
        assertEquals(4, usage.get("prompt_tokens").asInt());
    }

    /**
     * 带 brief、本来没有 usage：收尾后不出现 usage 键，也不出现「未知」。
     */
    @Test
    void closeWithoutUsageDoesNotInventUnknown() throws Exception {
        ObsSpanRepository spans = mock(ObsSpanRepository.class);
        TraceRecorderAppService recorder = new TraceRecorderAppService(mock(ObsTraceRepository.class), spans);
        ObsTraceScope scope = new ObsTraceScope("t-close-no-usage", recorder);

        String attrs = ObsAttrs.withBrief(null, "模型已给出答复");
        SpanClose close = llmClose(ObsStatus.OK, attrs, 11, 5, 16, "stop");

        recorder.closeSpan(scope, 9L, close);

        SpanClose persisted = capturedClose(spans, "t-close-no-usage", 9L);
        assertNotNull(persisted.getAttrsJson());
        JsonNode root = JSON.readTree(persisted.getAttrsJson());
        assertEquals("模型已给出答复", root.get("brief").asText());
        assertNull(root.get("usage"), "本来没有 usage 时不应补键");
        assertFalse(persisted.getAttrsJson().contains("未知"));
        assertFalse(persisted.getAttrsJson().contains("\"usage\""));
        assertEquals(11, persisted.getTokenPrompt());
        assertEquals(5, persisted.getTokenCompletion());
        assertEquals(16, persisted.getTokenTotal());
        assertEquals("stop", persisted.getFinishReason());
    }

    /**
     * 组装一条 LLM 收尾载荷。
     *
     * @param status     终态
     * @param attrsJson  收尾前 attrs
     * @param prompt     输入 token
     * @param completion 输出 token
     * @param total      合计 token
     * @param reason     结束原因
     * @return 关闭载荷
     */
    private static SpanClose llmClose(ObsStatus status, String attrsJson,
                                      int prompt, int completion, int total, String reason) {
        SpanClose close = new SpanClose();
        close.setStatus(status);
        close.setAttrsJson(attrsJson);
        close.setTokenPrompt(prompt);
        close.setTokenCompletion(completion);
        close.setTokenTotal(total);
        close.setFinishReason(reason);
        close.setOutputText("ok");
        return close;
    }

    /**
     * 取出真正交给仓储落库的收尾载荷。
     *
     * @param spans   步骤仓储 mock
     * @param traceId 业务 traceId
     * @param spanId  步骤 id
     * @return 打码并重建 attrs 之后的关闭载荷
     */
    private static SpanClose capturedClose(ObsSpanRepository spans, String traceId, Long spanId) {
        ArgumentCaptor<SpanClose> captor = ArgumentCaptor.forClass(SpanClose.class);
        // 本测没有先 open，latency 可能为 null；any() 配不上 null
        verify(spans).closeIfRunning(eq(traceId), eq(spanId), captor.capture(),
                any(LocalDateTime.class), nullable(Integer.class));
        return captor.getValue();
    }
}
