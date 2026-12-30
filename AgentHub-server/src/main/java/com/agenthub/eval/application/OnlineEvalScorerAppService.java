package com.agenthub.eval.application;

import com.agenthub.eval.domain.model.AssertionResult;
import com.agenthub.eval.domain.model.EvalArtifact;
import com.agenthub.eval.domain.model.EvalOnlineScore;
import com.agenthub.eval.domain.repository.EvalOnlineScoreRepository;
import com.agenthub.eval.domain.service.EvalTenantProvider;
import com.agenthub.eval.domain.service.OnlineEvalChecks;
import com.agenthub.eval.infra.EvalProperties;
import com.agenthub.eval.infra.EvalTraceArtifactReader;
import com.agenthub.eval.infra.EvalWorkspaceFileReader;
import com.agenthub.obs.domain.model.ObsStatus;
import com.agenthub.obs.domain.model.ObsTrace;
import com.agenthub.obs.domain.model.ObsTraceQuery;
import com.agenthub.obs.domain.repository.ObsSpanRepository;
import com.agenthub.obs.domain.repository.ObsTraceRepository;
import com.agenthub.runtime.application.MaReplyResumer;
import com.agenthub.runtime.application.PlanPendingRegistry;
import com.agenthub.runtime.application.workflowaccess.WorkflowReplyResumer;
import com.agenthub.runtime.domain.model.EntryChannel;
import com.agenthub.runtime.domain.model.EventType;
import com.agenthub.runtime.domain.model.RunEvent;
import com.agenthub.runtime.domain.model.RunSession;
import com.agenthub.runtime.domain.repository.RunEventRepository;
import com.agenthub.runtime.domain.repository.RunSessionRepository;
import com.agenthub.workflow.domain.model.WorkflowRun;
import com.agenthub.workflow.domain.repository.WorkflowRunRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 对话页一轮终态后的线上打分。所属域：eval 的 application。
 * <p>只读会话、事件和调用追踪，结果写入 eval_online_score。
 * 不改会话状态，不调模型。停等中的一轮不打分。
 * 同一 trace_id 只成功一次；失败也落 ERROR 行，再见 skip。
 */
@Slf4j
@Service
public class OnlineEvalScorerAppService {

    private final EvalOnlineScoreRepository scores;
    private final ObsTraceRepository traces;
    private final ObsSpanRepository spans;
    private final RunSessionRepository sessions;
    private final RunEventRepository events;
    private final EvalTraceArtifactReader traceReader;
    private final EvalWorkspaceFileReader fileReader;
    private final EvalTenantProvider tenantProvider;
    private final ObjectMapper json;
    private final EvalProperties properties;
    private final PlanPendingRegistry pendingPlans;
    private final MaReplyResumer maReplies;
    private final WorkflowReplyResumer workflowReplies;
    private final WorkflowRunRepository workflowRuns;

    /**
     * 单测装配：不停等探测，由调用方保证只喂终态追踪。
     */
    public OnlineEvalScorerAppService(EvalOnlineScoreRepository scores, ObsTraceRepository traces,
                                      ObsSpanRepository spans, RunSessionRepository sessions,
                                      RunEventRepository events, EvalTraceArtifactReader traceReader,
                                      EvalWorkspaceFileReader fileReader, EvalTenantProvider tenantProvider,
                                      ObjectMapper json, EvalProperties properties) {
        this(scores, traces, spans, sessions, events, traceReader, fileReader, tenantProvider, json, properties,
                null, null, null, null);
    }

    /**
     * @param scores          线上打分仓储
     * @param traces          只读追踪
     * @param spans           只读步骤
     * @param sessions        只读会话
     * @param events          只读事件，用来还原原始输入
     * @param traceReader     从追踪回填产物
     * @param fileReader      从工作区清单读产物文件
     * @param tenantProvider  租户
     * @param json            JSON
     * @param properties      开关与超时
     * @param pendingPlans    待批准计划，可空
     * @param maReplies       方案停等，可空
     * @param workflowReplies 工作流停等，可空
     * @param workflowRuns    工作流运行，可空
     */
    @Autowired
    public OnlineEvalScorerAppService(EvalOnlineScoreRepository scores, ObsTraceRepository traces,
                                      ObsSpanRepository spans, RunSessionRepository sessions,
                                      RunEventRepository events, EvalTraceArtifactReader traceReader,
                                      EvalWorkspaceFileReader fileReader, EvalTenantProvider tenantProvider,
                                      ObjectMapper json, EvalProperties properties,
                                      PlanPendingRegistry pendingPlans, MaReplyResumer maReplies,
                                      WorkflowReplyResumer workflowReplies, WorkflowRunRepository workflowRuns) {
        this.scores = scores;
        this.traces = traces;
        this.spans = spans;
        this.sessions = sessions;
        this.events = events;
        this.traceReader = traceReader;
        this.fileReader = fileReader;
        this.tenantProvider = tenantProvider;
        this.json = json;
        this.properties = properties;
        this.pendingPlans = pendingPlans;
        this.maReplies = maReplies;
        this.workflowReplies = workflowReplies;
        this.workflowRuns = workflowRuns;
    }

    /**
     * 给一条已结束的追踪打分。未终态、停等、非对话页、评测会话一律 skip。
     * 打分出错时写 ERROR 行，不改会话。
     *
     * @param traceId 调用追踪
     */
    public void scoreTrace(String traceId) {
        if (properties.getOnline() == null || !properties.getOnline().isEnabled()) {
            return;
        }
        if (traceId == null || traceId.isBlank()) {
            return;
        }
        String id = traceId.trim();
        if (scores.findByTraceId(id).isPresent()) {
            return;
        }
        try {
            doScore(id);
        } catch (RuntimeException ex) {
            log.warn("线上打分失败 trace={}：{}", id, ex.getMessage());
            writeError(id, ex.getMessage());
        }
    }

    /**
     * 会话取消后，给该会话里已终态且尚未打分的追踪补打。
     *
     * @param sessionId 会话
     */
    public void scoreCancelledSession(long sessionId) {
        ObsTraceQuery query = new ObsTraceQuery();
        query.setSessionId(sessionId);
        query.setCurrent(1);
        query.setSize(100);
        var page = traces.page(query);
        if (page == null || page.getRecords() == null) {
            return;
        }
        for (ObsTrace one : page.getRecords()) {
            if (one != null && one.getTraceId() != null) {
                scoreTrace(one.getTraceId());
            }
        }
    }

    private void doScore(String traceId) {
        ObsTrace trace = traces.findByTraceId(traceId).orElse(null);
        if (trace == null || trace.getStatus() == null || trace.getStatus() == ObsStatus.RUNNING) {
            return;
        }
        if (trace.getSessionId() == null) {
            return;
        }
        RunSession session = sessions.findById(trace.getSessionId()).orElse(null);
        if (session == null) {
            return;
        }
        // 只打对话页真实运行；调试会话和评测会话不取样
        if (!EntryChannel.isWorkbench(session.getEntryChannel())) {
            return;
        }
        if (session.getSessionTitle() != null && session.getSessionTitle().startsWith("eval:")) {
            return;
        }
        if (stillWaiting(session.getId())) {
            return;
        }

        EvalArtifact artifact = new EvalArtifact();
        artifact.setSessionId(String.valueOf(session.getId()));
        artifact.setTraceId(traceId);
        artifact.setLatencyMs(trace.getLatencyMs());
        artifact.setStatus(trace.getStatus().name());
        if (traceReader != null) {
            traceReader.fillByTraceId(artifact, traceId);
        } else if (spans != null) {
            List<com.agenthub.obs.domain.model.ObsSpan> spanRows = spans.listByTraceId(traceId);
            artifact.setToolCalls(List.of());
            if (spanRows != null) {
                // 无 reader 时至少留下步骤成败，避免把失败工具写成成功
                EvalTraceArtifactReader fallback = new EvalTraceArtifactReader(traces, spans, json);
                fallback.fillByTraceId(artifact, traceId);
            }
        }
        if (fileReader != null) {
            fileReader.fill(artifact, String.valueOf(session.getId()));
        }

        List<AssertionResult> details = OnlineEvalChecks.check(trace, artifact);
        boolean passed = OnlineEvalChecks.hardPassed(details);
        List<String> reasons = OnlineEvalChecks.failReasons(details);

        EvalOnlineScore row = new EvalOnlineScore();
        row.setTenantId(tenantProvider.currentTenantId());
        row.setSessionId(session.getId());
        row.setTraceId(traceId);
        fillTarget(row, session, trace);
        row.setVerdict(passed ? "PASS" : "FAIL");
        row.setRulePassed(passed ? 1 : 0);
        row.setFailReasonsJson(writeJson(reasons));
        row.setChecksJson(writeJson(details));
        row.setInputJson(snapshotInput(session.getId(), trace));
        row.setHasArtifact(artifact.getFiles() != null && !artifact.getFiles().isEmpty() ? 1 : 0);
        row.setLatencyMs(artifact.getLatencyMs() != null ? artifact.getLatencyMs() : trace.getLatencyMs());
        row.setLlmCallCount(artifact.getLlmCallCount() != null ? artifact.getLlmCallCount() : trace.getLlmCallCount());
        row.setToolCallCount(artifact.getToolCallCount() != null ? artifact.getToolCallCount() : trace.getToolCallCount());
        row.setFinishedTime(trace.getEndTime() != null ? trace.getEndTime() : LocalDateTime.now());
        scores.insertIfAbsent(row);
        log.info("线上打分完成 trace={} verdict={} session={}", traceId, row.getVerdict(), session.getId());
    }

    private void writeError(String traceId, String message) {
        if (scores.findByTraceId(traceId).isPresent()) {
            return;
        }
        ObsTrace trace = null;
        try {
            trace = traces.findByTraceId(traceId).orElse(null);
        } catch (RuntimeException ignored) {
            // 追踪也读不到时仍尽量落 ERROR，避免同一失败被反复投递
        }
        EvalOnlineScore row = new EvalOnlineScore();
        row.setTenantId(tenantProvider.currentTenantId());
        row.setTraceId(traceId);
        row.setSessionId(trace == null || trace.getSessionId() == null ? 0L : trace.getSessionId());
        row.setTargetType("AGENT");
        row.setVerdict("ERROR");
        row.setErrorMessage(clip(message, 1000));
        row.setFinishedTime(trace != null && trace.getEndTime() != null ? trace.getEndTime() : LocalDateTime.now());
        try {
            scores.insertIfAbsent(row);
        } catch (RuntimeException ex) {
            log.warn("线上打分失败标记未能写入 trace={}：{}", traceId, ex.getMessage());
        }
    }

    private boolean stillWaiting(Long sessionId) {
        if (sessionId == null) {
            return false;
        }
        try {
            if (pendingPlans != null && pendingPlans.peek(sessionId).isPresent()) {
                return true;
            }
            if (maReplies != null && maReplies.waitingRun(sessionId).isPresent()) {
                return true;
            }
            if (workflowReplies != null && workflowReplies.hasWaitingReply(sessionId)) {
                return true;
            }
            if (workflowReplies != null && workflowReplies.humanPendingNotice(sessionId).isPresent()) {
                return true;
            }
            if (events == null) {
                return false;
            }
            var waiting = events.findLatestWaitingChoice(sessionId);
            return waiting != null && waiting.isPresent();
        } catch (RuntimeException ex) {
            // 停等探测失败时宁可晚打，也不要把未结束的一轮写成终态分
            log.warn("线上打分停等探测失败 session={}：{}", sessionId, ex.getMessage());
            return true;
        }
    }

    private void fillTarget(EvalOnlineScore row, RunSession session, ObsTrace trace) {
        if (trace.getWorkflowRunId() != null && !trace.getWorkflowRunId().isBlank() && workflowRuns != null) {
            try {
                Long runId = Long.parseLong(trace.getWorkflowRunId().trim());
                WorkflowRun run = workflowRuns.findById(runId).orElse(null);
                if (run != null && run.getWorkflowId() != null) {
                    row.setTargetType("WORKFLOW");
                    row.setTargetId(run.getWorkflowId());
                    return;
                }
            } catch (NumberFormatException ignored) {
                // 工作流 run 对不上时回落会话上的对象
            }
        }
        if (session.getMaDefId() != null) {
            row.setTargetType("MA");
            row.setTargetId(session.getMaDefId());
            return;
        }
        if (session.getReceptionMaId() != null && session.getAgentId() == null) {
            row.setTargetType("MA");
            row.setTargetId(session.getReceptionMaId());
            return;
        }
        row.setTargetType("AGENT");
        row.setTargetId(session.getAgentId() != null ? session.getAgentId() : trace.getAgentId());
    }

    /**
     * 还原当时原始输入。多轮把前文一并写入 turns，最后一轮同时作为 message。
     * 只取本追踪结束前的用户话，避免把用户已经发出的下一句算进来。
     */
    String snapshotInput(Long sessionId, ObsTrace trace) {
        List<String> turns = new ArrayList<>();
        List<RunEvent> rows = events.listBySessionId(sessionId);
        LocalDateTime end = trace == null ? null : trace.getEndTime();
        if (rows != null) {
            for (RunEvent one : rows) {
                if (one == null || one.getEventType() == null) {
                    continue;
                }
                if (!EventType.USER.code().equalsIgnoreCase(one.getEventType())) {
                    continue;
                }
                if (end != null && one.getCreateTime() != null && one.getCreateTime().isAfter(end)) {
                    continue;
                }
                String text = firstText(one.getContentText(), one.getSummary());
                if (text != null) {
                    turns.add(text);
                }
            }
        }
        if (turns.isEmpty() && trace != null && trace.getTitle() != null && !trace.getTitle().isBlank()) {
            turns.add(trace.getTitle().trim());
        }
        ObjectNode input = json.createObjectNode();
        if (!turns.isEmpty()) {
            input.put("message", turns.get(turns.size() - 1));
        }
        if (turns.size() > 1) {
            ArrayNode arr = input.putArray("turns");
            for (String one : turns) {
                arr.add(one);
            }
        }
        try {
            return json.writeValueAsString(input);
        } catch (Exception ex) {
            return "{\"message\":\"\"}";
        }
    }

    private String writeJson(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception ex) {
            return null;
        }
    }

    private static String firstText(String primary, String fallback) {
        if (primary != null && !primary.isBlank()) {
            return primary.trim();
        }
        if (fallback != null && !fallback.isBlank()) {
            return fallback.trim();
        }
        return null;
    }

    private static String clip(String raw, int max) {
        if (raw == null) {
            return "线上打分失败";
        }
        String text = raw.trim();
        return text.length() <= max ? text : text.substring(0, max);
    }
}
