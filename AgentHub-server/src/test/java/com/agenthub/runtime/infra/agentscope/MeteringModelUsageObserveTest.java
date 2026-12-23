package com.agenthub.runtime.infra.agentscope;

import com.agenthub.obs.domain.ObsTraceHolder;
import com.agenthub.obs.domain.ObsTraceScope;
import com.agenthub.obs.domain.TraceRecorder;
import com.agenthub.obs.domain.model.ObsStatus;
import com.agenthub.obs.domain.model.SpanClose;
import com.agenthub.obs.domain.model.SpanDraft;
import com.agenthub.obs.domain.model.TraceStart;
import com.agenthub.obs.domain.service.ObsAttrs;
import com.agenthub.runtime.domain.model.MeterScope;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.message.Msg;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 模型调用追踪留下脱敏 usage。所属域：runtime 的 infra。
 * 验收：有缓存字段时原文以对象进 LLM 步骤；缺失时 usage 键不存在或为 null，
 * 不写成「未知」、空串、空对象或 0；三项 token 不变。
 */
class MeteringModelUsageObserveTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @AfterEach
    void clearTrace() {
        ObsTraceHolder.clear();
    }

    @Test
    void cacheHitUsageIsWrittenToLlmSpan() throws Exception {
        CapturingRecorder recorder = bindTrace("t-usage-hit");
        String vendor = """
                {"prompt_tokens":11,"completion_tokens":5,"total_tokens":16,
                 "prompt_cache_hit_tokens":8,"prompt_cache_miss_tokens":3,
                 "prompt_tokens_details":{"cached_tokens":8}}
                """;
        MeteringModel model = new MeteringModel(scripted(usageFrame(11, 5, vendor)),
                rows -> { }, MeterScope.console(1L, 2L, 3L, 4L));

        model.stream(List.of(), null, null).blockLast();

        SpanClose closed = recorder.last();
        assertNotNull(closed);
        assertEquals(11, closed.getTokenPrompt());
        assertEquals(5, closed.getTokenCompletion());
        assertEquals(16, closed.getTokenTotal());
        JsonNode usage = usageObject(closed.getAttrsJson());
        assertEquals(8, usage.get("prompt_cache_hit_tokens").asInt());
        assertEquals(3, usage.get("prompt_cache_miss_tokens").asInt());
        assertEquals(8, usage.get("prompt_tokens_details").get("cached_tokens").asInt());
    }

    @Test
    void missingUsageLeavesKeyEmptyWithoutInventingUnknown() throws Exception {
        CapturingRecorder recorder = bindTrace("t-usage-miss");
        MeteringModel model = new MeteringModel(scripted(ChatResponse.builder().build()),
                rows -> { }, MeterScope.console(1L, 2L, 3L, 4L));

        model.stream(List.of(), null, null).blockLast();

        SpanClose closed = recorder.last();
        assertNotNull(closed);
        assertUsageAbsentOrNull(closed.getAttrsJson());
        assertFalse(closed.getAttrsJson() != null && closed.getAttrsJson().contains("未知"));
        assertFalse(closed.getAttrsJson() != null && closed.getAttrsJson().contains("\"usage\":\"\""));
        assertFalse(closed.getAttrsJson() != null && closed.getAttrsJson().contains("prompt_cache_hit_tokens"));
        assertFalse(closed.getAttrsJson() != null && closed.getAttrsJson().contains("\"cached_tokens\":0"));
        // 没有 usage 时三项仍按既有口径记 0，这是计费缺省，不是缓存命中
        assertEquals(0, closed.getTokenPrompt());
        assertEquals(0, closed.getTokenCompletion());
    }

    /**
     * 灵积原生客户端只给引擎整型计数、给不出原始 usage 对象：按缺失同一条处理。
     */
    @Test
    void nativeClientWithoutVendorJsonLeavesUsageEmpty() throws Exception {
        CapturingRecorder recorder = bindTrace("t-usage-native");
        ChatResponse frame = ChatResponse.builder()
                .usage(ChatUsage.builder().inputTokens(11).outputTokens(5).build())
                .build();
        MeteringModel model = new MeteringModel(scripted(frame),
                rows -> { }, MeterScope.console(1L, 2L, 3L, 4L));

        model.stream(List.of(), null, null).blockLast();

        SpanClose closed = recorder.last();
        assertNotNull(closed);
        assertEquals(11, closed.getTokenPrompt());
        assertEquals(5, closed.getTokenCompletion());
        assertEquals(16, closed.getTokenTotal());
        assertUsageAbsentOrNull(closed.getAttrsJson());
        assertFalse(closed.getAttrsJson() != null && closed.getAttrsJson().contains("未知"));
    }

    /**
     * 拿不到可解析的 usage 原文时同样留空，调用不报错。
     */
    @Test
    void unreadableVendorJsonLeavesUsageEmpty() throws Exception {
        CapturingRecorder recorder = bindTrace("t-usage-bad");
        MeteringModel model = new MeteringModel(scripted(usageFrame(11, 5, "not-json")),
                rows -> { }, MeterScope.console(1L, 2L, 3L, 4L));

        model.stream(List.of(), null, null).blockLast();

        SpanClose closed = recorder.last();
        assertNotNull(closed);
        assertEquals(11, closed.getTokenPrompt());
        assertEquals(5, closed.getTokenCompletion());
        assertUsageAbsentOrNull(closed.getAttrsJson());
        assertFalse(closed.getAttrsJson() != null && closed.getAttrsJson().contains("未知"));
    }

    @Test
    void usageWithoutCacheFieldsKeepsOriginalAndDoesNotWriteHitZero() throws Exception {
        CapturingRecorder recorder = bindTrace("t-usage-nocache");
        String vendor = "{\"prompt_tokens\":11,\"completion_tokens\":5,\"total_tokens\":16}";
        MeteringModel model = new MeteringModel(scripted(usageFrame(11, 5, vendor)),
                rows -> { }, MeterScope.console(1L, 2L, 3L, 4L));

        model.stream(List.of(), null, null).blockLast();

        SpanClose closed = recorder.last();
        assertEquals(11, closed.getTokenPrompt());
        assertEquals(5, closed.getTokenCompletion());
        assertEquals(16, closed.getTokenTotal());
        JsonNode usage = usageObject(closed.getAttrsJson());
        assertEquals(11, usage.get("prompt_tokens").asInt());
        assertNull(usage.get("prompt_cache_hit_tokens"));
        assertFalse(closed.getAttrsJson().contains("\"prompt_cache_hit_tokens\":0"));
        assertFalse(closed.getAttrsJson().contains("未知"));
    }

    /**
     * 有原文时 attrs.usage 必须是对象，不能退化成字符串。
     *
     * @param attrsJson 步骤 attrs
     * @return usage 对象节点
     */
    private static JsonNode usageObject(String attrsJson) throws Exception {
        assertNotNull(attrsJson);
        JsonNode root = JSON.readTree(attrsJson);
        JsonNode usage = root.get("usage");
        assertNotNull(usage, "有原文时应写入 usage");
        assertTrue(usage.isObject(), "attrs.usage 应为对象，实际 " + usage);
        return usage;
    }

    /**
     * 缺失或拿不到原文：键不存在或为 null；禁止字符串、「未知」、空串、0、空对象。
     *
     * @param attrsJson 步骤 attrs，可空
     */
    private static void assertUsageAbsentOrNull(String attrsJson) throws Exception {
        if (attrsJson == null || attrsJson.isBlank()) {
            return;
        }
        JsonNode root = JSON.readTree(attrsJson);
        JsonNode usage = root.get("usage");
        if (usage == null || usage.isNull()) {
            return;
        }
        assertFalse(usage.isTextual(), "缺失时 usage 不能是字符串，实际 " + usage);
        assertFalse(usage.isNumber(), "缺失时 usage 不能是数字，实际 " + usage);
        assertFalse(usage.isObject() && usage.isEmpty(), "缺失时 usage 不能是空对象");
        throw new AssertionError("缺失时 usage 应不存在或为 null，实际 " + usage);
    }

    private static CapturingRecorder bindTrace(String traceId) {
        CapturingRecorder recorder = new CapturingRecorder();
        ObsTraceHolder.bind(new ObsTraceScope(traceId, recorder));
        return recorder;
    }

    private static ChatResponse usageFrame(int prompt, int completion, String vendorJson) {
        return ChatResponse.builder()
                .usage(ChatUsage.builder().inputTokens(prompt).outputTokens(completion).build())
                .metadata(Map.of(LlmUsageObserve.METADATA_KEY, vendorJson))
                .build();
    }

    private static Model scripted(ChatResponse frame) {
        return new Model() {
            @Override
            public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                return Flux.just(frame);
            }

            @Override
            public String getModelName() {
                return "fake";
            }
        };
    }

    /** 只记录 close 的内存实现。 */
    private static final class CapturingRecorder implements TraceRecorder {
        private final AtomicLong ids = new AtomicLong(1);
        private final List<SpanClose> closes = new ArrayList<>();

        @Override
        public Optional<ObsTraceScope> beginConsole(TraceStart start) {
            return Optional.empty();
        }

        @Override
        public Long openSpan(ObsTraceScope scope, SpanDraft draft) {
            return ids.getAndIncrement();
        }

        @Override
        public void closeSpan(ObsTraceScope scope, Long spanId, SpanClose close) {
            closes.add(close);
        }

        @Override
        public void finish(ObsTraceScope scope, ObsStatus status, String errorSummary) {
            // 本测不验 trace 收尾
        }

        @Override
        public void cancelSession(long sessionId, String reason) {
            // no-op
        }

        SpanClose last() {
            return closes.isEmpty() ? null : closes.get(closes.size() - 1);
        }
    }
}
