package com.agenthub.runtime.domain.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 终答源码回显守卫。所属域：runtime 的测试。
 *
 * <p>锁定三条边界：只有本轮写过文件才摘；只摘末尾完整的代码块；短片段与正文中间的
 * 代码块一律不动。撤回依赖 {@code removed} 恰好是原文后缀，这里一并断言。
 */
class FinalAnswerSourceGuardTest {

    private static final String HTML = "<div id=\"app\">" + "棋盘与落子".repeat(120) + "</div>";

    @Test
    void stripsTrailingEchoedSource() {
        String answer = "已写入 index.html，可直接打开。\n\n源码：\n```html\n" + HTML + "\n```";
        FinalAnswerSourceGuard.Result result = FinalAnswerSourceGuard.guard(answer, 1);
        assertTrue(result.changed());
        assertTrue(result.text().startsWith("已写入 index.html"));
        assertTrue(result.text().contains(FinalAnswerSourceGuard.NOTE));
        assertFalse(result.text().contains("id=\"app\""), "正文不再重复整份源码");
        assertTrue(answer.endsWith(result.removed()), "被摘掉的必须是原文后缀，撤回才能精确命中");
    }

    @Test
    void keepsSourceWhenNoFileWritten() {
        String answer = "示例：\n```html\n" + HTML + "\n```";
        FinalAnswerSourceGuard.Result result = FinalAnswerSourceGuard.guard(answer, 0);
        assertFalse(result.changed(), "没写文件时用户要的就是这份代码");
        assertEquals(answer, result.text());
    }

    @Test
    void keepsShortSnippet() {
        String answer = "改这一行即可：\n```java\nint a = 1;\n```";
        assertFalse(FinalAnswerSourceGuard.guard(answer, 1).changed(), "交付说明里的小片段不动");
    }

    @Test
    void keepsCodeBlockInTheMiddle() {
        String answer = "```html\n" + HTML + "\n```\n\n以上就是完整实现，调用 load() 即可。";
        assertFalse(FinalAnswerSourceGuard.guard(answer, 1).changed(),
            "围栏后面还有正文时不动，避免把正常说明截断");
    }

    @Test
    void keepsUnclosedFence() {
        String answer = "源码：\n```html\n" + HTML;
        assertFalse(FinalAnswerSourceGuard.guard(answer, 1).changed(), "围栏没闭合不猜内容边界");
    }

    @Test
    void blankHeadBecomesNoteOnly() {
        String answer = "```html\n" + HTML + "\n```";
        FinalAnswerSourceGuard.Result result = FinalAnswerSourceGuard.guard(answer, 1);
        assertTrue(result.changed());
        assertEquals(FinalAnswerSourceGuard.NOTE, result.text());
    }
}
