package com.agenthub.runtime.model.acl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 工具参数 schema 空白时补 JSON object，非法 JSON 仍拒绝。
 */
class ToolParameterSchemasTest {

    private final ObjectMapper json = new ObjectMapper();

    @Test
    void blankBecomesLooseObject() {
        JsonNode node = ToolParameterSchemas.read(json, "  ");
        assertEquals("object", node.get("type").asText());
        assertTrue(node.get("properties").isObject());
        assertEquals(0, node.get("properties").size());
    }

    @Test
    void keepsValidJsonAndRejectsBrokenJson() {
        JsonNode node = ToolParameterSchemas.read(json, "{\"type\":\"object\",\"properties\":{\"city\":{}}}");
        assertEquals("city", node.get("properties").fieldNames().next());
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> ToolParameterSchemas.read(json, "{"));
        assertEquals("工具参数 schema 不是合法 JSON", ex.getMessage());
    }
}
