package com.agenthub.runtime.model.acl.impl;

import com.agenthub.runtime.domain.service.TrialTexts;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Iterator;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 厂商 {@code usage} 节点的脱敏快照。所属域：runtime（模型出站 ACL 的实现细节）。
 * <p>
 * 只保留 usage 对象本身，供调用追踪事后查看缓存命中等字段名和数值。
 * 不收录完整响应、鉴权头或用户原文。解析失败返回 null，由调用方留空 usage 键，绝不抛错。
 * 线程安全：无状态静态方法。
 */
final class UsageSnapshots {

    /** 快照上限：usage 本应是一小段计数，超长视为异常载荷，直接丢弃以免撑爆 attrs */
    private static final int MAX_CHARS = 8000;

    /**
     * 完整键名才脱敏，避免把 {@code prompt_tokens} / {@code cached_tokens} 误伤成密钥字段。
     */
    private static final Pattern SECRET_KEY = Pattern.compile(
            "(?i)^(api[_-]?key|secret|token|password|passwd|authorization|cipher|access[_-]?token|key)$");

    private UsageSnapshots() {
    }

    /**
     * 把厂商 usage 节点收成脱敏 JSON 文本。
     *
     * @param node usage 节点，可空
     * @param json 序列化器
     * @return 脱敏后的对象 JSON；节点缺失、非对象或处理失败时为 null
     */
    static String sanitize(JsonNode node, ObjectMapper json) {
        if (node == null || node.isNull() || !node.isObject() || json == null) {
            return null;
        }
        try {
            ObjectNode copy = ((ObjectNode) node).deepCopy();
            redact(copy);
            String text = json.writeValueAsString(copy);
            // 超长不当观测材料：宁可留空，也不把异常大包写进追踪
            if (text == null || text.isBlank() || text.length() > MAX_CHARS) {
                return null;
            }
            return text;
        } catch (Exception ex) {
            return null;
        }
    }

    /**
     * 合并分片 usage（Anthropic 的 input / output 分两帧到达）。后到的同名键覆盖先到的。
     *
     * @param existing 已合并节点，可空
     * @param incoming 本帧 usage，可空
     * @param json     用于新建空对象
     * @return 合并后的对象；incoming 不是对象时返回 existing（可仍为 null）
     */
    static ObjectNode merge(ObjectNode existing, JsonNode incoming, ObjectMapper json) {
        if (incoming == null || incoming.isNull() || !incoming.isObject() || json == null) {
            return existing;
        }
        ObjectNode base = existing == null ? json.createObjectNode() : existing;
        Iterator<Map.Entry<String, JsonNode>> fields = incoming.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            if (field.getKey() == null || field.getValue() == null) {
                continue;
            }
            base.set(field.getKey(), field.getValue().deepCopy());
        }
        return base;
    }

    /**
     * 就地脱敏：密钥键改成 ***，文本值走既有 redact，数字原样保留以便看见缓存命中计数。
     *
     * @param node 可写节点，可空
     */
    private static void redact(JsonNode node) {
        if (node == null || node.isNull()) {
            return;
        }
        if (node.isObject()) {
            ObjectNode object = (ObjectNode) node;
            Iterator<Map.Entry<String, JsonNode>> fields = object.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                String key = field.getKey();
                JsonNode value = field.getValue();
                if (key != null && SECRET_KEY.matcher(key).matches()) {
                    object.put(key, "***");
                    continue;
                }
                if (value != null && value.isTextual()) {
                    object.put(key, TrialTexts.redact(value.asText()));
                } else {
                    redact(value);
                }
            }
            return;
        }
        if (node.isArray()) {
            ArrayNode array = (ArrayNode) node;
            for (int i = 0; i < array.size(); i++) {
                JsonNode item = array.get(i);
                if (item != null && item.isTextual()) {
                    array.set(i, array.textNode(TrialTexts.redact(item.asText())));
                } else {
                    redact(item);
                }
            }
        }
    }
}
