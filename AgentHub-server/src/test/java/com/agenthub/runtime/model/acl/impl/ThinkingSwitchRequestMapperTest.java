package com.agenthub.runtime.model.acl.impl;

import com.agenthub.runtime.model.acl.UnifiedChatRequest;
import com.agenthub.runtime.model.acl.UnifiedMessage;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 思考开关出站窄测。所属域：runtime（模型出站 ACL）。
 *
 * <p>锁住：非机械交接的方案主调用要求思考时，三家协议各自按自己的形状带开关；
 * 没要求思考的调用一个字段都不加，出站与改前逐字一致；Anthropic 还必须把预算压进
 * max_tokens 之内并去掉温度，否则上游直接 400。
 */
class ThinkingSwitchRequestMapperTest {

    private final ObjectMapper json = new ObjectMapper();

    /**
     * OpenAI 兼容族：要求思考才带 enable_thinking，不要求时整段不出现。
     */
    @Test
    void openAiAddsEnableThinkingOnlyWhenAsked() throws Exception {
        JsonNode asked = json.readTree(new OpenAiRequestMapper(json)
                .build(thinkingRequest(), "deepseek-flash", true));
        assertTrue(asked.path("enable_thinking").asBoolean());

        JsonNode plain = json.readTree(new OpenAiRequestMapper(json)
                .build(request(null), "deepseek-flash", true));
        assertFalse(plain.has("enable_thinking"));
    }

    /**
     * 灵积原生：开关在 parameters 里，且带预算时才带 thinking_budget。
     */
    @Test
    void dashScopePutsThinkingInParameters() throws Exception {
        JsonNode asked = json.readTree(new DashScopeRequestMapper(json)
                .build(thinkingRequest(), "qwen-max", true));
        assertTrue(asked.path("parameters").path("enable_thinking").asBoolean());
        assertEquals(2048, asked.path("parameters").path("thinking_budget").asInt());

        JsonNode plain = json.readTree(new DashScopeRequestMapper(json)
                .build(request(null), "qwen-max", true));
        assertFalse(plain.path("parameters").has("enable_thinking"));
    }

    /**
     * Messages：thinking 块 + 抬高的 max_tokens；思考模式下不带 temperature。
     */
    @Test
    void anthropicAddsThinkingBlockAndDropsTemperature() throws Exception {
        JsonNode asked = json.readTree(new AnthropicRequestMapper(json)
                .build(thinkingRequest(), "deepseek-v3", true));
        assertEquals("enabled", asked.path("thinking").path("type").asText());
        assertEquals(2048, asked.path("thinking").path("budget_tokens").asInt());
        // budget_tokens 必须严格小于 max_tokens，否则上游 400
        assertTrue(asked.path("max_tokens").asInt() > 2048);
        assertFalse(asked.has("temperature"));
    }

    /**
     * 预算给得比缺省上限还小的时候按下限抬：Anthropic 不接受 <1024 的预算。
     */
    @Test
    void anthropicClampsTinyBudget() throws Exception {
        UnifiedChatRequest request = request(256);
        JsonNode body = json.readTree(new AnthropicRequestMapper(json).build(request, "deepseek-v3", true));
        assertEquals(1024, body.path("thinking").path("budget_tokens").asInt());
    }

    /**
     * 没要求思考：不带 thinking 块，温度照旧下发。
     */
    @Test
    void anthropicKeepsPlainBodyWithoutThinking() throws Exception {
        JsonNode plain = json.readTree(new AnthropicRequestMapper(json)
                .build(request(null), "deepseek-v3", true));
        assertFalse(plain.has("thinking"));
        assertEquals(0.2, plain.path("temperature").asDouble(), 1e-9);
    }

    /**
     * @return 要求思考（预算 2048）、温度 0.2 的一轮单轮请求
     */
    private UnifiedChatRequest thinkingRequest() {
        return request(2048);
    }

    /**
     * @param budget 思考预算；null 表示不要求思考
     * @return 带一条用户消息的请求
     */
    private UnifiedChatRequest request(Integer budget) {
        UnifiedChatRequest request = UnifiedChatRequest.builder()
                .messages(List.of(UnifiedMessage.builder().role("user").content("判定这次交卷是否偏离").build()))
                .temperature(0.2)
                .stream(true)
                .build();
        if (budget != null) {
            request.enableThinking(budget);
        }
        return request;
    }
}
