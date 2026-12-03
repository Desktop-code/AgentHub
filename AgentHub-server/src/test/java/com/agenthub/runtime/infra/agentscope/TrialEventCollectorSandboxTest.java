package com.agenthub.runtime.infra.agentscope;

import com.agenthub.runtime.domain.model.TrialTrace;
import com.agenthub.runtime.domain.model.TrialTurn;
import com.agenthub.runtime.domain.service.TrialProgress;
import com.agenthub.runtime.domain.service.sandbox.SandboxCallMarker;
import com.agenthub.runtime.domain.service.sandbox.SandboxCallSignals;
import com.agenthub.runtime.domain.service.sandbox.SandboxMode;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.message.ToolResultState;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 工具调用容器标记在事件采集层的单测。所属域：runtime 的 infra 测试。
 *
 * <p>用真实引擎事件对象模拟一次工具结束，不启动 Agent、不调模型、不连库：
 * <ol>
 *   <li>有容器信号：progress 收到的结果带标记，trace 记录 CONTAINER；</li>
 *   <li>无容器信号：结果不带标记，trace 为 null；</li>
 *   <li>同一轮中途降级：先完成的容器调用保留标记，后续目录调用不标；</li>
 *   <li>未采集（旧数据）：不凭空补标记。</li>
 * </ol>
 */
class TrialEventCollectorSandboxTest {

    private static final String TOOL = "workspaceWriteFile";

    @Test
    void containerCallMarksProgressAndTrace() {
        RecordingProgress progress = new RecordingProgress();
        SandboxCallSignals signals = new SandboxCallSignals();
        signals.recordContainer("call-c");
        TrialEventCollector collector = new TrialEventCollector(progress, null, true, signals);

        emit(collector, "call-c", "写入完成");

        assertEquals(1, progress.results.size());
        assertEquals(SandboxCallMarker.mark("写入完成"), progress.results.get(0));
        TrialTurn turn = collector.finish();
        TrialTrace trace = toolTrace(turn);
        assertEquals(SandboxMode.CONTAINER, trace.getSandboxMode());
    }

    @Test
    void directoryCallDoesNotMark() {
        RecordingProgress progress = new RecordingProgress();
        SandboxCallSignals signals = new SandboxCallSignals();
        TrialEventCollector collector = new TrialEventCollector(progress, null, true, signals);

        emit(collector, "call-d", "写入完成");

        assertEquals("写入完成", progress.results.get(0));
        TrialTrace trace = toolTrace(collector.finish());
        assertNull(trace.getSandboxMode());
    }

    @Test
    void midRoundDowngradeKeepsCompletedContainerMark() {
        RecordingProgress progress = new RecordingProgress();
        SandboxCallSignals signals = new SandboxCallSignals();
        signals.recordContainer("call-1");
        TrialEventCollector collector = new TrialEventCollector(progress, null, true, signals);

        // 第一条容器成功；第二条已降级为目录，没有信号
        emit(collector, "call-1", "容器写");
        emit(collector, "call-2", "目录写");

        assertEquals(SandboxCallMarker.mark("容器写"), progress.results.get(0));
        assertEquals("目录写", progress.results.get(1));

        List<TrialTrace> traces = collector.finish().getTraces();
        assertEquals(2, traces.size());
        assertEquals(SandboxMode.CONTAINER, traces.get(0).getSandboxMode());
        assertNull(traces.get(1).getSandboxMode());
    }

    @Test
    void legacyCollectorWithoutSignalsNeverBackfills() {
        RecordingProgress progress = new RecordingProgress();
        TrialEventCollector collector = new TrialEventCollector(progress, null, true);

        emit(collector, "call-old", "旧回放结果");

        assertEquals("旧回放结果", progress.results.get(0));
        assertFalse(progress.results.get(0).contains(SandboxCallMarker.CONTAINER));
        assertNull(toolTrace(collector.finish()).getSandboxMode());
    }

    // ---------------- 夹具 ----------------

    /** 先发结果增量再发结束事件，与引擎真实顺序一致。 */
    private static void emit(TrialEventCollector collector, String callId, String body) {
        collector.accept(new ToolResultTextDeltaEvent(null, callId, TOOL, body));
        collector.accept(new ToolResultEndEvent(null, callId, TOOL, ToolResultState.SUCCESS));
    }

    private static TrialTrace toolTrace(TrialTurn turn) {
        assertTrue(turn.getTraces() != null && !turn.getTraces().isEmpty());
        return turn.getTraces().get(0);
    }

    /** 只收工具结果的 progress 替身。 */
    private static final class RecordingProgress implements TrialProgress {
        private final List<String> results = new ArrayList<>();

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
            results.add(result);
        }

        @Override
        public void assistant(String delta) {
        }
    }
}
