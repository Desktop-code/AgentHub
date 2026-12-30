package com.agenthub.runtime.application;

import com.agenthub.obs.domain.ObsTraceHolder;
import com.agenthub.obs.domain.ObsTraceScope;
import com.agenthub.obs.domain.TraceRecorder;
import com.agenthub.runtime.domain.service.OnlineTurnScoreHook;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * 对话收尾通知线上打分。所属域：runtime。
 * <p>挂钩抛错不得回写对话终态，也不得把异常抛回请求线程。
 */
class TrialObsHooksOnlineScoreTest {

    /** 每个用例结束都要清线程绑定，避免串到别的用例 */
    @AfterEach
    void clearBinding() {
        ObsTraceHolder.clear();
    }

    /**
     * 一轮请求收尾后通知打分；通知失败时 clear 仍正常结束。
     */
    @Test
    void clearNotifiesScoreAndSwallowsHookError() {
        TraceRecorder recorder = mock(TraceRecorder.class);
        OnlineTurnScoreHook hook = mock(OnlineTurnScoreHook.class);
        doThrow(new IllegalStateException("score down")).when(hook).onTurnFinished("t-online");
        ObsTraceScope scope = new ObsTraceScope("t-online", recorder, 1, 0);
        ObsTraceHolder.bind(scope);

        TrialObsHooks hooks = new TrialObsHooks(recorder, hook);
        assertDoesNotThrow(hooks::clear);
        verify(hook).onTurnFinished("t-online");
        assertNull(ObsTraceHolder.current());
    }

    /**
     * 取消会话时补通知；通知失败也不抛回取消路径。
     */
    @Test
    void cancelNotifiesScoreAndSwallowsHookError() {
        TraceRecorder recorder = mock(TraceRecorder.class);
        OnlineTurnScoreHook hook = mock(OnlineTurnScoreHook.class);
        doThrow(new IllegalStateException("score down")).when(hook).onSessionCancelled(9L);

        TrialObsHooks hooks = new TrialObsHooks(recorder, hook);
        assertDoesNotThrow(() -> hooks.cancel(9L));
        verify(recorder).cancelSession(9L, "已取消");
        verify(hook).onSessionCancelled(9L);
    }
}
