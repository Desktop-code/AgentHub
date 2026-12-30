package com.agenthub.eval.infra;

import com.agenthub.common.error.BizException;
import com.agenthub.common.error.ErrorCode;
import com.agenthub.common.text.TextClip;
import com.agenthub.eval.domain.model.EvalArtifact;
import com.agenthub.eval.domain.model.EvalTrialRequest;
import com.agenthub.eval.domain.service.EvalHumanDecl;
import com.agenthub.eval.domain.service.WorkflowEvalPort;
import com.agenthub.runtime.domain.model.RunStatus;
import com.agenthub.workflow.api.dto.WorkflowRunTrialReq;
import com.agenthub.workflow.application.schedule.WorkflowHumanTaskAppService;
import com.agenthub.workflow.application.schedule.WorkflowRunAppService;
import com.agenthub.workflow.application.schedule.WorkflowTrialReplyAppService;
import com.agenthub.workflow.domain.enums.WorkflowRunStatus;
import com.agenthub.workflow.domain.model.WorkflowHumanTask;
import com.agenthub.workflow.domain.model.WorkflowNodeRun;
import com.agenthub.workflow.domain.model.WorkflowRun;
import com.agenthub.workflow.domain.model.WorkflowRunDetail;
import com.agenthub.workflow.domain.service.WorkflowOutcomeTexts;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 工作流评测出站实现。所属域：eval 的 infra。
 * <p>只调用现网入口：{@link WorkflowRunAppService#trial} 发起、
 * {@link WorkflowRunAppService#get} 读详情、
 * {@link WorkflowHumanTaskAppService#approve} / {@link WorkflowHumanTaskAppService#reject} 处理人工待办、
 * {@link WorkflowTrialReplyAppService#reply} 按 run 续跑等待回复。
 * 不另做引擎，不走工作台对话，不改直播回放。
 * <p>停在人工节点且用例没有声明处理方式时，产物标 pausedHuman，由 Runner 判失败。
 */
@Slf4j
@Component
public class WorkflowEvalPortImpl implements WorkflowEvalPort {

    /** 终答截断上限，与 Agent 评测一致 */
    private static final int FINAL_ANSWER_MAX = 4000;
    /** 轮询间隔：试跑与人工续跑都在后台推进 */
    static final long POLL_MS = 200L;
    /** 单条用例里人工 / 等待回复最多处理次数，防止声明错误时死循环 */
    static final int HANDLE_CAP = 8;

    private final WorkflowRunAppService workflowRuns;
    private final WorkflowHumanTaskAppService humanTasks;
    private final WorkflowTrialReplyAppService replies;
    private final EvalTraceArtifactReader traces;
    private final EvalWorkspaceFileReader files;
    private final ObjectMapper json;
    private final com.agenthub.eval.application.EvalRunFlight flight;

    /**
     * @param workflowRuns 现网工作流试跑入口
     * @param humanTasks   现网人工待办入口
     * @param replies      现网按 run 回复入口
     * @param traces       从调用追踪回填过程字段
     * @param files        从工作区清单回填留下的文件
     * @param json         JSON
     */
    public WorkflowEvalPortImpl(WorkflowRunAppService workflowRuns,
                                WorkflowHumanTaskAppService humanTasks,
                                WorkflowTrialReplyAppService replies,
                                EvalTraceArtifactReader traces,
                                EvalWorkspaceFileReader files,
                                ObjectMapper json,
                                com.agenthub.eval.application.EvalRunFlight flight) {
        this.workflowRuns = workflowRuns;
        this.humanTasks = humanTasks;
        this.replies = replies;
        this.traces = traces;
        this.files = files;
        this.json = json;
        this.flight = flight;
    }

    /**
     * {@inheritDoc}
     * <p>边界：没有工作流主键或输入为空则不发起运行。超时取消本次 run，抛业务异常由 Runner 收成 ERROR。
     */
    @Override
    public EvalArtifact runCase(EvalTrialRequest request) {
        if (request == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "评测试跑请求不能为空");
        }
        Long workflowId = request.getTargetId();
        if (workflowId == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "评测试跑请求缺少被测对象");
        }
        JsonNode input = buildInput(request);
        if (input == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "评测用例 message 不能为空");
        }

        WorkflowRunTrialReq trialReq = new WorkflowRunTrialReq();
        trialReq.setWorkflowId(workflowId);
        trialReq.setUseDefaultRelease(true);
        trialReq.setInput(input);
        // 现网试跑入口：落库后立即返回，引擎在后台继续
        WorkflowRunDetail started = workflowRuns.trial(trialReq);
        if (started == null || started.getRun() == null || started.getRun().getId() == null) {
            throw new BizException(ErrorCode.INTERNAL, "工作流试跑没有返回运行实例");
        }
        Long runId = started.getRun().getId();
        if (request.getEvalRunId() != null && flight != null) {
            flight.bind(request.getEvalRunId(), sessionKey(runId));
        }
        long timeoutMs = Math.max(1_000L, request.getTimeoutMs());
        long deadline = System.currentTimeMillis() + timeoutMs;
        try {
            WorkflowRunDetail detail = awaitSettled(runId, deadline);
            int handled = 0;
            while (isSuspended(detail) && handled++ < HANDLE_CAP) {
                if (!EvalHumanDecl.declared(request)) {
                    // 没有声明：停在这里，交给 Runner 判失败并写明停在人工节点
                    return toArtifact(detail, request, false);
                }
                applyDeclaration(detail, request);
                detail = awaitSettled(runId, deadline);
            }
            if (isSuspended(detail)) {
                return toArtifact(detail, request, false);
            }
            return toArtifact(detail, request, true);
        } catch (BizException ex) {
            safeCancel(runId);
            throw ex;
        } catch (RuntimeException ex) {
            safeCancel(runId);
            throw new BizException(ErrorCode.INTERNAL, "工作流评测失败：" + brief(ex));
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void cancelRun(Long workflowRunId) {
        safeCancel(workflowRunId);
    }

    /**
     * 等到运行离开 CREATED / RUNNING，或墙钟到期。
     */
    WorkflowRunDetail awaitSettled(Long runId, long deadline) {
        WorkflowRunDetail last = null;
        while (System.currentTimeMillis() <= deadline) {
            last = workflowRuns.get(runId);
            WorkflowRunStatus status = statusOf(last);
            if (status != null && status != WorkflowRunStatus.CREATED && status != WorkflowRunStatus.RUNNING) {
                return last;
            }
            sleepQuietly();
        }
        safeCancel(runId);
        throw new BizException(ErrorCode.BAD_REQUEST, "评测 case 超时：工作流运行 " + runId);
    }

    /**
     * 按用例声明继续：人工待办走 approve / reject；等待回复走选项标识或声明的回复。
     */
    private void applyDeclaration(WorkflowRunDetail detail, EvalTrialRequest request) {
        WorkflowRunStatus status = statusOf(detail);
        if (status == WorkflowRunStatus.PAUSED_HUMAN) {
            applyHumanTask(detail, request);
            return;
        }
        if (status == WorkflowRunStatus.WAITING_REPLY) {
            applyWaitingReply(detail, request);
        }
    }

    /**
     * 人工待办：动作标识只认 approve / reject。选项标识若写成这两值，同样按标识处理。
     */
    private void applyHumanTask(WorkflowRunDetail detail, EvalTrialRequest request) {
        WorkflowHumanTask task = firstOpenTask(detail);
        if (task == null || task.getId() == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "停在人工节点，但没有可处理的待办");
        }
        String action = EvalHumanDecl.actionOf(request);
        if ("reject".equals(action)) {
            humanTasks.reject(task.getId(), request.getHumanReply());
            return;
        }
        if ("approve".equals(action) || action == null || action.isBlank()) {
            // 只声明了选项但不是 reject 时，人工待办按通过继续；禁止在没有声明时走到这里
            if (!EvalHumanDecl.declared(request)) {
                throw new BizException(ErrorCode.BAD_REQUEST, "停在人工节点");
            }
            if (action != null && !action.isBlank() && !"approve".equals(action)
                    && request.getHumanAction() != null) {
                throw new BizException(ErrorCode.BAD_REQUEST, "人工节点处理方式只能是 approve 或 reject");
            }
            humanTasks.approve(task.getId(), request.getHumanReply());
            return;
        }
        throw new BizException(ErrorCode.BAD_REQUEST, "人工节点处理方式只能是 approve 或 reject");
    }

    /**
     * 等待回复：有选项标识时先按标识取服务端文案再回复；没有选项才用声明的回复正文。
     */
    private void applyWaitingReply(WorkflowRunDetail detail, EvalTrialRequest request) {
        Long runId = detail.getRun().getId();
        String optionId = request.getHumanOptionId();
        if (optionId != null && !optionId.isBlank()) {
            String label = workflowRuns.waitingOptionLabel(runId, optionId.trim()).orElse(null);
            if (label == null || label.isBlank()) {
                throw new BizException(ErrorCode.BAD_REQUEST, "人工节点选项标识不在本次给出的选项里：" + optionId);
            }
            replies.reply(runId, label);
            return;
        }
        String reply = request.getHumanReply();
        if (reply == null || reply.isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "停在人工节点，用例没有声明选项标识或回复");
        }
        replies.reply(runId, reply);
    }

    /**
     * 把本次运行的节点、终态、输出、文件和追踪收成评测产物。
     *
     * @param continued true 表示已经按声明处理过或本来就跑到了可判定状态
     */
    private EvalArtifact toArtifact(WorkflowRunDetail detail, EvalTrialRequest request, boolean continued) {
        WorkflowRun run = detail.getRun();
        EvalArtifact artifact = new EvalArtifact();
        artifact.setWorkflowRunId(run.getId());
        artifact.setSessionId(sessionKey(run.getId()));
        artifact.setTraceId(run.getTraceId());
        WorkflowRunStatus status = WorkflowRunStatus.parse(run.getStatus());
        boolean terminal = status != null && status.terminal();
        artifact.setReachedTerminal(terminal);
        boolean paused = !continued && isSuspended(detail);
        artifact.setPausedHuman(paused);
        artifact.setNodes(readNodes(detail.getNodeRuns()));
        artifact.setFinalAnswer(TextClip.trimmed(answerOf(run), FINAL_ANSWER_MAX));
        artifact.setErrorSummary(run.getErrorSummary());
        if (paused) {
            artifact.setStatus(run.getStatus());
            artifact.setErrorSummary("停在人工节点");
        } else if (status == WorkflowRunStatus.SUCCESS) {
            artifact.setStatus(RunStatus.SUCCESS.name());
        } else if (status != null) {
            artifact.setStatus(status.name());
            if (artifact.getErrorSummary() == null || artifact.getErrorSummary().isBlank()) {
                artifact.setErrorSummary(terminal ? "工作流未成功：" + status.name() : "工作流没到终态");
            }
        } else {
            artifact.setStatus(RunStatus.FAILED.name());
        }
        traces.fillByWorkflowRun(artifact, run.getId(), run.getTraceId());
        files.fillByWorkflowRun(artifact, run.getId());
        if ((artifact.getTraceId() == null || artifact.getTraceId().isBlank()) && run.getTraceId() != null) {
            artifact.setTraceId(run.getTraceId());
        }
        return artifact;
    }

    /**
     * 工作流试跑入参：用例 input 是对象时原样带上，缺 query 时用 message 补上。
     */
    JsonNode buildInput(EvalTrialRequest request) {
        ObjectNode input = json.createObjectNode();
        if (request.getWorkflowInput() != null && request.getWorkflowInput().isObject()) {
            input.setAll((ObjectNode) request.getWorkflowInput());
        }
        String message = request.getMessage();
        if (!input.has("query") && message != null && !message.isBlank() && !"（空用例）".equals(message)) {
            input.put("query", message.trim());
        }
        if (!input.has("query") || input.get("query").asText("").isBlank()) {
            if (message != null && !message.isBlank() && !"（空用例）".equals(message)) {
                input.put("query", message.trim());
            }
        }
        if (input.isEmpty() || !input.has("query") || input.get("query").asText("").isBlank()) {
            return null;
        }
        return input;
    }

    private List<EvalArtifact.NodeSummary> readNodes(List<WorkflowNodeRun> rows) {
        List<EvalArtifact.NodeSummary> list = new ArrayList<>();
        if (rows == null) {
            return list;
        }
        for (WorkflowNodeRun row : rows) {
            if (row == null) {
                continue;
            }
            // 没走到的 PENDING 节点不算「这次经过」
            if (row.getStatus() == null || "PENDING".equalsIgnoreCase(row.getStatus())) {
                continue;
            }
            EvalArtifact.NodeSummary one = new EvalArtifact.NodeSummary();
            one.setNodeId(row.getNodeId());
            one.setNodeCode(row.getNodeCode());
            one.setNodeType(row.getNodeType());
            one.setStatus(row.getStatus());
            list.add(one);
        }
        return list;
    }

    private String answerOf(WorkflowRun run) {
        String extracted = WorkflowOutcomeTexts.extractAnswer(run.getOutputJson(), json);
        if (extracted != null && !extracted.isBlank()) {
            return extracted;
        }
        return run.getOutputJson();
    }

    private static boolean isSuspended(WorkflowRunDetail detail) {
        WorkflowRunStatus status = statusOf(detail);
        return status != null && status.suspended();
    }

    private static WorkflowRunStatus statusOf(WorkflowRunDetail detail) {
        if (detail == null || detail.getRun() == null) {
            return null;
        }
        return WorkflowRunStatus.parse(detail.getRun().getStatus());
    }

    private static WorkflowHumanTask firstOpenTask(WorkflowRunDetail detail) {
        if (detail == null || detail.getOpenHumanTasks() == null) {
            return null;
        }
        for (WorkflowHumanTask task : detail.getOpenHumanTasks()) {
            if (task != null && task.getId() != null) {
                return task;
            }
        }
        return null;
    }

    /**
     * 评测结果上的会话键：工作流没有对话会话，用 wf-{runId} 对应这次运行，取消时也能认出来。
     */
    static String sessionKey(Long runId) {
        return runId == null ? null : "wf-" + runId;
    }

    /**
     * 从评测会话键还原工作流运行主键；不是工作流键时返回 null。
     */
    static Long parseRunId(String sessionId) {
        if (sessionId == null || !sessionId.startsWith("wf-")) {
            return null;
        }
        try {
            return Long.parseLong(sessionId.substring(3));
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private void safeCancel(Long runId) {
        if (runId == null) {
            return;
        }
        try {
            workflowRuns.cancel(runId);
        } catch (BizException ex) {
            log.info("评测取消工作流跳过 run={}：{}", runId, ex.getMessage());
        } catch (RuntimeException ex) {
            log.warn("评测取消工作流失败 run={}：{}", runId, ex.getMessage());
        }
    }

    private static void sleepQuietly() {
        try {
            Thread.sleep(POLL_MS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new BizException(ErrorCode.BAD_REQUEST, "评测试跑被中断");
        }
    }

    private static String brief(Throwable ex) {
        String message = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
        int cut = message.indexOf('\n');
        return cut > 0 ? message.substring(0, cut) : message;
    }
}
