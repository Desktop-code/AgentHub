package com.agenthub.runtime.model.acl.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * usage 脱敏快照：留下缓存字段，抹掉密钥键，失败返回 null。
 */
class UsageSnapshotsTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void keepsCacheFieldsAndMasksSecretKeys() throws Exception {
        JsonNode node = JSON.readTree("""
                {"prompt_tokens":9,"prompt_cache_hit_tokens":6,
                 "prompt_tokens_details":{"cached_tokens":6},
                 "api_key":"sk-should-not-leak"}
                """);
        String sanitized = UsageSnapshots.sanitize(node, JSON);
        JsonNode raw = JSON.readTree(sanitized);
        assertEquals(6, raw.get("prompt_cache_hit_tokens").asInt());
        assertEquals(6, raw.get("prompt_tokens_details").get("cached_tokens").asInt());
        assertEquals("***", raw.get("api_key").asText());
        assertFalse(sanitized.contains("sk-should-not-leak"));
    }

    @Test
    void missingNodeReturnsNullWithoutThrowing() {
        assertNull(UsageSnapshots.sanitize(null, JSON));
        assertNull(UsageSnapshots.sanitize(JSON.missingNode(), JSON));
    }
}
