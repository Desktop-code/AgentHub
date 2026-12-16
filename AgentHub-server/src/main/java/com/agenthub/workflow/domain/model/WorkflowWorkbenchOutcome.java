package com.agenthub.workflow.domain.model;

/**
 * 工作台触发一次工作流的结果。所属域：workflow 的 domain。
 *
 * <p>{@code reused=true} 表示本次<b>没有</b>新建 run：同一会话里这个工作流上一轮仍未结束
 * （RUNNING / WAITING_REPLY / PAUSED_HUMAN），按防重规则直接复用那条 run 的状态，
 * 由调用方给出「仍在进行 / 等待」提示。终态 run 不阻止重新发起。
 *
 * <p>{@code humanWaiting=true} 表示命中的那条 run 正停在人工审批：
 * 输入框里刚发来的这句话不是审批结果，本次<b>既不新建 run，也不送进这条运行</b>，
 * 调用方必须明确告诉用户「这句话还没有开始处理」，而不是把它当成已经执行过。
 *
 * @param run          当前 run（新发起的，或复用的那条；状态以库里读回的为准）
 * @param reused       true 表示命中了未结束 run，本次未新建
 * @param humanWaiting true 表示复用的那条正停在人工审批，这句话被挡下且没有执行
 */
public record WorkflowWorkbenchOutcome(WorkflowRun run, boolean reused, boolean humanWaiting) {

    /**
     * 兼容只关心「新建还是复用」的调用方：不涉及人工审批等待的场景。
     *
     * @param run    当前 run
     * @param reused true 表示命中了未结束 run
     */
    public WorkflowWorkbenchOutcome(WorkflowRun run, boolean reused) {
        this(run, reused, false);
    }
}
