package com.agenthub.common.config;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * 运行限制 YAML 默认值与代码默认一致。所属域：common 配置。
 *
 * <p>为什么单独锁 YAML：{@link RuntimeLimitsProperties} 里另写了一套字段默认值，
 * 页面占位和后端硬拦都读 YAML 绑定；只改一处会出现「代码说 20 分钟、配置仍是 5 分钟」
 * 的分叉。这里直接读 classpath 的 application.yml，把本刀改动的默认 / 硬顶与未改项
 * 一起对齐，防止后续手改漏项。
 */
class RuntimeLimitsYamlDefaultsTest {

    /**
     * 整次超时 / 轮次 / 工具超时换成新值，LLM、重试、次数、截断保持原值；
     * 幂等陈旧窗口必须大于整次超时硬顶。
     */
    @Test
    @SuppressWarnings("unchecked")
    void yamlMatchesRuntimeContract() throws Exception {
        Map<String, Object> root;
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("application.yml")) {
            assertNotNull(in, "application.yml 必须在 classpath 上");
            try (Reader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                root = new Yaml().load(reader);
            }
        }
        Map<String, Object> agenthub = (Map<String, Object>) root.get("agenthub");
        assertNotNull(agenthub);
        Map<String, Object> runtime = (Map<String, Object>) agenthub.get("runtime");
        assertNotNull(runtime);
        Map<String, Object> limits = (Map<String, Object>) runtime.get("limits");
        assertNotNull(limits);

        assertBound(limits, "timeout-ms", 600_000, 1_200_000);
        assertBound(limits, "max-rounds", 16, 32);
        assertBound(limits, "tool-timeout-ms", 120_000, 300_000);
        // 未改项保持原值：不要为了「避免模型超时」在 YAML 里顺手放大
        assertBound(limits, "llm-timeout-ms", 60_000, 120_000);
        assertBound(limits, "tool-max-retries", 0, 3);
        assertBound(limits, "max-llm-calls", 32, 64);
        assertBound(limits, "max-tool-calls", 32, 64);
        assertBound(limits, "tool-result-max-chars", 8_000, 32_000);
        assertBound(limits, "consecutive-fail-abort", 3, 10);

        Map<String, Object> idempotency = (Map<String, Object>) runtime.get("idempotency");
        assertNotNull(idempotency);
        // 陈旧窗口默认 30 分钟，必须严格大于整次超时硬顶 20 分钟
        assertEquals("${AGENTHUB_RUN_IDEMPOTENCY_STALE_SEC:1800}", idempotency.get("stale-sec"));
    }

    /**
     * 读一个 default / max 二元组。
     *
     * @param limits 根节点下的 limits 映射
     * @param key    字段键（YAML 短横线写法）
     * @param def    期望默认
     * @param max    期望硬顶
     */
    @SuppressWarnings("unchecked")
    private static void assertBound(Map<String, Object> limits, String key, int def, int max) {
        Map<String, Object> bound = (Map<String, Object>) limits.get(key);
        assertNotNull(bound, key + " 必须在 application.yml 中声明");
        assertEquals(def, ((Number) bound.get("default")).intValue(), key + ".default");
        assertEquals(max, ((Number) bound.get("max")).intValue(), key + ".max");
    }
}
