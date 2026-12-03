package com.agenthub.runtime.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 工具出站帧的容器标记单测。所属域：runtime（出站层）。
 *
 * <p>只验证 SSE 契约，不起服务、不连库、不调模型：
 * <ol>
 *   <li>结果正文带内部标记时，帧里出现 {@code sandbox=container}，正文不再露机械字符；</li>
 *   <li>目录隔离 / 旧数据没有标记时，帧里没有 sandbox 字段，正文原样；</li>
 *   <li>旧服务端没有该字段时前端不显示，这里保证后端也不会凭会话模式补。</li>
 * </ol>
 */
class TrialChunkWriterSandboxTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void containerResultEmitsSandboxFieldAndStripsMarker() throws Exception {
        String sse = writeTool("[SANDBOX_CONTAINER]文件已成功写入。", true);

        List<JsonNode> frames = toolFrames(sse);
        assertEquals(1, frames.size());
        JsonNode data = frames.get(0);
        assertEquals("container", data.path("sandbox").asText());
        assertEquals("文件已成功写入。", data.path("result").asText());
        assertFalse(data.path("result").asText().contains("SANDBOX_CONTAINER"));
    }

    @Test
    void directoryResultOmitsSandboxField() throws Exception {
        String sse = writeTool("文件已成功写入。", true);

        JsonNode data = toolFrames(sse).get(0);
        assertFalse(data.has("sandbox"), "目录隔离不得带 sandbox 字段");
        assertEquals("文件已成功写入。", data.path("result").asText());
    }

    @Test
    void failureWithoutMarkerStillOmitsSandboxField() throws Exception {
        String sse = writeTool("写入失败：工作区暂不可用。", false);

        JsonNode data = toolFrames(sse).get(0);
        assertFalse(data.has("sandbox"), "失败且未走容器时不得补字段");
        assertTrue(data.path("line").asText().endsWith("· 失败"));
    }

    /**
     * 用一个最小假响应写出单条工具帧。
     *
     * @param result  工具结果正文
     * @param success 是否成功
     * @return SSE 全文
     */
    private static String writeTool(String result, boolean success) {
        StringWriter out = new StringWriter();
        PrintWriter writer = new PrintWriter(out);
        TrialChunkWriter chunkWriter = new TrialChunkWriter(fakeResponse(writer), JSON);
        chunkWriter.tool("workspaceWriteFile", "{\"fileName\":\"a.md\"}", result, success);
        writer.flush();
        return out.toString();
    }

    /**
     * 只实现 SSE 真正会调的两个方法，避免引整套 Servlet 容器。
     *
     * @param writer 承接正文的 PrintWriter
     * @return 假响应
     */
    private static HttpServletResponse fakeResponse(PrintWriter writer) {
        return (HttpServletResponse) Proxy.newProxyInstance(
                HttpServletResponse.class.getClassLoader(),
                new Class<?>[]{HttpServletResponse.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getWriter" -> writer;
                    case "isCommitted" -> false;
                    case "toString" -> "fake-sse-response";
                    default -> null;
                });
    }

    /**
     * 抽出 tool 帧的 data，并按写出顺序做一次解析。
     *
     * @param sse 假响应里的全文
     * @return 每帧解析结果
     */
    private static List<JsonNode> toolFrames(String sse) throws Exception {
        List<JsonNode> frames = new ArrayList<>();
        for (String block : sse.split("\n\n")) {
            String event = "";
            String data = "";
            for (String line : block.split("\n")) {
                if (line.startsWith("event: ")) {
                    event = line.substring("event: ".length()).trim();
                } else if (line.startsWith("data: ")) {
                    data = line.substring("data: ".length());
                }
            }
            if ("tool".equals(event) && !data.isEmpty()) {
                frames.add(JSON.readTree(data));
            }
        }
        return frames;
    }
}
