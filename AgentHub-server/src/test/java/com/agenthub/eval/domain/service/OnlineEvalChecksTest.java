package com.agenthub.eval.domain.service;

import com.agenthub.eval.domain.model.AssertionResult;
import com.agenthub.eval.domain.model.EvalArtifact;
import com.agenthub.obs.domain.model.ObsStatus;
import com.agenthub.obs.domain.model.ObsTrace;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 线上通用检查。所属域：eval。
 * <p>硬门禁只看是否正常结束、有没有出错的工具步骤；产物、耗时、次数不翻转结论。
 */
class OnlineEvalChecksTest {

    /**
     * 正常结束且没有失败步骤时硬检查通过；没有产物文件也不把结论打成失败。
     */
    @Test
    void missingArtifactDoesNotFlipHardPass() {
        ObsTrace trace = okTrace();
        EvalArtifact artifact = new EvalArtifact();
        artifact.setLatencyMs(12);
        artifact.setLlmCallCount(1);
        artifact.setToolCallCount(0);

        List<AssertionResult> details = OnlineEvalChecks.check(trace, artifact);
        assertTrue(OnlineEvalChecks.hardPassed(details));
        assertTrue(OnlineEvalChecks.failReasons(details).isEmpty());
        assertEquals("has_artifact", details.get(2).getType());
        assertFalse(details.get(2).isBlocking());
        assertFalse(details.get(2).isOk());
    }

    /**
     * 追踪失败或工具步骤失败时硬检查不过，并留下失败原因。
     */
    @Test
    void failedTraceOrToolIsHardFail() {
        ObsTrace trace = okTrace();
        trace.setStatus(ObsStatus.ERROR);
        EvalArtifact artifact = new EvalArtifact();
        EvalArtifact.ToolCallSummary tool = new EvalArtifact.ToolCallSummary();
        tool.setName("search");
        tool.setSuccess(false);
        artifact.getToolCalls().add(tool);

        List<AssertionResult> details = OnlineEvalChecks.check(trace, artifact);
        assertFalse(OnlineEvalChecks.hardPassed(details));
        assertFalse(OnlineEvalChecks.failReasons(details).isEmpty());
    }

    private static ObsTrace okTrace() {
        ObsTrace trace = new ObsTrace();
        trace.setTraceId("t-ok");
        trace.setStatus(ObsStatus.OK);
        trace.setLatencyMs(12);
        trace.setLlmCallCount(1);
        trace.setToolCallCount(0);
        return trace;
    }
}
