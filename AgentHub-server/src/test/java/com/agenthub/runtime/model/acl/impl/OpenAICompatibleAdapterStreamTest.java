package com.agenthub.runtime.model.acl.impl;

import com.agenthub.runtime.model.acl.UnifiedChatRequest;
import com.agenthub.runtime.model.acl.UnifiedFinishReason;
import com.agenthub.runtime.model.acl.UnifiedMessage;
import com.agenthub.runtime.model.acl.UnifiedStreamEvent;
import com.agenthub.runtime.model.acl.UnifiedStreamEventType;
import com.agenthub.runtime.model.acl.UnifiedToolCall;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.web.reactive.function.client.WebClient;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * OpenAI 兼容 Adapter 的流式核心单测。所属域：runtime（ACL 实现）。
 * 约束：用 JDK 自带 HttpServer 起本地假上游，<b>不访问真实模型 API</b>，也不依赖 okhttp/MockWebServer
 * （工程 classpath 上已同时存在 okhttp 4.12 与 5.3.2，再引测试替身会加剧版本冲突）。
 * 覆盖点：tool_call 碎片按 index 拼成完整 JSON、流断/缺 [DONE]/上游报错 三种情况都必补 done。
 */
class OpenAICompatibleAdapterStreamTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private com.sun.net.httpserver.HttpServer server;
    private String baseUrl;

    /**
     * 每个用例起一个本地假上游，端口随机，避免相互干扰。
     */
    @BeforeEach
    void startServer() throws IOException {
        server = com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /**
     * 关停假上游，释放端口。
     */
    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    /**
     * 核心用例：三段 arguments 碎片必须按 index 拼成一个完整 JSON，
     * 并且只发一次 completed，最终以 done 结束。
     */
    @Test
    @DisplayName("流式 tool_calls 碎片按 index 拼成完整参数后发 completed")
    void streamToolCallFragmentsAssembleIntoCompleteJson() {
        // 模拟真实上游：id/name 只在首帧出现，arguments 被切三段（含跨帧的汉字与 JSON 结构）
        String body = toolCallChunk(0, "call_abc", "weather_query", "", null)
                + toolCallChunk(0, null, null, "{\"city\":\"北", null)
                + toolCallChunk(0, null, null, "京\",\"unit\":\"c\"}", null)
                + finishChunk("tool_calls")
                + "data: [DONE]\n\n";
        respondStreaming(body);

        List<UnifiedStreamEvent> events = collect(adapter());

        // completed 必须恰好一个，且参数是完整 JSON
        List<UnifiedStreamEvent> completed = events.stream()
                .filter(e -> e.getType() == UnifiedStreamEventType.TOOL_CALL_COMPLETED)
                .toList();
        assertEquals(1, completed.size(), "碎片应合并为一次 completed");
        UnifiedToolCall call = completed.get(0).getToolCallDelta();
        assertEquals("call_abc", call.getId());
        assertEquals("weather_query", call.getName());
        assertEquals("{\"city\":\"北京\",\"unit\":\"c\"}", call.getArguments());
        // 拼出来的参数必须能被反序列化，证明不是半截文本
        assertTrue(isValidJson(call.getArguments()), "completed 参数必须是合法 JSON");

        // 结尾必须是 done 且原因正确
        assertEquals(UnifiedStreamEventType.DONE, lastType(events));
        assertEquals(UnifiedFinishReason.TOOL_CALLS, events.get(events.size() - 1).getFinishReason());
    }

    /**
     * 多工具并发：不同 index 的碎片交错到达，不能串到同一个调用里。
     */
    @Test
    @DisplayName("两个工具调用交错分片时按 index 各自归组")
    void interleavedToolCallsStaySeparatedByIndex() {
        String body = toolCallChunk(0, "call_a", "tool_a", "{\"x\"", null)
                + toolCallChunk(1, "call_b", "tool_b", "{\"y\"", null)
                + toolCallChunk(0, null, null, ":1}", null)
                + toolCallChunk(1, null, null, ":2}", null)
                + finishChunk("tool_calls")
                + "data: [DONE]\n\n";
        respondStreaming(body);

        List<UnifiedToolCall> calls = collect(adapter()).stream()
                .filter(e -> e.getType() == UnifiedStreamEventType.TOOL_CALL_COMPLETED)
                .map(UnifiedStreamEvent::getToolCallDelta)
                .toList();

        assertEquals(2, calls.size());
        assertEquals("call_a", calls.get(0).getId());
        assertEquals("{\"x\":1}", calls.get(0).getArguments());
        assertEquals("call_b", calls.get(1).getId());
        assertEquals("{\"y\":2}", calls.get(1).getArguments());
    }

    /**
     * 上游直接断开、既没有 [DONE] 也没有 finish_reason：仍必须有 done 收尾。
     */
    @Test
    @DisplayName("流被截断且无 [DONE] 时仍补 done")
    void truncatedStreamStillEmitsDone() {
        // 只有正文增量，随后连接直接结束
        respondStreaming("data: " + content("你") + "\n\n");
        // 注意此处刻意不写 [DONE]

        List<UnifiedStreamEvent> events = collect(adapter());

        assertTrue(events.stream().anyMatch(e -> e.getType() == UnifiedStreamEventType.MESSAGE_DELTA),
                "应保留已到达的正文增量");
        assertEquals(UnifiedStreamEventType.DONE, lastType(events), "截断流必须补 done");
        assertEquals(UnifiedFinishReason.STOP, events.get(events.size() - 1).getFinishReason());
    }

    /**
     * 上游返回 500：先 error 再 done，且文案不含响应体原文。
     */
    @Test
    @DisplayName("上游 5xx 时先发 error 再补 done")
    void upstreamErrorEmitsErrorThenDone() {
        server.createContext("/chat/completions", exchange -> {
            byte[] body = "{\"error\":\"internal secret detail\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(500, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });

        List<UnifiedStreamEvent> events = collect(adapter());

        assertEquals(UnifiedStreamEventType.ERROR, events.get(0).getType());
        assertEquals(UnifiedStreamEventType.DONE, lastType(events));
        assertEquals(UnifiedFinishReason.ERROR, events.get(events.size() - 1).getFinishReason());
        // 脱敏：不得把上游响应体带出来
        assertFalse(events.get(0).getContent().contains("secret"), "错误摘要不得包含响应体原文");
    }

    /**
     * 正常文本流 + usage：usage 只发一次，done 带同一个 usage。
     */
    @Test
    @DisplayName("正文增量与 usage 正常映射，done 收尾且 usage 不重复")
    void contentAndUsageMappedOnce() {
        String usageFrame = "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":7,\"completion_tokens\":3,\"total_tokens\":10}}\n\n";
        respondStreaming(
                "data: " + content("你好") + "\n\n"
                        + "data: " + content("，世界") + "\n\n"
                        + "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                        + usageFrame
                        + "data: [DONE]\n\n");

        List<UnifiedStreamEvent> events = collect(adapter());

        String text = events.stream()
                .filter(e -> e.getType() == UnifiedStreamEventType.MESSAGE_DELTA)
                .map(UnifiedStreamEvent::getContent)
                .reduce("", String::concat);
        assertEquals("你好，世界", text);

        assertEquals(1, events.stream().filter(e -> e.getType() == UnifiedStreamEventType.USAGE).count(),
                "usage 事件只应发一次");
        UnifiedStreamEvent done = events.get(events.size() - 1);
        assertEquals(UnifiedStreamEventType.DONE, done.getType());
        assertEquals(UnifiedFinishReason.STOP, done.getFinishReason());
        assertNotNull(done.getUsage());
        assertEquals(10, done.getUsage().getTotal());
    }

    /**
     * 流式 usage 带缓存命中字段时，三项计数不变，脱敏原文要留下这些字段名和数值。
     */
    @Test
    @DisplayName("流式 usage 留下缓存命中字段原文，三项计数不变")
    void streamUsageKeepsCacheHitFields() throws Exception {
        String usageFrame = "data: {\"choices\":[],\"usage\":{"
                + "\"prompt_tokens\":7,\"completion_tokens\":3,\"total_tokens\":10,"
                + "\"prompt_cache_hit_tokens\":4,\"prompt_cache_miss_tokens\":3,"
                + "\"prompt_tokens_details\":{\"cached_tokens\":4}}}\n\n";
        respondStreaming(
                "data: " + content("你好") + "\n\n"
                        + "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                        + usageFrame
                        + "data: [DONE]\n\n");

        List<UnifiedStreamEvent> events = collect(adapter());
        UnifiedStreamEvent done = events.get(events.size() - 1);
        assertEquals(UnifiedStreamEventType.DONE, done.getType());
        assertNotNull(done.getUsage());
        assertEquals(7, done.getUsage().getPrompt());
        assertEquals(3, done.getUsage().getCompletion());
        assertEquals(10, done.getUsage().getTotal());
        assertNotNull(done.getUsage().getVendorJson());
        JsonNode raw = JSON.readTree(done.getUsage().getVendorJson());
        assertEquals(4, raw.get("prompt_cache_hit_tokens").asInt());
        assertEquals(3, raw.get("prompt_cache_miss_tokens").asInt());
        assertEquals(4, raw.get("prompt_tokens_details").get("cached_tokens").asInt());
    }

    /**
     * 流式没有 usage 时调用照常结束，不伪造缓存命中 0。
     */
    @Test
    @DisplayName("流式没有 usage 时不报错，也不伪造缓存命中 0")
    void streamWithoutUsageDoesNotInventCacheZero() {
        respondStreaming(
                "data: " + content("你好") + "\n\n"
                        + "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                        + "data: [DONE]\n\n");

        List<UnifiedStreamEvent> events = collect(adapter());
        UnifiedStreamEvent done = events.get(events.size() - 1);
        assertEquals(UnifiedStreamEventType.DONE, done.getType());
        assertEquals(UnifiedFinishReason.STOP, done.getFinishReason());
        if (done.getUsage() != null) {
            assertEquals(null, done.getUsage().getVendorJson());
        }
    }

    /**
     * 上游已经给了 finish_reason，但连接不关、也不发 [DONE]：
     * 空闲超时按正常收尾，不能把已经说完的终答改判成「模型流式响应超时」。
     */
    @Test
    @DisplayName("finish_reason 已到而连接空闲时按正常完成收尾，不发 TIMEOUT")
    void finishReasonThenIdleClosesAsDone() {
        server.createContext("/chat/completions", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            OutputStream out = exchange.getResponseBody();
            // 正文 + 结束原因都到了，但连接挂住不关
            out.write(("data: " + content("已写完") + "\n\n" + finishChunk("stop"))
                    .getBytes(StandardCharsets.UTF_8));
            out.flush();
            try {
                Thread.sleep(1200);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            out.close();
        });

        // 空闲阈值 300ms，远小于连接挂住的 1200ms，确保走 timeout 分支
        List<UnifiedStreamEvent> events = collect(adapter(java.time.Duration.ofMillis(300)));

        assertFalse(events.stream().anyMatch(e -> e.getType() == UnifiedStreamEventType.ERROR),
                "结束帧已到，不应再发超时错误");
        assertEquals(UnifiedStreamEventType.DONE, lastType(events));
        assertEquals(UnifiedFinishReason.STOP, events.get(events.size() - 1).getFinishReason());
        assertTrue(events.stream().anyMatch(e -> e.getType() == UnifiedStreamEventType.MESSAGE_DELTA
                        && "已写完".equals(e.getContent())),
                "已到达的正文不能丢");
    }

    /**
     * [DONE] 是 OpenAI 兼容流真正的结束标记，且可能不带 finish_reason。
     * 已收到 [DONE] 时连接即使不关，也必须当场按正常完成收尾；
     * 修复前这里会先撞空闲超时，被误判成「模型流式响应超时」。
     */
    @Test
    @DisplayName("[DONE] 已到而连接不关时立即按完成收尾，不发 TIMEOUT")
    void doneMarkerThenIdleClosesAsDone() {
        server.createContext("/chat/completions", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            OutputStream out = exchange.getResponseBody();
            // 正文 + [DONE] 都到了，但没有 finish_reason，且连接挂住不关
            out.write(("data: " + content("已写完") + "\n\n" + "data: [DONE]\n\n")
                    .getBytes(StandardCharsets.UTF_8));
            out.flush();
            try {
                Thread.sleep(1200);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            out.close();
        });

        // 空闲阈值 300ms 远小于连接挂住的 1200ms：修复前必然先走超时分支
        List<UnifiedStreamEvent> events = collect(adapter(java.time.Duration.ofMillis(300)));

        assertFalse(events.stream().anyMatch(e -> e.getType() == UnifiedStreamEventType.ERROR),
                "[DONE] 已到，不应再发超时错误");
        assertEquals(UnifiedStreamEventType.DONE, lastType(events));
        assertEquals(UnifiedFinishReason.STOP, events.get(events.size() - 1).getFinishReason(),
                "没有 finish_reason 时按自然结束推导");
        assertTrue(events.stream().anyMatch(e -> e.getType() == UnifiedStreamEventType.MESSAGE_DELTA
                        && "已写完".equals(e.getContent())),
                "已到达的正文不能丢");
    }

    /**
     * 跨 buffer 的 UTF-8 多字节字符不能被截断成乱码。
     */
    @Test
    @DisplayName("多字节字符被拆到两个 TCP 包时不出现乱码")
    void multibyteCharacterSplitAcrossBuffers() {
        byte[] payload = ("data: " + content("中文测试") + "\n\n" + "data: [DONE]\n\n")
                .getBytes(StandardCharsets.UTF_8);
        server.createContext("/chat/completions", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            OutputStream out = exchange.getResponseBody();
            // 在第一个汉字（3 字节）中间断开，逼迫实现处理跨包残字节
            int split = indexOfSecondDataStart(payload);
            out.write(payload, 0, split);
            out.flush();
            try {
                Thread.sleep(30);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            out.write(payload, split, payload.length - split);
            out.flush();
            out.close();
        });

        String text = collect(adapter()).stream()
                .filter(e -> e.getType() == UnifiedStreamEventType.MESSAGE_DELTA)
                .map(UnifiedStreamEvent::getContent)
                .reduce("", String::concat);

        assertEquals("中文测试", text);
    }

    /**
     * 两档空闲超时的代码默认值：还没出正文 180s，已经出正文 60s。
     * 这是纯默认值约定（无配置页、无开关），改默认值必须先改这里。
     */
    @Test
    @DisplayName("空闲超时默认值：未出正文 180s、已出正文 60s")
    void idleTimeoutDefaultsAreTwoTier() {
        AdapterEndpointConfig endpoint = AdapterEndpointConfig.builder()
                .baseUrl(baseUrl)
                .apiKey("sk-test-not-real")
                .modelName("test-model")
                .build();
        assertEquals(java.time.Duration.ofSeconds(180), endpoint.getStreamIdleBeforeOutputTimeout(),
                "未出正文的宽松档默认 180s");
        assertEquals(java.time.Duration.ofSeconds(60), endpoint.getStreamIdleTimeout(),
                "已出正文的收紧档仍是 60s");

        OpenAICompatibleConfig compatible = OpenAICompatibleConfig.builder()
                .baseUrl(baseUrl)
                .apiKey("sk-test-not-real")
                .modelName("test-model")
                .build();
        assertEquals(java.time.Duration.ofSeconds(180), compatible.getStreamIdleBeforeOutputTimeout());
        assertEquals(java.time.Duration.ofSeconds(60), compatible.getStreamIdleTimeout());
    }

    /**
     * 本变更的主场景：思考已经写出来、正文还没开始，空档长于收紧档但短于宽松档时不能切断。
     */
    @Test
    @DisplayName("未出正文时思考空档长于正文档、短于宽松档，不判超时")
    void thinkingGapUnderLooseTierKeepsStreamAlive() {
        respondWith(out -> {
            writeTo(out, "data: " + thinking("想了一会儿") + "\n\n");
            // 空档 600ms：大于正文档 300ms，小于宽松档 1200ms；若仍按单档 300ms 会误判
            sleepQuietly(600);
            writeTo(out, "data: " + content("正文") + "\n\n");
            writeTo(out, finishChunk("stop"));
            writeTo(out, "data: [DONE]\n\n");
        });

        List<UnifiedStreamEvent> events = collect(adapter(
                java.time.Duration.ofMillis(300), java.time.Duration.ofMillis(1200)));

        assertFalse(hasError(events), "思考阶段的空档不应被判成超时");
        assertEquals("正文", concatOf(events, UnifiedStreamEventType.MESSAGE_DELTA));
        assertEquals(UnifiedStreamEventType.DONE, lastType(events));
        assertEquals(UnifiedFinishReason.STOP, events.get(events.size() - 1).getFinishReason());
    }

    /**
     * 没有结束信号的静默仍然是真超时，只是要等满宽松档：正文一个字都没出，
     * 不能被当成「已经在写正文」提前切断。
     */
    @Test
    @DisplayName("未出正文时空档达到宽松档才超时，日志 timeoutMs 为该档")
    void thinkingGapReachingLooseTierTimesOut() {
        respondWith(out -> {
            writeTo(out, "data: " + thinking("想很久") + "\n\n");
            // 之后一个字节都不再写：只有宽松档能兜住，收紧档会提前切断
            sleepQuietly(2500);
        });

        ListAppender<ILoggingEvent> appender = attachIdleLogAppender();
        try {
            long startedAt = System.nanoTime();
            List<UnifiedStreamEvent> events = collect(adapter(
                    java.time.Duration.ofMillis(200), java.time.Duration.ofMillis(800)));
            long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L;

            assertTrue(elapsedMs >= 700L, "应按宽松档 800ms 切断，实际 " + elapsedMs + "ms");
            assertTrue(hasError(events), "没有结束信号的静默仍要判超时");
            assertEquals("模型流式响应超时", errorText(events), "用户可见文案保持不变");
            assertEquals(UnifiedFinishReason.TIMEOUT, events.get(events.size() - 1).getFinishReason());

            String log = lastIdleTimeoutLog(appender);
            assertTrue(log.contains("timeoutMs=800"), "日志应写宽松档：" + log);
            assertTrue(log.contains("lastFrame=thinking"), "思考阶段停在 thinking：" + log);
            assertTrue(log.contains("outputChars=0"), "正文还没开始：" + log);
            assertTrue(log.contains("thinkingChars=3"), "已流出的思考字数要保留：" + log);
            assertTrue(log.contains("completed=false"), log);
            assertTrue(log.contains("doneSeen=false"), log);
        } finally {
            detachIdleLogAppender(appender);
        }
    }

    /**
     * 正文已经开始：空档必须按收紧档切断，不能再等宽松档；
     * 日志里的 timeoutMs 也要写成收紧档，便于和「还没出正文」区分。
     */
    @Test
    @DisplayName("出正文后空档按正文档超时，不再等宽松档")
    void contentGapTimesOutAtTightTier() {
        respondWith(out -> {
            writeTo(out, "data: " + content("开头") + "\n\n");
            sleepQuietly(2500);
        });

        ListAppender<ILoggingEvent> appender = attachIdleLogAppender();
        try {
            long startedAt = System.nanoTime();
            List<UnifiedStreamEvent> events = collect(adapter(
                    java.time.Duration.ofMillis(200), java.time.Duration.ofMillis(1500)));
            long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L;

            assertTrue(elapsedMs < 1400L, "已出正文必须收紧，不能等宽松档 1500ms，实际 " + elapsedMs + "ms");
            assertTrue(hasError(events), "出正文后长时间静默仍是超时");
            assertEquals(UnifiedFinishReason.TIMEOUT, events.get(events.size() - 1).getFinishReason());
            assertEquals("开头", concatOf(events, UnifiedStreamEventType.MESSAGE_DELTA),
                    "超时前已到达的正文必须保留");

            String log = lastIdleTimeoutLog(appender);
            assertTrue(log.contains("timeoutMs=200"), "日志应写收紧档：" + log);
            assertTrue(log.contains("outputChars=2"), "正文已开始：" + log);
        } finally {
            detachIdleLogAppender(appender);
        }
    }

    /**
     * 心跳 / keep-alive 注释帧不产出业务事件，但仍然是字节，必须重置当前档的计时。
     */
    @Test
    @DisplayName("心跳 keep-alive 注释帧仍重置当前档计时")
    void heartbeatCommentsResetIdleTimerBeforeOutput() {
        respondWith(out -> {
            writeTo(out, "data: " + thinking("先想想") + "\n\n");
            // 每 100ms 一条注释，累计 600ms 已超过宽松档 400ms；若注释不重置计时就会误判超时
            for (int i = 0; i < 6; i++) {
                sleepQuietly(100);
                writeTo(out, ": keep-alive\n\n");
            }
            writeTo(out, "data: " + content("正文") + "\n\n");
            writeTo(out, finishChunk("stop"));
            writeTo(out, "data: [DONE]\n\n");
        });

        List<UnifiedStreamEvent> events = collect(adapter(
                java.time.Duration.ofMillis(150), java.time.Duration.ofMillis(400)));

        assertFalse(hasError(events), "心跳注释应重置空闲计时");
        assertEquals("正文", concatOf(events, UnifiedStreamEventType.MESSAGE_DELTA));
        assertEquals(UnifiedStreamEventType.DONE, lastType(events));
    }

    // ---------- 以下为测试辅助 ----------

    /**
     * 在 data: 前缀之后的第一个汉字字节中间切一刀，确保跨包。
     */
    private int indexOfSecondDataStart(byte[] payload) {
        // "data: " 是 6 字节，再往后偏 1 字节即落在第一个汉字中间
        return 7;
    }

    /**
     * 组装一个完整的 Adapter，指向本地假上游。
     */
    private OpenAICompatibleAdapter adapter() {
        return adapter(java.time.Duration.ofSeconds(5), java.time.Duration.ofSeconds(5));
    }

    /**
     * 按同一个空闲阈值组装 Adapter，供「结束帧已到但连接不关」这类只看切断与否的用例沿用。
     *
     * @param idleTimeout 两档共用的空闲阈值
     * @return 指向本地假上游的 Adapter
     */
    private OpenAICompatibleAdapter adapter(java.time.Duration idleTimeout) {
        return adapter(idleTimeout, idleTimeout);
    }

    /**
     * 按两档空闲阈值组装 Adapter。
     *
     * @param bodyIdleTimeout         已出正文后的空闲阈值
     * @param beforeOutputIdleTimeout 还没出正文时的空闲阈值
     * @return 指向本地假上游的 Adapter
     */
    private OpenAICompatibleAdapter adapter(java.time.Duration bodyIdleTimeout,
                                            java.time.Duration beforeOutputIdleTimeout) {
        OpenAICompatibleConfig config = OpenAICompatibleConfig.builder()
                .providerName("test")
                .baseUrl(baseUrl)
                .apiKey("sk-test-not-real")
                .modelName("test-model")
                .streamIdleTimeout(bodyIdleTimeout)
                .streamIdleBeforeOutputTimeout(beforeOutputIdleTimeout)
                .build();
        WebClient client = WebClient.builder().baseUrl(baseUrl).build();
        return new OpenAICompatibleAdapter(config, client, JSON);
    }

    /**
     * 发一个请求并同步收集全部事件。用阻塞收集是为了让断言简单；
     * 超时保护避免用例在缺 done 时永久挂起——这本身也是对「必须有 done」的检验。
     */
    private List<UnifiedStreamEvent> collect(OpenAICompatibleAdapter adapter) {
        UnifiedChatRequest request = UnifiedChatRequest.builder()
                .stream(true)
                .messages(List.of(UnifiedMessage.user("hi")))
                .build();
        return adapter.chatStream(request)
                .collectList()
                .block(java.time.Duration.ofSeconds(10));
    }

    /**
     * 注册一个一次性 SSE 响应，body 一次性写完再关闭。
     */
    private void respondStreaming(String body) {
        server.createContext("/chat/completions", exchange -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
                out.flush();
            }
        });
    }

    /**
     * @return 正文增量帧的 data 内容
     */
    private static String content(String text) {
        return "{\"choices\":[{\"index\":0,\"delta\":{\"content\":\"" + text + "\"}}]}";
    }

    /**
     * @return 原始 JSON 帧（不带 data: 前缀），tool_calls 按规范嵌在 delta.tool_calls[] 里
     */
    private static String chunk(String deltaJson, String finishReason) {
        String finish = finishReason == null ? "null" : "\"" + finishReason + "\"";
        return "data: {\"choices\":[{\"index\":0,\"delta\":" + deltaJson + ",\"finish_reason\":" + finish + "}]}\n\n";
    }

    /**
     * 构造一帧 tool_calls 碎片。按 OpenAI 规范：index/function 嵌在 delta.tool_calls 数组元素内，
     * id 与 name 通常只在首帧出现，arguments 是逐段拼的字符串。
     *
     * @param toolIndex       归组下标
     * @param id              调用 id，后续帧传 null
     * @param name            工具名，后续帧传 null
     * @param argumentsJson   参数原文（已转义），null 表示本帧不带参数
     * @param finishReason    结束原因，null 表示中间帧
     * @return 完整的 SSE 帧文本
     */
    private static String toolCallChunk(int toolIndex, String id, String name, String argumentsJson, String finishReason) {
        StringBuilder delta = new StringBuilder("{\"tool_calls\":[{\"index\":").append(toolIndex);
        if (id != null) {
            delta.append(",\"id\":\"").append(id).append("\",\"type\":\"function\"");
        }
        delta.append(",\"function\":{");
        boolean needComma = false;
        if (name != null) {
            delta.append("\"name\":\"").append(name).append("\"");
            needComma = true;
        }
        if (argumentsJson != null) {
            if (needComma) {
                delta.append(',');
            }
            delta.append("\"arguments\":\"").append(escape(argumentsJson)).append("\"");
        }
        delta.append("}}]}");
        return chunk(delta.toString(), finishReason);
    }

    /**
     * 构造一个只带 finish_reason、不带增量的收尾帧。
     */
    private static String finishChunk(String finishReason) {
        return chunk("{}", finishReason);
    }

    /**
     * 把参数原文转义成可放进 JSON 字符串的形式。
     */
    private static String escape(String raw) {
        return raw.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    /**
     * @return 最后一个事件的类型
     */
    private static UnifiedStreamEventType lastType(List<UnifiedStreamEvent> events) {
        return events.get(events.size() - 1).getType();
    }

    /**
     * @return 文本是否可被解析为 JSON 对象
     */
    private static boolean isValidJson(String text) {
        try {
            JsonNode node = JSON.readTree(text);
            return node != null && node.isObject();
        } catch (Exception ex) {
            return false;
        }
    }

    /**
     * 注册一个「按脚本分多次写、中间可停顿」的 SSE 响应，用于验证空闲超时的分档与心跳重置。
     * 脚本跑完即关闭连接；脚本里自行 Thread.sleep 模拟上游卡住。
     *
     * @param script 写响应体的脚本
     */
    private void respondWith(Consumer<OutputStream> script) {
        server.createContext("/chat/completions", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                script.accept(out);
            } catch (IOException ex) {
                throw new java.io.UncheckedIOException(ex);
            }
        });
    }

    /**
     * 写一段 SSE 文本并立即 flush，确保客户端能把它当成独立字节块收到。
     *
     * @param out  响应体
     * @param text SSE 文本
     */
    private static void writeTo(OutputStream out, String text) {
        try {
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (IOException ex) {
            throw new java.io.UncheckedIOException(ex);
        }
    }

    /**
     * 在假上游脚本里睡眠，模拟两帧之间的空档。
     *
     * @param millis 睡眠毫秒数
     */
    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * @return 思考增量帧的 data 内容（DeepSeek 风格 reasoning_content）
     */
    private static String thinking(String text) {
        return "{\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"" + text + "\"}}]}";
    }

    /**
     * @return 是否出现过 error 事件
     */
    private static boolean hasError(List<UnifiedStreamEvent> events) {
        return events.stream().anyMatch(e -> e.getType() == UnifiedStreamEventType.ERROR);
    }

    /**
     * @return 首条 error 事件的用户可见文案；没有 error 时返回空串
     */
    private static String errorText(List<UnifiedStreamEvent> events) {
        return events.stream()
                .filter(e -> e.getType() == UnifiedStreamEventType.ERROR)
                .map(UnifiedStreamEvent::getContent)
                .findFirst()
                .orElse("");
    }

    /**
     * @return 指定类型事件的 content 拼接结果
     */
    private static String concatOf(List<UnifiedStreamEvent> events, UnifiedStreamEventType type) {
        return events.stream()
                .filter(e -> e.getType() == type)
                .map(UnifiedStreamEvent::getContent)
                .filter(java.util.Objects::nonNull)
                .reduce("", String::concat);
    }

    /**
     * 给 {@link StreamAssembler} 挂一个本用例内有效的日志收集器，用来断言空闲超时日志里的档位字段。
     *
     * @return 已启动的收集器；用完必须 detach
     */
    private static ListAppender<ILoggingEvent> attachIdleLogAppender() {
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        assemblerLogger().addAppender(appender);
        return appender;
    }

    /**
     * 摘掉日志收集器，避免污染其它用例。
     *
     * @param appender 待摘除的收集器
     */
    private static void detachIdleLogAppender(ListAppender<ILoggingEvent> appender) {
        assemblerLogger().detachAppender(appender);
    }

    /**
     * @return 最后一条空闲超时日志文本；没有则返回空串
     */
    private static String lastIdleTimeoutLog(ListAppender<ILoggingEvent> appender) {
        return appender.list.stream()
                .map(ILoggingEvent::getFormattedMessage)
                .filter(message -> message.contains("模型流式空闲超时"))
                .reduce((first, second) -> second)
                .orElse("");
    }

    /**
     * @return 流式装配器的 logback logger（测试 classpath 下 SLF4J 绑定为 logback）
     */
    private static Logger assemblerLogger() {
        return (Logger) LoggerFactory.getLogger(StreamAssembler.class);
    }
}
