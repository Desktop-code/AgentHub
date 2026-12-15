package com.agenthub.runtime.model.acl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * 工具参数 schema 的读取。所属域：runtime 的模型防腐层，位于各厂商映射器上一层。
 * <p>
 * 三个请求映射器只共用这一段：空白时补一个 JSON object schema，非空则必须是合法 JSON。
 * 这里的 object 是 JSON 类型，不是领域对象。历史参数 JSON 损坏时改成空 object 的规则不在这里。
 */
public final class ToolParameterSchemas {

    private ToolParameterSchemas() {
    }

    /**
     * @param json   调用方正在用的序列化器，保证空 schema 与解析配置一致
     * @param schema 工具参数 schema 原文，可空
     * @return 可内联的 schema 节点
     * @throws IllegalArgumentException 非空但不是合法 JSON，文案「工具参数 schema 不是合法 JSON」
     */
    public static JsonNode read(ObjectMapper json, String schema) {
        if (schema == null || schema.isBlank()) {
            ObjectNode empty = json.createObjectNode();
            empty.put("type", "object");
            empty.putObject("properties");
            return empty;
        }
        try {
            return json.readTree(schema);
        } catch (Exception ex) {
            throw new IllegalArgumentException("工具参数 schema 不是合法 JSON");
        }
    }
}
