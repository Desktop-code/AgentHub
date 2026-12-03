package com.agenthub.runtime.infra.agentscope;

import com.agenthub.runtime.domain.model.EventType;
import com.agenthub.runtime.domain.model.TrialTrace;
import com.agenthub.runtime.domain.model.TrialTurn;
import com.agenthub.runtime.domain.service.TrialProgress;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.ThinkingBlockDeltaEvent;
import io.agentscope.core.event.ToolCallDeltaEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.message.ToolResultState;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AgentScope 事件映射。正文增量不能当成思考。
 */
class TrialEventCollectorTest {

    /**
     * ThinkingBlock 才写 reasoning，工具结果单独成步。
     */
    @Test
    void mapsThinkingAndTool() {
        List<AgentEvent> events = List.of(
                new ThinkingBlockDeltaEvent("r1", "thinking", "先查天气"),
                new ToolCallStartEvent("r1", "call-1", "weather"),
                new ToolCallDeltaEvent("r1", "call-1", "weather", "{\"city\":\"北京\"}"),
                new ToolResultTextDeltaEvent("r1", "call-1", "weather", "晴"),
                new ToolResultEndEvent("r1", "call-1", "weather", ToolResultState.SUCCESS),
                new TextBlockDeltaEvent("r1", "text", "# 今天晴")
        );
        TrialTurn turn = TrialEventCollector.collect(events);
        assertEquals("# 今天晴", turn.getAssistantText());
        assertTrue(TrialEventCollector.hasReasoning(turn.getTraces()));
        assertEquals(EventType.REASONING, turn.getTraces().get(0).getType());
        assertEquals("先查天气", turn.getTraces().get(0).getContent());
        TrialTrace tool = turn.getTraces().get(1);
        assertEquals("weather", tool.getName());
        assertTrue(tool.isSuccess());
        assertTrue(tool.getArguments().contains("北京"));
        assertEquals("晴", tool.getContent());
    }

    /**
     * 工具前的正文是中途说明：带工具的轮次先压住，真出现工具就整段进思考。
     * 这段从头到尾不进正文，因此没有「闪一截又消失」，也就没有撤回。
     */
    @Test
    void narrationBeforeToolIsNotTheFinalAnswer() {
        List<String> captured = new ArrayList<>();
        TrialProgress progress = new TrialProgress() {
            @Override
            public void phase(String phase) {
            }

            @Override
            public void route(String summary) {
            }

            @Override
            public void reasoning(String delta) {
                captured.add("reasoning:" + delta);
            }

            @Override
            public void tool(String name, String arguments, String result, boolean success) {
            }

            @Override
            public void assistant(String delta) {
                captured.add("assistant:" + delta);
            }

            @Override
            public void assistantRetracted(String text) {
                captured.add("retract:" + text);
            }
        };
        TrialEventCollector collector = new TrialEventCollector(progress, null, true);
        collector.accept(new TextBlockDeltaEvent("r3", "text", "改去官网"));
        // 还没确认是终答：一个字都不进正文，用户看不到闪现
        assertEquals(List.of(), captured);
        collector.accept(new ToolCallStartEvent("r3", "call-1", "browserUse"));
        // 真开始调工具：这段整段进思考
        assertEquals(List.of("reasoning:改去官网"), captured);
        collector.accept(new ToolResultEndEvent("r3", "call-1", "browserUse", ToolResultState.SUCCESS));
        collector.accept(new TextBlockDeltaEvent("r3", "text", "预约已开放"));
        // 工具之后同样先压一拍；确认没有后续工具，收尾时按真实增量放出
        assertEquals(List.of("reasoning:改去官网"), captured);
        TrialTurn turn = collector.finish();
        assertEquals("预约已开放", turn.getAssistantText());
        assertEquals(List.of("reasoning:改去官网", "assistant:预约已开放"), captured);
        assertEquals("改去官网", turn.getTraces().get(0).getContent());
        assertEquals(EventType.REASONING, turn.getTraces().get(0).getType());
    }

    /**
     * 工具之间又冒出一段说明：同样先进思考，不在正文里闪一截再撤回。
     */
    @Test
    void narrationBetweenToolsGoesToReasoning() {
        List<String> captured = streamingProgress();
        TrialEventCollector collector = new TrialEventCollector(uncheckedProgress(captured), null, true);
        collector.accept(new ToolCallStartEvent("r6", "c1", "readFile"));
        collector.accept(new ToolResultEndEvent("r6", "c1", "readFile", ToolResultState.SUCCESS));
        collector.accept(new TextBlockDeltaEvent("r6", "text", "再看一下配置"));
        collector.accept(new ToolCallStartEvent("r6", "c2", "readFile"));
        collector.accept(new ToolResultEndEvent("r6", "c2", "readFile", ToolResultState.SUCCESS));
        collector.accept(new TextBlockDeltaEvent("r6", "text", "写好了"));
        TrialTurn turn = collector.finish();

        assertEquals(List.of("reasoning:再看一下配置", "assistant:写好了"), captured);
        assertEquals("写好了", turn.getAssistantText());
    }

    /**
     * 工具之后的长终答一旦超过压字上限就按真实增量连续放出，不能整段攒到收尾。
     */
    @Test
    void finalAnswerAfterToolStreamsPerDelta() {
        List<String> assistants = new ArrayList<>();
        TrialProgress progress = new TrialProgress() {
            @Override
            public void phase(String phase) {
            }

            @Override
            public void route(String summary) {
            }

            @Override
            public void reasoning(String delta) {
            }

            @Override
            public void tool(String name, String arguments, String result, boolean success) {
            }

            @Override
            public void assistant(String delta) {
                assistants.add(delta);
            }
        };
        TrialEventCollector collector = new TrialEventCollector(progress, null, true);
        collector.accept(new ToolCallStartEvent("r5", "call-1", "writeFile"));
        collector.accept(new ToolResultEndEvent("r5", "call-1", "writeFile", ToolResultState.SUCCESS));
        String first = "五子棋已生成，包含人人对战、人机对战和本地存档，".repeat(6);
        collector.accept(new TextBlockDeltaEvent("r5", "text", first));
        collector.accept(new TextBlockDeltaEvent("r5", "text", "打开页面即可运行。"));
        // 超过压字上限后，第一条与后续增量都已经到页面了（真实 delta，不是假打字）
        assertEquals(List.of(first, "打开页面即可运行。"), assistants);
        TrialTurn turn = collector.finish();
        assertEquals(first + "打开页面即可运行。", turn.getAssistantText());
        // 收尾不能把同一段再整段补一次
        assertEquals(List.of(first, "打开页面即可运行。"), assistants);
    }

    /**
     * 短终答压到收尾才定性：仍然按真实增量依次放出，不会丢字，也不会被当成推理。
     */
    @Test
    void shortFinalAnswerIsStillStreamedAtSettle() {
        List<String> captured = streamingProgress();
        TrialEventCollector collector = new TrialEventCollector(uncheckedProgress(captured), null, true);
        collector.accept(new ToolCallStartEvent("r7", "c1", "writeFile"));
        collector.accept(new ToolResultEndEvent("r7", "c1", "writeFile", ToolResultState.SUCCESS));
        collector.accept(new TextBlockDeltaEvent("r7", "text", "写好了"));
        TrialTurn turn = collector.finish();
        assertEquals("写好了", turn.getAssistantText());
        assertEquals(List.of("assistant:写好了"), captured);
    }

    /**
     * 写文件后终答又贴整份源码：摘掉回显，只留交付说明；已推过的原文用精确撤回。
     */
    @Test
    void echoedSourceIsStrippedFromFinalAnswer() {
        List<String> captured = streamingProgress();
        TrialEventCollector collector = new TrialEventCollector(uncheckedProgress(captured), null, true);
        collector.watchGeneratedFiles(() -> 1);
        collector.accept(new ToolCallStartEvent("r8", "c1", "writeFile"));
        collector.accept(new ToolResultEndEvent("r8", "c1", "writeFile", ToolResultState.SUCCESS));
        String body = "<div id=\"app\">" + "游戏".repeat(300) + "</div>";
        collector.accept(new TextBlockDeltaEvent("r8", "text", "已写入 index.html。\n\n源码：\n```html\n" + body + "\n```"));
        TrialTurn turn = collector.finish();
        // 终答只剩交付说明与落地提示，不再带整份源码
        assertTrue(turn.getAssistantText().startsWith("已写入 index.html。"));
        assertTrue(turn.getAssistantText().contains("正文不再重复"));
        assertFalse(turn.getAssistantText().contains("id=\"app\""));
        // 已推过的原文后缀被精确撤回，前端不会留下半份源码
        assertTrue(captured.stream().anyMatch((item) -> item.startsWith("retract:") && item.contains("id=\"app\"")));
    }

    /**
     * 本轮没写文件时不摘代码块：用户要的就是这份示例代码。
     */
    @Test
    void codeBlockIsKeptWhenNoFileWritten() {
        TrialEventCollector collector = new TrialEventCollector();
        String body = "<div>" + "示例".repeat(300) + "</div>";
        collector.accept(new TextBlockDeltaEvent("r9", "text", "示例：\n```html\n" + body + "\n```"));
        TrialTurn turn = collector.finish();
        assertTrue(turn.getAssistantText().contains(body));
    }

    /**
     * 直播收集列表占位。
     *
     * @return 空列表，配合 {@link #uncheckedProgress(List)} 使用
     */
    private static List<String> streamingProgress() {
        return new ArrayList<>();
    }

    /**
     * 直播事件收集器（正文 / 思考 / 撤回）。
     *
     * @param captured 收集列表
     * @return 记录各类增量的事件端口
     */
    private static TrialProgress uncheckedProgress(List<String> captured) {
        return new TrialProgress() {
            @Override
            public void phase(String phase) {
            }

            @Override
            public void route(String summary) {
            }

            @Override
            public void reasoning(String delta) {
                captured.add("reasoning:" + delta);
            }

            @Override
            public void tool(String name, String arguments, String result, boolean success) {
            }

            @Override
            public void assistant(String delta) {
                captured.add("assistant:" + delta);
            }

            @Override
            public void assistantRetracted(String text) {
                captured.add("retract:" + text);
            }
        };
    }

    /**
     * 撞限收尾时，还没跟工具的那段正文留在推理里，不再变成终答。
     */
    @Test
    void pendingNarrationStaysReasoningWhenRoundsHit() {
        TrialEventCollector collector = new TrialEventCollector();
        collector.accept(new TextBlockDeltaEvent("r4", "text", "碰到验证码"));
        collector.keepPendingAsReasoning();
        TrialTurn turn = collector.finish();
        assertEquals("", turn.getAssistantText());
        assertEquals("碰到验证码", turn.getTraces().get(0).getContent());
        assertEquals(EventType.REASONING, turn.getTraces().get(0).getType());
    }

    /**
     * 只有助手正文时不造 reasoning。
     */
    @Test
    void textAloneIsNotReasoning() {
        TrialTurn turn = TrialEventCollector.collect(List.of(
                new TextBlockDeltaEvent("r2", "text", "直接回答")
        ));
        assertEquals("直接回答", turn.getAssistantText());
        assertFalse(TrialEventCollector.hasReasoning(turn.getTraces()));
    }
}
