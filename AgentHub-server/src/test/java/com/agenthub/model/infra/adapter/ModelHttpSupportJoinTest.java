package com.agenthub.model.infra.adapter;

import com.agenthub.common.error.BizException;
import org.junit.jupiter.api.Test;

import java.net.http.HttpClient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 基址与相对路径只去掉一个尾斜杠。语音的空白检查仍在调用前。
 */
class ModelHttpSupportJoinTest {

    @Test
    void stripsOnlyOneTrailingSlash() {
        assertEquals("https://example.com/v1/chat",
                ModelHttpSupport.join("https://example.com/v1/", "chat"));
        assertEquals("https://example.com/v1/chat",
                ModelHttpSupport.join("https://example.com/v1", "/chat"));
        assertEquals("https://example.com/v1//chat",
                ModelHttpSupport.join("https://example.com/v1//", "/chat"));
    }

    @Test
    void speechRejectsBlankBeforeJoin() {
        SpeechHttpSupport http = new SpeechHttpSupport(HttpClient.newHttpClient(), new ModelHttpProperties());
        BizException ex = assertThrows(BizException.class, () -> http.join("  ", "/audio/speech"));
        assertEquals("模型供应商未配置 baseUrl", ex.getMessage());
    }
}
