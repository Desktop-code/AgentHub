package com.agenthub.workflow.domain.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 网关判定继续做后，已确认的选择与上一轮文件怎么进本次运行的输入。所属域：workflow 的 domain 测试。
 *
 * <p>钉住四件事：答复仍写进 {@code input.reply}（条件边本来就读它）；标记与所属步骤一起写，
 * 只对上一轮问过的那几步生效；文件清单只列上一轮真正交出去的；用户原话单独留一份供展示与排障。
 */
class WorkflowContinuationTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    @DisplayName("沿用组装：答复进 input.reply，标记与步骤一起写，文件清单与来源同时落")
    void composeCarriesReplyAndFiles() {
        String raw = WorkflowContinuation.compose(JSON, "加点音效", "HTML/CSS/JavaScript 单页",
                List.of("ask_language"), List.of("guess-number.html"), 15L);

        JsonNode input = read(raw);
        assertThat(input.path(WorkflowContinuation.REPLY_KEY).asText()).isEqualTo("HTML/CSS/JavaScript 单页");
        assertThat(input.path(WorkflowContinuation.CARRIED_FLAG_KEY).asBoolean()).isTrue();
        assertThat(input.path(WorkflowContinuation.REPLY_NODES_KEY).toString()).contains("ask_language");
        assertThat(input.path(WorkflowContinuation.FILES_KEY).toString()).contains("guess-number.html");
        assertThat(input.path(WorkflowContinuation.SOURCE_RUN_KEY).asLong()).isEqualTo(15L);
        // 用户原话单独留一份供历史展示 / 排障，不参与是否沿用的判断
        assertThat(input.path(WorkflowContinuation.REQUEST_KEY).asText()).isEqualTo("加点音效");
        // query 是给条件边与模型看的：用户原话 + 平台说明，两件事都在
        String query = input.path("query").asText();
        assertThat(query).startsWith("加点音效").contains("HTML/CSS/JavaScript 单页").contains("guess-number.html");
    }

    @Test
    @DisplayName("没有可沿用内容时：与普通新运行完全一致")
    void composeWithoutCarriedIsPlain() {
        String raw = WorkflowContinuation.compose(JSON, "做个新东西", "", List.of(), List.of(), null);

        JsonNode input = read(raw);
        assertThat(input.path("query").asText()).isEqualTo("做个新东西");
        assertThat(input.path(WorkflowContinuation.REPLY_KEY).isMissingNode()).isTrue();
        assertThat(input.path(WorkflowContinuation.CARRIED_FLAG_KEY).isMissingNode()).isTrue();
        assertThat(input.path(WorkflowContinuation.FILES_KEY).isMissingNode()).isTrue();
    }

    @Test
    @DisplayName("读回：答复、原话各取各的，脏输入按空处理")
    void readBack() {
        String raw = WorkflowContinuation.compose(JSON, "加点音效", "Python", List.of("ask"), List.of(), 3L);

        assertThat(WorkflowContinuation.replyOf(JSON, raw)).isEqualTo("Python");
        assertThat(WorkflowContinuation.requestOf(JSON, raw)).isEqualTo("加点音效");
        assertThat(WorkflowContinuation.replyOf(JSON, null)).isEmpty();
        assertThat(WorkflowContinuation.replyOf(JSON, "{bad")).isEmpty();
        assertThat(WorkflowContinuation.requestOf(JSON, "{bad")).isEmpty();
        // 旧数据没有原话字段：回落到 query
        assertThat(WorkflowContinuation.requestOf(JSON, "{\"query\":\"旧的\"}")).isEqualTo("旧的");
    }

    @Test
    @DisplayName("沿用答复只对上一轮问过的那几步生效，其它询问节点照常提问")
    void carriedAnswerOnlyForAnsweredNodes() {
        String raw = WorkflowContinuation.compose(JSON, "加点音效", "Python",
                List.of("ask_language"), List.of(), 3L);
        ObjectNode ctx = JSON.createObjectNode();
        ctx.set("input", read(raw));

        assertThat(WorkflowCarriedAnswer.carriedFor(ctx, "ask_language")).isTrue();
        assertThat(WorkflowCarriedAnswer.carriedText(ctx)).isEqualTo("Python");
        // 其它询问节点不在沿用范围：照样出站提问，不会被一次沿用整片吞掉
        assertThat(WorkflowCarriedAnswer.carriedFor(ctx, "ask_other")).isFalse();
        // 没有标记 / 没有答复 / 空上下文一律为假
        assertThat(WorkflowCarriedAnswer.carriedFor(JSON.createObjectNode(), "ask_language")).isFalse();
        assertThat(WorkflowCarriedAnswer.carriedFor(null, "ask_language")).isFalse();
    }

    private static JsonNode read(String raw) {
        try {
            return JSON.readTree(raw);
        } catch (Exception ex) {
            throw new AssertionError("组装出的输入必须是合法 JSON：" + raw, ex);
        }
    }
}
