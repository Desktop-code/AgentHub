package com.agenthub.runtime.application;

import com.agenthub.obs.domain.ObsTraceHolder;
import com.agenthub.obs.domain.ObsTraceScope;
import com.agenthub.obs.domain.TraceRecorder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 停等续跑的调用追踪挂钩窄测。所属域：runtime（application）。
 *
 * <p>锁住：续跑命中时把原来那条 trace 绑回当前线程，续跑步骤因此接在同一条链路上；
 * 没有 traceId（老等待行）时不碰 recorder，由调用方按原口径新开一条。
 */
class TrialObsHooksResumeTest {

    /** 每个用例结束都要清线程绑定，避免串到别的用例 */
    @AfterEach
    void clearBinding() {
        ObsTraceHolder.clear();
    }

    /**
     * 命中可续的 trace：返回同一个 scope 并绑到当前线程。
     */
    @Test
    void bindsResumedScopeToCurrentThread() {
        TraceRecorder recorder = mock(TraceRecorder.class);
        ObsTraceScope scope = new ObsTraceScope("t-9", recorder, 12, 3);
        when(recorder.resumeConsole("t-9")).thenReturn(Optional.of(scope));

        ObsTraceScope resumed = new TrialObsHooks(recorder).resume("t-9");

        assertSame(scope, resumed);
        // 绑上之后，本轮后续的步骤都会写进这条 trace，而不是新开的另一条
        assertSame(scope, ObsTraceHolder.current());
    }

    /**
     * 没有 traceId：不续跑，也不该白问一次 recorder。
     */
    @Test
    void ignoresBlankTraceId() {
        TraceRecorder recorder = mock(TraceRecorder.class);

        assertNull(new TrialObsHooks(recorder).resume("  "));
        verify(recorder, never()).resumeConsole("  ");
        assertNull(ObsTraceHolder.current());
    }

    /**
     * 链路已不可续（行被清理）：按空返回，调用方会新开一条，步骤不会丢。
     */
    @Test
    void returnsNullWhenTraceCannotBeResumed() {
        TraceRecorder recorder = mock(TraceRecorder.class);
        when(recorder.resumeConsole("t-404")).thenReturn(Optional.empty());

        assertNull(new TrialObsHooks(recorder).resume("t-404"));
        assertNull(ObsTraceHolder.current());
    }

    /**
     * 续跑范围暴露给调用方的 traceId 与历史发号都能对上（防止续写重号）。
     */
    @Test
    void resumedScopeContinuesNumbering() {
        TraceRecorder recorder = mock(TraceRecorder.class);
        ObsTraceScope scope = new ObsTraceScope("t-9", recorder, 12, 3);
        when(recorder.resumeConsole("t-9")).thenReturn(Optional.of(scope));

        ObsTraceScope resumed = new TrialObsHooks(recorder).resume("t-9");

        assertEquals("t-9", resumed.traceId());
        assertEquals(13, resumed.allocateSeq());
        assertEquals("4", resumed.allocateStepNo(null, null, false));
    }
}
