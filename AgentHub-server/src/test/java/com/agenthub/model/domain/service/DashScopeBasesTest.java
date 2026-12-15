package com.agenthub.model.domain.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * compatible-mode 按子串判断，null 与空白为 false。
 */
class DashScopeBasesTest {

    @Test
    void blankIsFalseAndHintIsSubstring() {
        assertFalse(DashScopeBases.compatibleMode(null));
        assertFalse(DashScopeBases.compatibleMode("  "));
        assertFalse(DashScopeBases.compatibleMode("https://dashscope.aliyuncs.com/api/v1"));
        assertTrue(DashScopeBases.compatibleMode("https://dashscope.aliyuncs.com/compatible-mode/v1"));
        assertTrue(DashScopeBases.compatibleMode("xxcompatible-modeyy"));
        assertFalse(DashScopeBases.compatibleMode("https://dashscope.aliyuncs.com/Compatible-Mode/v1"));
    }
}
