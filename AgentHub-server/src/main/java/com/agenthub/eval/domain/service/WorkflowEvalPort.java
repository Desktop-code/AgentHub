package com.agenthub.eval.domain.service;

import com.agenthub.eval.domain.model.EvalArtifact;
import com.agenthub.eval.domain.model.EvalTrialRequest;

/**
 * 评测侧调用现网工作流运行的出站口。所属域：eval 的 domain。
 * <p>实现必须走 {@code WorkflowRunAppService#trial} 与既有人工待办 / 按 run 回复入口，
 * 禁止另做一套工作流引擎。
 * <p>线程：实现可阻塞到本次运行终态或停在未声明的人工节点。
 */
public interface WorkflowEvalPort {

    /**
     * 按现网试跑入口执行一条工作流用例，并抽出节点、终态、输出、文件与追踪。
     *
     * @param request 评测请求，须带工作流主键与输入
     * @return 产物摘要
     */
    EvalArtifact runCase(EvalTrialRequest request);

    /**
     * 取消这次评测拉起的工作流运行。已终态时实现可吞掉冲突。
     *
     * @param workflowRunId 工作流运行主键
     */
    void cancelRun(Long workflowRunId);
}
