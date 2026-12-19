package com.agenthub.workflow.domain.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 「是否已选语言」条件判断。所属域：workflow 的 domain 测试。
 *
 * <p>钉住三件事：
 * <ol>
 *   <li>问句没指定实现语言时，文件名或路径里的语言片段不能当成已经选过；</li>
 *   <li>问句里确实写出实现语言时，仍判定为已选；</li>
 *   <li>沿用上一轮确认结果时，条件读到的是带确认说明的正文，仍视为已有语言。</li>
 * </ol>
 *
 * <p>沿用是否发生仍由网关意图结论决定，本测试只核对条件表达式本身。
 */
class CondLangConditionTest {

    private final ObjectMapper json = new ObjectMapper();

    /**
     * 与现网「问句里已有语言」同一组语言词，只把子串 {@code in} 换成整词 {@code wordIn}。
     */
    private static final String LANG_RULE = "{\"or\":["
            + "{\"wordIn\":[\"Python\",{\"var\":\"input.query\"}]},"
            + "{\"wordIn\":[\"python\",{\"var\":\"input.query\"}]},"
            + "{\"wordIn\":[\"PYTHON\",{\"var\":\"input.query\"}]},"
            + "{\"wordIn\":[\"TypeScript\",{\"var\":\"input.query\"}]},"
            + "{\"wordIn\":[\"typescript\",{\"var\":\"input.query\"}]},"
            + "{\"wordIn\":[\"JavaScript\",{\"var\":\"input.query\"}]},"
            + "{\"wordIn\":[\"javascript\",{\"var\":\"input.query\"}]},"
            + "{\"wordIn\":[\"HTML\",{\"var\":\"input.query\"}]},"
            + "{\"wordIn\":[\"html\",{\"var\":\"input.query\"}]},"
            + "{\"wordIn\":[\"CSS\",{\"var\":\"input.query\"}]},"
            + "{\"wordIn\":[\"css\",{\"var\":\"input.query\"}]},"
            + "{\"wordIn\":[\"Java\",{\"var\":\"input.query\"}]},"
            + "{\"wordIn\":[\"java\",{\"var\":\"input.query\"}]}"
            + "]}";

    @Test
    @DisplayName("文件名或路径里的语言片段不能当成已经指定语言")
    void filenameFragmentIsNotLanguageChoice() throws Exception {
        assertThat(selected("把 guess-number.html 加上音效")).isFalse();
        assertThat(selected("打开 /workspace/puzzle.html 继续改")).isFalse();
        assertThat(selected("看看 game.java 能不能跑")).isFalse();
        assertThat(selected("做一个猜数字的小游戏")).isFalse();
    }

    @Test
    @DisplayName("问句里真正写出实现语言时仍判定为已选")
    void spokenLanguageStillCounts() throws Exception {
        assertThat(selected("用 Python 做一个2048")).isTrue();
        assertThat(selected("用 HTML 做一个猜数字")).isTrue();
        assertThat(selected("用HTML实现猜数字")).isTrue();
        assertThat(selected("用 HTML/CSS/JavaScript 单页来做")).isTrue();
        assertThat(selected("请用 TypeScript 写")).isTrue();
        assertThat(selected("改成 Java")).isTrue();
    }

    @Test
    @DisplayName("沿用上一轮已确认语言时，条件仍视为问句里已有语言")
    void carriedConfirmationStillCounts() throws Exception {
        String query = WorkflowContinuation.withCarriedNote(
                "让声音再丰富一些",
                "HTML/CSS/JavaScript 单页",
                List.of("guess-number.html"));
        assertThat(selected(query)).isTrue();
        // 沿用说明里即使带着上一轮文件名，确认过的语言词仍然在正文里
        assertThat(query).contains("guess-number.html");
        assertThat(query).contains("HTML/CSS/JavaScript 单页");
    }

    /**
     * 按「是否已选语言」的表达式判断这一句有没有指定语言。
     *
     * @param query 运行输入里的问句
     * @return 条件为真表示走「问句里已有语言」
     */
    private boolean selected(String query) throws Exception {
        ObjectNode input = json.createObjectNode();
        input.put("query", query);
        JsonNode data = JsonLogicEvaluator.context(input, json.createObjectNode(), json.createObjectNode());
        return JsonLogicEvaluator.test(json.readTree(LANG_RULE), data);
    }
}
