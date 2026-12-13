package com.agenthub.obs.application;

import com.agenthub.obs.domain.ObsTraceScope;
import com.agenthub.obs.domain.model.ObsSpan;
import com.agenthub.obs.domain.model.ObsStatus;
import com.agenthub.obs.domain.model.ObsTrace;
import com.agenthub.obs.domain.repository.ObsSpanRepository;
import com.agenthub.obs.domain.repository.ObsTraceRepository;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 停等续跑的 trace 衔接窄测。所属域：obs。
 *
 * <p>锁住：同一个对话里点选项卡 / 回答询问续跑，步骤接回原来那条 trace（不新开一条链路），
 * 停等时已收口的那条要被重新打开；行不存在或没有 traceId 时才由调用方新开。
 */
class TraceRecorderResumeConsoleTest {

    /**
     * 停等时已按本轮收口的 trace：重开后返回可继续发号的范围。
     *
     * <p>seq 接在库里最大值之后，串行步号也接在最大整数步之后，续跑的步骤不会与历史步骤重号。
     */
    @Test
    void reopensFinishedTraceAndContinuesSequence() {
        ObsTraceRepository traces = mock(ObsTraceRepository.class);
        ObsSpanRepository spans = mock(ObsSpanRepository.class);
        when(traces.findByTraceId("t-1")).thenReturn(Optional.of(trace("t-1", ObsStatus.OK)));
        when(spans.listByTraceId("t-1")).thenReturn(List.of(span(3, "2"), span(7, "3")));

        ObsTraceScope scope = new TraceRecorderAppService(traces, spans).resumeConsole("t-1").orElseThrow();

        assertEquals("t-1", scope.traceId());
        assertEquals(8, scope.allocateSeq());
        assertEquals("4", scope.allocateStepNo(null, null, false));
        // 已收口的行必须被拉回 RUNNING，否则续写的步骤会挂在一个终态链路上
        verify(traces).reopen("t-1");
    }

    /**
     * 仍在运行的行不需要重开：直接续号，避免无谓写库。
     */
    @Test
    void keepsRunningTraceWithoutReopen() {
        ObsTraceRepository traces = mock(ObsTraceRepository.class);
        ObsSpanRepository spans = mock(ObsSpanRepository.class);
        when(traces.findByTraceId("t-2")).thenReturn(Optional.of(trace("t-2", ObsStatus.RUNNING)));
        when(spans.listByTraceId("t-2")).thenReturn(List.of());

        ObsTraceScope scope = new TraceRecorderAppService(traces, spans).resumeConsole("t-2").orElseThrow();

        assertEquals(1, scope.allocateSeq());
        verify(traces, never()).reopen("t-2");
    }

    /**
     * 行不存在（老等待行没记 traceId、或链路已被清理）时不续跑，由调用方按原口径新开一条。
     */
    @Test
    void returnsEmptyWhenTraceMissing() {
        ObsTraceRepository traces = mock(ObsTraceRepository.class);
        ObsSpanRepository spans = mock(ObsSpanRepository.class);
        when(traces.findByTraceId("t-3")).thenReturn(Optional.empty());

        Optional<ObsTraceScope> scope = new TraceRecorderAppService(traces, spans).resumeConsole("t-3");

        assertTrue(scope.isEmpty());
        verify(traces, never()).reopen("t-3");
    }

    /**
     * @param traceId 业务 traceId
     * @param status  当前状态
     * @return 只填续跑判定用得上的字段
     */
    private static ObsTrace trace(String traceId, ObsStatus status) {
        ObsTrace trace = new ObsTrace();
        trace.setTraceId(traceId);
        trace.setStatus(status);
        return trace;
    }

    /**
     * @param seq    事件序号
     * @param stepNo 串行步号
     * @return 只填发号判定用得上的字段
     */
    private static ObsSpan span(int seq, String stepNo) {
        ObsSpan span = new ObsSpan();
        span.setSeq(seq);
        span.setStepNo(stepNo);
        return span;
    }
}
