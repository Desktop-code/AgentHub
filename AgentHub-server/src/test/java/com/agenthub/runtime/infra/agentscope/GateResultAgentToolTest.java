package com.agenthub.runtime.infra.agentscope;

import com.agenthub.runtime.domain.model.GateResultCapture;
import com.agenthub.runtime.domain.model.MaGateResult;
import com.agenthub.runtime.domain.service.InternalToolNames;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 闸门结构化结论工具。所属域：runtime 的 infra。
 *
 * <p>检查角色只通过这个工具交结论，平台直接读取，不解析检查正文。
 * 测试重点：结论三种取值、FAIL 必须带缺口、只保留第一条、全程静音。
 */
class GateResultAgentToolTest {

    @Test
    void installRegistersQuietTool() {
        GateResultCapture capture = new GateResultCapture();
        Toolkit toolkit = new Toolkit();

        assertSame(toolkit, GateResultAgentTool.install(toolkit, capture));
        assertNotNull(toolkit.getTool(GateResultAgentTool.TOOL));
        assertTrue(InternalToolNames.isQuiet(GateResultAgentTool.TOOL), "闸门结论调用不得出现在时间线");
        assertEquals(GateResultAgentTool.TOOL, InternalToolNames.GATE_RESULT);
        assertNull(GateResultAgentTool.install(null, capture));
        assertSame(toolkit, GateResultAgentTool.install(toolkit, null), "没有采集槽时不得注册工具");
    }

    @Test
    void passLandsInCapture() {
        GateResultCapture capture = new GateResultCapture();
        Toolkit toolkit = new Toolkit();
        GateResultAgentTool.install(toolkit, capture);

        ToolResultBlock result = call(toolkit, input("PASS", List.of(), "验收通过"));
        assertEquals(ToolResultState.SUCCESS, result.getState());
        MaGateResult taken = capture.take();
        assertNotNull(taken);
        assertTrue(taken.passed());
        assertFalse(taken.needsUser());
        assertEquals("通过：验收通过", taken.displayLine());
        // 只消费一次：复检不能误读上一轮
        assertNull(capture.take());
    }

    /**
     * 通过却没写原因：工具拒绝，采集槽保持空，不能靠正文凑。
     */
    @Test
    void passWithoutReasonIsRejected() {
        GateResultCapture capture = new GateResultCapture();
        Toolkit toolkit = new Toolkit();
        GateResultAgentTool.install(toolkit, capture);

        ToolResultBlock result = call(toolkit, input("PASS", List.of(), "  "));
        assertEquals(ToolResultState.ERROR, result.getState());
        assertNull(capture.take());
    }

    @Test
    void failKeepsUnmetItems() {
        GateResultCapture capture = new GateResultCapture();
        Toolkit toolkit = new Toolkit();
        GateResultAgentTool.install(toolkit, capture);

        ToolResultBlock result = call(toolkit, input("FAIL",
                List.of("棋盘不是 3×3", "没有平局判定"), "两项缺失"));
        assertEquals(ToolResultState.SUCCESS, result.getState());
        MaGateResult taken = capture.take();
        assertNotNull(taken);
        assertTrue(taken.failedWithUnmet());
        assertEquals(2, taken.unmet().size());
        assertEquals("棋盘不是 3×3", taken.unmet().get(0));
    }

    @Test
    void needUserKeepsReason() {
        GateResultCapture capture = new GateResultCapture();
        Toolkit toolkit = new Toolkit();
        GateResultAgentTool.install(toolkit, capture);

        ToolResultBlock result = call(toolkit, input("NEED_USER", List.of(),
                "用户说的再来一局是重开还是撤销？"));
        assertEquals(ToolResultState.SUCCESS, result.getState());
        MaGateResult taken = capture.take();
        assertNotNull(taken);
        assertTrue(taken.needsUser());
        assertTrue(taken.reason().contains("再来一局"));
    }

    @Test
    void failWithoutUnmetIsRejected() {
        GateResultCapture capture = new GateResultCapture();
        Toolkit toolkit = new Toolkit();
        GateResultAgentTool.install(toolkit, capture);

        ToolResultBlock result = call(toolkit, input("FAIL", List.of(), "就是不行"));
        assertEquals(ToolResultState.ERROR, result.getState());
        assertNull(capture.take(), "没有可核对的缺口就不能当成不通过结论落槽");
    }

    @Test
    void unknownVerdictIsRejected() {
        GateResultCapture capture = new GateResultCapture();
        Toolkit toolkit = new Toolkit();
        GateResultAgentTool.install(toolkit, capture);

        ToolResultBlock result = call(toolkit, input("MAYBE", List.of(), ""));
        assertEquals(ToolResultState.ERROR, result.getState());
        assertNull(capture.take());
    }

    @Test
    void firstVerdictWins() {
        GateResultCapture capture = new GateResultCapture();
        Toolkit toolkit = new Toolkit();
        GateResultAgentTool.install(toolkit, capture);

        call(toolkit, input("FAIL", List.of("缺棋盘"), "不通过"));
        call(toolkit, input("PASS", List.of(), "又觉得行了"));
        MaGateResult taken = capture.take();
        assertNotNull(taken);
        assertTrue(taken.failedWithUnmet(), "重复调用不得覆盖第一次判定");
    }

    private static Map<String, Object> input(String verdict, List<String> unmet, String reason) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("verdict", verdict);
        body.put("unmet", unmet);
        body.put("reason", reason);
        return body;
    }

    private static ToolResultBlock call(Toolkit toolkit, Map<String, Object> input) {
        AgentTool tool = toolkit.getTool(GateResultAgentTool.TOOL);
        assertNotNull(tool);
        ToolCallParam param = ToolCallParam.builder().input(input).build();
        return tool.callAsync(param).block();
    }

    private static String outputText(ToolResultBlock result) {
        if (result == null || result.getOutput() == null) {
            return "";
        }
        StringBuilder text = new StringBuilder();
        result.getOutput().forEach(block -> {
            if (block instanceof TextBlock textBlock) {
                text.append(textBlock.getText()).append(' ');
            }
        });
        return text.toString();
    }
}
