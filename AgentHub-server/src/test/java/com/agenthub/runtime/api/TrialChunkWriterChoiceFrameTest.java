package com.agenthub.runtime.api;

import com.agenthub.runtime.domain.model.AgentChoice;
import com.agenthub.runtime.domain.service.WorkbenchChoiceJson;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 选项卡直播帧的出站形态。所属域：runtime（出站层）。
 *
 * <p>为什么要有这组用例：用户点不到直播里刚产生的选项卡、只能等收尾回放才看到，
 * 根因是出站把落库用的紧凑 JSON 字符串直接交给了写入器，写入器再编码一次，
 * 前端 {@code dispatchFrame} 只认对象形态的 {@code choice}，整帧被丢掉。
 * 这里钉住两件事：出站一次解析必须是对象；落库仍是同一份 JSON 字符串，协议内容不变。
 *
 * <p>约束：假响应 + 内存写出，不起服务、不连库、不打真实模型。
 */
class TrialChunkWriterChoiceFrameTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** 一份带等待态的合法选项，字段与工具 / 整理结果同形 */
    private static final String CHOICE_JSON = "{\"question\":\"希望用哪种语言实现？\","
            + "\"options\":[{\"id\":\"vue3\",\"label\":\"Vue3 + Vite\"},{\"id\":\"html\",\"label\":\"单页 HTML\"}],"
            + "\"waiting\":true}";

    /**
     * 用一个最小 HttpServletResponse 代理承接出站写出：只实现 SSE 真正会调的两个方法。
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
     * choice 帧一次解析必须是对象：前端据此渲染可点选项卡，不再二次解析字符串。
     */
    @Test
    @DisplayName("choice 帧一次解析是对象，带 eventId 与等待态")
    void choiceFrameParsesOnceAsObject() throws Exception {
        StringWriter out = new StringWriter();
        PrintWriter writer = new PrintWriter(out);
        TrialChunkWriter chunkWriter = new TrialChunkWriter(fakeResponse(writer), JSON);

        AgentChoice choice = WorkbenchChoiceJson.parseJson(CHOICE_JSON).orElseThrow();
        chunkWriter.choice(choice, 42L);
        writer.flush();

        String data = dataOf(out.toString(), "choice");
        assertFalse(data.isEmpty(), "必须写出 choice 帧");
        JsonNode node = JSON.readTree(data);
        assertTrue(node.isObject(), "一次解析必须是对象，不能是被再包过的字符串");
        assertEquals("希望用哪种语言实现？", node.path("question").asText());
        assertEquals(2, node.path("options").size());
        assertEquals("vue3", node.path("options").get(0).path("id").asText());
        assertEquals("单页 HTML", node.path("options").get(1).path("label").asText());
        assertEquals(42L, node.path("eventId").asLong());
        assertTrue(node.path("waiting").asBoolean(false), "停等卡必须带 waiting，前端才把下一句当回复");
    }

    /**
     * 落库仍是同一份字符串：字段集合与出站对象一致，不因出站改对象而漂移。
     */
    @Test
    @DisplayName("落库仍用紧凑 JSON 字符串，字段与出站帧一致")
    void persistedJsonStaysStringAndMatchesFrame() throws Exception {
        StringWriter out = new StringWriter();
        PrintWriter writer = new PrintWriter(out);
        TrialChunkWriter chunkWriter = new TrialChunkWriter(fakeResponse(writer), JSON);

        AgentChoice choice = WorkbenchChoiceJson.parseJson(CHOICE_JSON).orElseThrow();
        chunkWriter.choice(choice, 7L);
        writer.flush();

        String stored = WorkbenchChoiceJson.write(choice, 7L);
        assertTrue(stored.startsWith("{") && stored.endsWith("}"), "落库正文必须是一份紧凑 JSON");
        JsonNode persisted = JSON.readTree(stored);
        assertTrue(persisted.isObject(), "落库正文一次解析仍是对象，回放靠这一次");
        assertEquals(JSON.readTree(dataOf(out.toString(), "choice")), persisted,
                "出站对象与落库字符串是同一份字段集合");

        // 字符串再交出站会被再编码一次：这正是本刀修掉的错误形态
        JsonNode doubleEncoded = JSON.readTree(JSON.writeValueAsString(stored));
        assertTrue(doubleEncoded.isTextual(), "字符串再编码一次后，一次解析只能得到字符串");
    }

    /**
     * 不可用且没有回复的选项不出帧：与落库一致，不凭空造一张空卡。
     */
    @Test
    @DisplayName("不可用且没有回复的选项不写 choice 帧")
    void unusableChoiceEmitsNothing() {
        StringWriter out = new StringWriter();
        PrintWriter writer = new PrintWriter(out);
        TrialChunkWriter chunkWriter = new TrialChunkWriter(fakeResponse(writer), JSON);

        AgentChoice empty = new AgentChoice("问一句", java.util.List.of());
        chunkWriter.choice(empty, null);
        writer.flush();

        assertEquals("", dataOf(out.toString(), "choice"), "没有可点选项也没有回复时不写 choice 帧");
    }

    /**
     * 抽出指定事件名的 data 文本。
     *
     * @param sse 假响应里的全文
     * @param event 事件名
     * @return data 文本；没有该事件时为空串
     */
    private static String dataOf(String sse, String event) {
        for (String block : sse.split("\n\n")) {
            String name = "";
            StringBuilder data = new StringBuilder();
            for (String line : block.split("\n")) {
                if (line.startsWith("event: ")) {
                    name = line.substring("event: ".length()).trim();
                } else if (line.startsWith("data: ")) {
                    if (data.length() > 0) {
                        data.append('\n');
                    }
                    data.append(line.substring("data: ".length()));
                }
            }
            if (event.equals(name)) {
                return data.toString();
            }
        }
        return "";
    }
}
