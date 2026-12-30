package com.agenthub.eval.domain.service;

import com.agenthub.eval.domain.model.AssertionResult;
import com.agenthub.eval.domain.model.EvalArtifact;
import com.agenthub.obs.domain.model.ObsStatus;
import com.agenthub.obs.domain.model.ObsTrace;

import java.util.ArrayList;
import java.util.List;

/**
 * 线上通用检查。所属域：eval 的 domain。
 * <p>线上没有预设断言，只用：是否正常结束、有没有出错的工具步骤、有没有产物、耗时和调用次数。
 * 前两项是硬门禁；产物、耗时和次数只记录，不按某一句写死的文字判断对错。
 * 线程：无状态。
 */
public final class OnlineEvalChecks {

    private OnlineEvalChecks() {
    }

    /**
     * 对这一轮已经留下的追踪和产物做通用检查。
     *
     * @param trace    这次调用追踪，可空（按未正常结束处理）
     * @param artifact 从该追踪读出的产物，可空
     * @return 检查明细，顺序固定
     */
    public static List<AssertionResult> check(ObsTrace trace, EvalArtifact artifact) {
        List<AssertionResult> details = new ArrayList<>();
        details.add(finishedNormally(trace));
        details.add(EvalProcessChecks.noFailedProcess(artifact == null ? new EvalArtifact() : artifact, true));
        details.add(artifactPresent(artifact));
        details.add(latencyRecorded(trace, artifact));
        details.add(callCountsRecorded(trace, artifact));
        return details;
    }

    /**
     * 硬门禁是否全部通过。产物、耗时、次数不参与翻转。
     *
     * @param details 检查明细
     * @return true 表示硬检查都过
     */
    public static boolean hardPassed(List<AssertionResult> details) {
        if (details == null || details.isEmpty()) {
            return false;
        }
        for (AssertionResult one : details) {
            if (one != null && one.isBlocking() && !one.isOk()) {
                return false;
            }
        }
        return true;
    }

    /**
     * 收集硬检查失败原因，供汇总分布使用。
     *
     * @param details 检查明细
     * @return 失败原因；全过则为空列表
     */
    public static List<String> failReasons(List<AssertionResult> details) {
        List<String> reasons = new ArrayList<>();
        if (details == null) {
            return reasons;
        }
        for (AssertionResult one : details) {
            if (one != null && one.isBlocking() && !one.isOk()) {
                String message = one.getMessage() == null || one.getMessage().isBlank()
                        ? one.getType() : one.getMessage();
                reasons.add(message);
            }
        }
        return reasons;
    }

    private static AssertionResult finishedNormally(ObsTrace trace) {
        boolean ok = trace != null && trace.getStatus() == ObsStatus.OK;
        String actual = trace == null || trace.getStatus() == null ? "UNKNOWN" : trace.getStatus().name();
        return AssertionResult.of("finished_normally", true, ok,
                ok ? "这一轮正常结束" : "这一轮没有正常结束",
                "OK", actual);
    }

    private static AssertionResult artifactPresent(EvalArtifact artifact) {
        int files = artifact == null || artifact.getFiles() == null ? 0 : artifact.getFiles().size();
        boolean ok = files > 0;
        // 有没有产物只记录，不作为硬门禁：对话轮经常不落文件
        return AssertionResult.of("has_artifact", false, ok,
                ok ? "留下了产物" : "没有留下产物文件",
                "记录是否留下文件", "files=" + files);
    }

    private static AssertionResult latencyRecorded(ObsTrace trace, EvalArtifact artifact) {
        Integer latency = artifact != null && artifact.getLatencyMs() != null
                ? artifact.getLatencyMs()
                : (trace == null ? null : trace.getLatencyMs());
        boolean ok = latency != null;
        return AssertionResult.of("latency_recorded", false, ok,
                ok ? "已记录耗时" : "追踪里没有耗时",
                "记录耗时", latency == null ? "missing" : String.valueOf(latency));
    }

    private static AssertionResult callCountsRecorded(ObsTrace trace, EvalArtifact artifact) {
        Integer llm = artifact != null && artifact.getLlmCallCount() != null
                ? artifact.getLlmCallCount()
                : (trace == null ? null : trace.getLlmCallCount());
        Integer tool = artifact != null && artifact.getToolCallCount() != null
                ? artifact.getToolCallCount()
                : (trace == null ? null : trace.getToolCallCount());
        boolean ok = llm != null || tool != null;
        return AssertionResult.of("call_counts_recorded", false, ok,
                ok ? "已记录调用次数" : "追踪里没有调用次数",
                "记录模型/工具次数",
                "llm=" + (llm == null ? "missing" : llm) + ",tool=" + (tool == null ? "missing" : tool));
    }
}
