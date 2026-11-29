package com.agenthub.runtime.infra.agentscope;

import com.agenthub.runtime.domain.model.MemberConclusion;
import com.agenthub.runtime.domain.model.MemberConclusionCapture;
import com.agenthub.runtime.domain.service.InternalToolNames;
import com.agenthub.runtime.domain.service.MemberConclusionJson;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 设计 / 实现一句话结论工具。所属域：runtime 的 infra。
 *
 * <p>结论必须由工具字段交出。空白不落槽，重复调用不覆盖第一条，调用本身静音。
 * 摘要 JSON 只认这份字段，旧的截断正文不当成结论。
 */
class MemberConclusionAgentToolTest {

    @Test
    void installRegistersQuietTool() {
        MemberConclusionCapture capture = new MemberConclusionCapture();
        Toolkit toolkit = new Toolkit();

        assertNotNull(MemberConclusionAgentTool.install(toolkit, capture));
        assertNotNull(toolkit.getTool(MemberConclusionAgentTool.TOOL));
        assertTrue(InternalToolNames.isQuiet(MemberConclusionAgentTool.TOOL));
        assertEquals(MemberConclusionAgentTool.TOOL, InternalToolNames.MEMBER_CONCLUSION);
        assertNull(MemberConclusionAgentTool.install(null, capture));
    }

    @Test
    void conclusionLandsOnce() {
        MemberConclusionCapture capture = new MemberConclusionCapture();
        Toolkit toolkit = new Toolkit();
        MemberConclusionAgentTool.install(toolkit, capture);

        ToolResultBlock first = call(toolkit, "已写出可运行的井字棋页面");
        ToolResultBlock second = call(toolkit, "又改了一句");
        assertEquals(ToolResultState.SUCCESS, first.getState());
        assertEquals(ToolResultState.SUCCESS, second.getState());
        assertEquals("已写出可运行的井字棋页面", capture.take().text());
        assertNull(capture.take(), "一条交卷只保留第一次合法结论");
    }

    @Test
    void blankIsRejected() {
        MemberConclusionCapture capture = new MemberConclusionCapture();
        Toolkit toolkit = new Toolkit();
        MemberConclusionAgentTool.install(toolkit, capture);

        ToolResultBlock result = call(toolkit, "  ");
        assertEquals(ToolResultState.ERROR, result.getState());
        assertNull(capture.take());
    }

    /**
     * 把实现要点整段塞进字段时不能截前半段放行，否则缺结论停等会被绕开。
     */
    @Test
    void draftIsNotClippedIntoAConclusion() {
        MemberConclusionCapture capture = new MemberConclusionCapture();
        Toolkit toolkit = new Toolkit();
        MemberConclusionAgentTool.install(toolkit, capture);

        String draft = "实现要点\n\n先画 3×3 棋盘。\n\n1. 轮流落子\n2. 判胜负";
        ToolResultBlock multiline = call(toolkit, draft);
        assertEquals(ToolResultState.ERROR, multiline.getState());
        assertNull(capture.take(), "含换行的正文不能变成结论");

        ToolResultBlock tooLong = call(toolkit, "已".repeat(MemberConclusion.MAX_LENGTH + 1));
        assertEquals(ToolResultState.ERROR, tooLong.getState());
        assertNull(capture.take(), "超长不能截成前 180 字放行");
    }

    /**
     * 落库摘要是 JSON。旧行摘要是截断正文时读出来必须是空，不能把正文第一句当成结论。
     */
    @Test
    void summaryJsonDoesNotReadClippedBody() {
        String json = MemberConclusionJson.summary("已写出可运行的井字棋页面");
        assertTrue(json.startsWith("{"));
        assertEquals("已写出可运行的井字棋页面", MemberConclusionJson.read(json));
        assertEquals("", MemberConclusionJson.read("已写出可运行的井字棋页面\n\n后面是完整稿"));
        assertEquals("", MemberConclusionJson.read(""));
        assertEquals("", MemberConclusionJson.summary("  "));
    }

    private static ToolResultBlock call(Toolkit toolkit, String conclusion) {
        AgentTool tool = toolkit.getTool(MemberConclusionAgentTool.TOOL);
        assertNotNull(tool);
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("conclusion", conclusion);
        return tool.callAsync(ToolCallParam.builder().input(input).build()).block();
    }
}
