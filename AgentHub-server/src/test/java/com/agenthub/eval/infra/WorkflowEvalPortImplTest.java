package com.agenthub.eval.infra;

import com.agenthub.eval.application.EvalRunFlight;
import com.agenthub.eval.domain.model.EvalArtifact;
import com.agenthub.eval.domain.model.EvalTrialRequest;
import com.agenthub.workflow.application.schedule.WorkflowHumanTaskAppService;
import com.agenthub.workflow.application.schedule.WorkflowRunAppService;
import com.agenthub.workflow.application.schedule.WorkflowTrialReplyAppService;
import com.agenthub.workflow.domain.enums.WorkflowRunStatus;
import com.agenthub.workflow.domain.model.WorkflowHumanTask;
import com.agenthub.workflow.domain.model.WorkflowNodeRun;
import com.agenthub.workflow.domain.model.WorkflowRun;
import com.agenthub.workflow.domain.model.WorkflowRunDetail;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 工作流评测走现网试跑入口。所属域：eval。
 * <p>mock 工作流 AppService，不起服务、不打模型。
 */
class WorkflowEvalPortImplTest {

    private WorkflowRunAppService workflowRuns;
    private WorkflowHumanTaskAppService humanTasks;
    private WorkflowTrialReplyAppService replies;
    private WorkflowEvalPortImpl port;

    @BeforeEach
    void setUp() {
        workflowRuns = mock(WorkflowRunAppService.class);
        humanTasks = mock(WorkflowHumanTaskAppService.class);
        replies = mock(WorkflowTrialReplyAppService.class);
        port = new WorkflowEvalPortImpl(workflowRuns, humanTasks, replies,
                mock(EvalTraceArtifactReader.class), mock(EvalWorkspaceFileReader.class),
                new ObjectMapper(), new EvalRunFlight());
    }

    /**
     * 发起走 trial，跑完后产物带节点、终态、输出。
     */
    @Test
    void runCaseUsesTrialAndCollectsNodesTerminalOutput() {
        when(workflowRuns.trial(any())).thenReturn(detail(11L, WorkflowRunStatus.CREATED, null, List.of()));
        when(workflowRuns.get(11L)).thenReturn(successDetail());

        EvalArtifact artifact = port.runCase(req(null, null));
        verify(workflowRuns).trial(any());
        assertEquals(11L, artifact.getWorkflowRunId());
        assertEquals("wf-11", artifact.getSessionId());
        assertEquals("SUCCESS", artifact.getStatus());
        assertEquals(Boolean.TRUE, artifact.getReachedTerminal());
        assertEquals("终稿完成", artifact.getFinalAnswer());
        assertEquals("tr-wf", artifact.getTraceId());
        assertFalse(artifact.getNodes().isEmpty());
        assertEquals("end", artifact.getNodes().get(artifact.getNodes().size() - 1).getNodeCode());
        assertFalse(Boolean.TRUE.equals(artifact.getPausedHuman()));
    }

    /**
     * 停在人工节点且没有声明：不自动通过，产物写明停在人工节点。
     */
    @Test
    void pausedHumanWithoutDeclarationDoesNotAutoApprove() {
        when(workflowRuns.trial(any())).thenReturn(detail(12L, WorkflowRunStatus.CREATED, null, List.of()));
        when(workflowRuns.get(12L)).thenReturn(pausedDetail(12L));

        EvalArtifact artifact = port.runCase(req(null, null));
        verify(humanTasks, never()).approve(anyLong(), any());
        verify(humanTasks, never()).reject(anyLong(), any());
        assertEquals(Boolean.TRUE, artifact.getPausedHuman());
        assertEquals("停在人工节点", artifact.getErrorSummary());
        assertFalse(Boolean.TRUE.equals(artifact.getReachedTerminal()));
    }

    /**
     * 声明了 approve：按现网人工待办入口继续，随后等到终态。
     */
    @Test
    void declaredApproveContinuesHumanTask() {
        when(workflowRuns.trial(any())).thenReturn(detail(13L, WorkflowRunStatus.CREATED, null, List.of()));
        AtomicInteger gets = new AtomicInteger();
        when(workflowRuns.get(13L)).thenAnswer(inv -> {
            if (gets.getAndIncrement() == 0) {
                return pausedDetail(13L);
            }
            WorkflowRunDetail done = successDetail();
            done.getRun().setId(13L);
            return done;
        });
        when(humanTasks.approve(eq(77L), any())).thenReturn(pausedDetail(13L));

        EvalTrialRequest request = req("approve", null);
        EvalArtifact artifact = port.runCase(request);
        verify(humanTasks).approve(eq(77L), any());
        assertEquals(Boolean.TRUE, artifact.getReachedTerminal());
        assertEquals("SUCCESS", artifact.getStatus());
    }

    /**
     * 等待回复上的选择按选项标识取服务端文案，不按用例里写死的展示文字。
     */
    @Test
    void waitingReplyUsesOptionIdNotLabelText() {
        when(workflowRuns.trial(any())).thenReturn(detail(14L, WorkflowRunStatus.CREATED, null, List.of()));
        AtomicInteger gets = new AtomicInteger();
        when(workflowRuns.get(14L)).thenAnswer(inv -> {
            if (gets.getAndIncrement() == 0) {
                return waitingDetail(14L);
            }
            WorkflowRunDetail done = successDetail();
            done.getRun().setId(14L);
            return done;
        });
        when(workflowRuns.waitingOptionLabel(14L, "opt-java")).thenReturn(Optional.of("Java"));
        when(replies.reply(eq(14L), eq("Java"))).thenReturn(waitingDetail(14L));

        EvalTrialRequest request = req(null, "opt-java");
        request.setHumanReply("不要按这句展示文字判断");
        EvalArtifact artifact = port.runCase(request);
        verify(workflowRuns).waitingOptionLabel(14L, "opt-java");
        verify(replies).reply(14L, "Java");
        assertEquals("SUCCESS", artifact.getStatus());
    }

    private static EvalTrialRequest req(String action, String optionId) {
        EvalTrialRequest request = new EvalTrialRequest();
        request.setTargetType("WORKFLOW");
        request.setTargetId(3L);
        request.setMessage("请汇总");
        request.setTimeoutMs(5_000L);
        request.setHumanAction(action);
        request.setHumanOptionId(optionId);
        request.setEvalRunId(1L);
        request.setCaseKey("wf-1");
        return request;
    }

    private static WorkflowRunDetail successDetail() {
        WorkflowNodeRun start = node("n1", "start", "START", "SUCCESS");
        WorkflowNodeRun end = node("n2", "end", "END", "SUCCESS");
        WorkflowNodeRun pending = node("n3", "skip", "TOOL", "PENDING");
        WorkflowRunDetail detail = detail(11L, WorkflowRunStatus.SUCCESS,
                "{\"end\":{\"answer\":\"终稿完成\"}}", List.of(start, end, pending));
        detail.getRun().setTraceId("tr-wf");
        return detail;
    }

    private static WorkflowRunDetail pausedDetail(long runId) {
        WorkflowHumanTask task = new WorkflowHumanTask();
        task.setId(77L);
        task.setRunId(runId);
        WorkflowRunDetail detail = detail(runId, WorkflowRunStatus.PAUSED_HUMAN, null,
                List.of(node("n2", "review", "HUMAN", "WAITING_HUMAN")));
        detail.setOpenHumanTasks(List.of(task));
        return detail;
    }

    private static WorkflowRunDetail waitingDetail(long runId) {
        return detail(runId, WorkflowRunStatus.WAITING_REPLY, null,
                List.of(node("n2", "ask", "AGENT", "WAITING_REPLY")));
    }

    private static WorkflowRunDetail detail(long runId, WorkflowRunStatus status, String output,
                                            List<WorkflowNodeRun> nodes) {
        WorkflowRun run = new WorkflowRun();
        run.setId(runId);
        run.setWorkflowId(3L);
        run.setStatus(status.name());
        run.setOutputJson(output);
        WorkflowRunDetail detail = new WorkflowRunDetail();
        detail.setRun(run);
        detail.setNodeRuns(nodes);
        return detail;
    }

    private static WorkflowNodeRun node(String id, String code, String type, String status) {
        WorkflowNodeRun row = new WorkflowNodeRun();
        row.setNodeId(id);
        row.setNodeCode(code);
        row.setNodeType(type);
        row.setStatus(status);
        return row;
    }
}
