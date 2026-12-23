package com.agenthub.runtime.infra.agentscope;

import com.agenthub.runtime.domain.service.InternalToolNames;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ToolSchema;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 方案成员出站压缩的窄测。所属域：runtime。
 *
 * <p>锁定三件事：真正做检查的那一次仍带当前全文；闸门判定 / 交结论不再重复带上用不到的全文；
 * 同一份未改动的读文件结果不重复附上全文，但上文仍保留第一次拿到的当前全文。
 */
class OutboundContextCompactorTest {

    private static final String FILE_BODY = "文件 /workspace/game.html 的内容（行号 | 正文）：\n"
            + "1 | " + "源码".repeat(80);

    /**
     * 单 Agent 没有闸门 / 成员结论工具，出站保持原样。
     */
    @Test
    void singleAgentMessagesUnchanged() {
        List<Msg> messages = List.of(user("做个井字棋"), readResult(FILE_BODY), assistant("开始检查"));
        assertSame(messages, OutboundContextCompactor.compact(messages, List.of(tool("workspaceReadFile"))));
    }

    /**
     * 上一跳刚读到文件：这一跳是真正做检查，必须仍看到当前全文。
     */
    @Test
    void checkCallKeepsCurrentFullText() {
        List<Msg> messages = List.of(
                user("请验收本轮交付"),
                assistantTool("workspaceReadFile"),
                readResult(FILE_BODY));
        List<Msg> outbound = OutboundContextCompactor.compact(messages, gateTools());

        assertTrue(joined(outbound).contains(FILE_BODY), joined(outbound));
        assertFalse(OutboundContextCompactor.oneSentenceCall(outbound, gateTools()));
    }

    /**
     * 检查已经写出正文之后，闸门判定这一跳不再重复带上产物全文和上一稿全文。
     */
    @Test
    void gateJudgmentOmitsUnusedFullText() {
        String draft = "走查结论：" + "细节".repeat(220);
        List<Msg> messages = List.of(
                user("请验收本轮交付"),
                assistantTool("workspaceReadFile"),
                readResult(FILE_BODY),
                assistant(draft));
        List<Msg> outbound = OutboundContextCompactor.compact(messages, gateTools());
        String text = joined(outbound);

        assertTrue(OutboundContextCompactor.oneSentenceCall(messages, gateTools()));
        assertFalse(text.contains(FILE_BODY), text);
        assertFalse(text.contains(draft), text);
        assertTrue(text.contains("请验收本轮交付"), text);
        assertTrue(text.contains("本次只需给出结论"), text);
    }

    /**
     * 成员已经写出交付正文之后，交结论这一跳不再重复带上上一稿和旧工具全文。
     */
    @Test
    void memberConclusionOmitsUnusedFullText() {
        String draft = "完整实现：" + "代码".repeat(220);
        String oldTool = "检索结果：" + "命中".repeat(220);
        List<Msg> messages = List.of(
                user("实现井字棋"),
                assistantTool("searchKnowledgeBase"),
                toolResult("searchKnowledgeBase", oldTool),
                assistant(draft));
        List<Msg> outbound = OutboundContextCompactor.compact(messages, conclusionTools());
        String text = joined(outbound);

        assertFalse(text.contains(draft), text);
        assertFalse(text.contains(oldTool), text);
        assertTrue(text.contains("实现井字棋"), text);
    }

    /**
     * 同一份文件未改动时，第二次读文件不再附上全文，但第一次全文仍留在上文。
     */
    @Test
    void unchangedReadDoesNotRepeatFullText() {
        List<Msg> messages = List.of(
                user("请验收"),
                assistantTool("workspaceReadFile"),
                readResult(FILE_BODY),
                assistantTool("workspaceReadFile"),
                readResult(FILE_BODY));
        List<Msg> outbound = OutboundContextCompactor.compact(messages, gateTools());
        String first = resultText(outbound.get(2));
        String second = resultText(outbound.get(4));

        assertEquals(FILE_BODY, first);
        assertFalse(second.contains("源码源码"), second);
        assertTrue(second.contains("当前全文已在上文给出"), second);
        assertTrue(joined(outbound).contains(FILE_BODY), "成员必须仍能从上文用到当前全文");
    }

    /**
     * 文件改过之后，必须送当前版本的全文，不能继续用旧稿。
     */
    @Test
    void changedReadSendsCurrentFullText() {
        String updated = "文件 /workspace/game.html 的内容（行号 | 正文）：\n1 | 新版本源码";
        List<Msg> messages = List.of(
                user("请验收"),
                assistantTool("workspaceReadFile"),
                readResult(FILE_BODY),
                assistantTool("workspaceWriteFile"),
                toolResult("workspaceWriteFile", "已写入 game.html"),
                assistantTool("workspaceReadFile"),
                readResult(updated));
        List<Msg> outbound = OutboundContextCompactor.compact(messages, gateTools());

        assertEquals(FILE_BODY, resultText(outbound.get(2)));
        assertEquals(updated, resultText(outbound.get(6)));
    }

    private static List<ToolSchema> gateTools() {
        return List.of(tool("workspaceReadFile"), tool(InternalToolNames.GATE_RESULT));
    }

    private static List<ToolSchema> conclusionTools() {
        return List.of(tool("workspaceReadFile"), tool(InternalToolNames.MEMBER_CONCLUSION));
    }

    private static ToolSchema tool(String name) {
        return ToolSchema.builder().name(name).description(name).parameters(Map.of()).build();
    }

    private static Msg user(String text) {
        return Msg.builder().role(MsgRole.USER).content(TextBlock.builder().text(text).build()).build();
    }

    private static Msg assistant(String text) {
        return Msg.builder().role(MsgRole.ASSISTANT).content(TextBlock.builder().text(text).build()).build();
    }

    private static Msg assistantTool(String name) {
        return Msg.builder()
                .role(MsgRole.ASSISTANT)
                .content(ToolUseBlock.builder().id("c-" + name).name(name).input(Map.of()).content("{}").build())
                .build();
    }

    private static Msg readResult(String text) {
        return toolResult("workspaceReadFile", text);
    }

    private static Msg toolResult(String name, String text) {
        return Msg.builder()
                .role(MsgRole.TOOL)
                .content(List.of(new ToolResultBlock("1", name,
                        List.of(TextBlock.builder().text(text).build()), null)))
                .build();
    }

    private static String resultText(Msg msg) {
        ToolResultBlock block = (ToolResultBlock) msg.getContent().get(0);
        return ((TextBlock) block.getOutput().get(0)).getText();
    }

    private static String joined(List<Msg> messages) {
        StringBuilder text = new StringBuilder();
        for (Msg msg : messages) {
            if (msg.getContent() == null) {
                continue;
            }
            for (var block : msg.getContent()) {
                if (block instanceof TextBlock textBlock) {
                    text.append(textBlock.getText());
                } else if (block instanceof ToolResultBlock result) {
                    text.append(resultText(Msg.builder().role(MsgRole.TOOL).content(List.of(result)).build()));
                }
            }
        }
        return text.toString();
    }
}
