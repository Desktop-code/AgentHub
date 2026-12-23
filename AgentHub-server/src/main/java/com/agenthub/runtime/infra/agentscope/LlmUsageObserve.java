package com.agenthub.runtime.infra.agentscope;

import com.agenthub.obs.domain.service.ObsAttrs;
import io.agentscope.core.model.ChatResponse;

import java.util.Map;

/**
 * 把一次模型调用的脱敏 usage 写进 LLM 步骤 attrs。所属域：runtime 的 infra。
 * <p>
 * 引擎 {@code ChatUsage} 只有整型计数，原始字段名会在映射时丢掉。
 * ACL 桥接把脱敏后的 usage JSON 放进 {@link ChatResponse#getMetadata()}，
 * 本类在收尾时读出来写入追踪。没有原文或拿不到原文时不写 {@code usage} 键，
 * 不写「未知」、空串、空对象或 0，也不抛错。
 * 灵积原生客户端给不出原始 usage 对象时同样留空。
 * 线程：无状态静态方法。
 */
final class LlmUsageObserve {

    /** ChatResponse.metadata 里承载脱敏 usage JSON 的键；引擎会忽略未知 metadata */
    static final String METADATA_KEY = "agenthub.vendor_usage";

    /** attrs_json 里的观测键；追踪扩展信息原样展示 */
    static final String ATTR_KEY = "usage";

    private LlmUsageObserve() {
    }

    /**
     * 从引擎响应帧取出脱敏 usage JSON。
     *
     * @param response 引擎帧，可空
     * @return JSON 文本；没有或类型不对时为 null
     */
    static String from(ChatResponse response) {
        if (response == null) {
            return null;
        }
        Map<String, Object> metadata = response.getMetadata();
        if (metadata == null || metadata.isEmpty()) {
            return null;
        }
        Object value = metadata.get(METADATA_KEY);
        if (!(value instanceof String text) || text.isBlank()) {
            return null;
        }
        return text;
    }

    /**
     * 把观测结果合入 attrs。有原文写对象；没有原文或解析失败则原样返回，不写 usage 键。
     *
     * @param existing   已有 attrs，可空
     * @param vendorJson 脱敏 usage JSON，可空
     * @return 合并后的 attrs；写入失败时尽量保留 existing，不抛错
     */
    static String merge(String existing, String vendorJson) {
        try {
            if (vendorJson != null && !vendorJson.isBlank()) {
                String merged = ObsAttrs.withJson(existing, ATTR_KEY, vendorJson);
                String stored = ObsAttrs.jsonField(merged, ATTR_KEY);
                // 只有真正写成对象才算留下原文；解析失败不落字符串占位
                if (stored != null && stored.startsWith("{")) {
                    return merged;
                }
            }
            // 缺失就留空：不写「未知」、空串、空对象或 0，避免看起来像有一份 usage
            return existing;
        } catch (RuntimeException ex) {
            return existing;
        }
    }
}
