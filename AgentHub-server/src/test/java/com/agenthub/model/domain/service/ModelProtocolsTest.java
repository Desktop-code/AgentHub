package com.agenthub.model.domain.service;

import com.agenthub.model.domain.model.ModelProtocol;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 模型协议名解析入口单测。所属域：model 的 domain。
 */
class ModelProtocolsTest {

    @Test
    void parsesTrimmedUpperCasedProtocolName() {
        assertEquals(ModelProtocol.OPENAI_COMPAT, ModelProtocols.parse(" openai_compat "));
        assertEquals(ModelProtocol.DASHSCOPE, ModelProtocols.parse("DashScope"));
    }

    @Test
    void rejectsBlankNullAndUnknownProtocol() {
        assertThrows(IllegalArgumentException.class, () -> ModelProtocols.parse(null));
        assertThrows(IllegalArgumentException.class, () -> ModelProtocols.parse("   "));
        assertThrows(IllegalArgumentException.class, () -> ModelProtocols.parse("unknown"));
    }
}
