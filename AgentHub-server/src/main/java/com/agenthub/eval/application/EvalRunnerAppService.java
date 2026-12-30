package com.agenthub.eval.application;

import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.agent.domain.model.AgentStatus;
import com.agenthub.agent.domain.model.MaDef;
import com.agenthub.agent.domain.repository.AgentDefRepository;
import com.agenthub.agent.domain.repository.MaDefRepository;
import com.agenthub.audit.domain.OperLogWriter;
import com.agenthub.common.error.BizException;
import com.agenthub.common.error.ErrorCode;
import com.agenthub.common.text.TextClip;
import com.agenthub.common.web.OperatorContext;
import com.agenthub.eval.api.dto.EvalRunResp;
import com.agenthub.eval.domain.model.EvalArtifact;
import com.agenthub.eval.domain.model.EvalCase;
import com.agenthub.eval.domain.model.EvalResult;
import com.agenthub.eval.domain.model.EvalRun;
import com.agenthub.eval.domain.model.EvalRunStatus;
import com.agenthub.eval.domain.model.EvalTargetType;
import com.agenthub.eval.domain.model.EvalTrialRequest;
import com.agenthub.eval.domain.model.EvalVerdict;
import com.agenthub.eval.domain.model.OpenJudgeJudge;
import com.agenthub.eval.domain.model.OpenJudgeRequest;
import com.agenthub.eval.domain.model.OpenJudgeScoreResult;
import com.agenthub.eval.domain.model.OpenJudgeStatus;
import com.agenthub.eval.domain.model.RuleScoreResult;
import com.agenthub.eval.domain.repository.EvalCaseRepository;
import com.agenthub.eval.domain.repository.EvalResultRepository;
import com.agenthub.eval.domain.repository.EvalRunRepository;
import com.agenthub.eval.domain.service.EvalAgentSnapshot;
import com.agenthub.eval.domain.service.EvalAssertions;
import com.agenthub.eval.domain.service.EvalHumanDecl;
import com.agenthub.eval.domain.service.EvalRepeatAggregator;
import com.agenthub.eval.domain.service.EvalRunConfig;
import com.agenthub.eval.domain.service.EvalRunStateMachine;
import com.agenthub.eval.domain.service.EvalSpecs;
import com.agenthub.eval.domain.service.EvalTenantProvider;
import com.agenthub.eval.domain.service.JudgeModelResolver;
import com.agenthub.eval.domain.service.JudgeModelUnavailableException;
import com.agenthub.eval.domain.service.OpenJudgeScorerPort;
import com.agenthub.eval.domain.service.RuleScorer;
import com.agenthub.eval.domain.service.TrialEvalPort;
import com.agenthub.workflow.domain.model.WorkflowDef;
import com.agenthub.workflow.domain.repository.WorkflowDefRepository;
import com.agenthub.eval.infra.EvalProperties;
import com.agenthub.eval.infra.openjudge.OpenJudgeScorerAdapter;
import com.agenthub.runtime.domain.model.RunStatus;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 评测 Runner。所属域：eval 的 application。
 * <p>职责：PENDING→RUNNING → {@link TrialEvalPort} → {@link RuleScorer} →（可选）{@link OpenJudgeScorerPort}
 * → 收束终态写 {@code gate_passed} → {@link ReportBuilder}。
 * <p><b>verdict / gate</b>：只由规则（及 trial 基础设施 ERROR）决定；OpenJudge <b>绝不</b>翻转 gate_passed，
 * 也绝不把 case 打成 FAIL。
 * <p><b>软评分开关</b>：只有本 run 快照里有非空 {@code judge_model_instance_id} 才出站（且 enabled=true）；
 * 没有模型一律 DISABLED，不发 HTTP、不调 LLM。
 * <p>幂等：仅允许一次 PENDING→RUNNING CAS。刻意不做：SSE、菜单、EvalScope、UI。
 * <p>重复运行：同一条用例按本跑批 {@code repeat_count} 独立执行多次；未指定为 1。
 * 每一次单独判定，汇总只分成每次都过 / 部分通过 / 每次都不过；没有断言仍是待补断言。
 */
@Slf4j
@Service
public class EvalRunnerAppService {

    private final EvalRunRepository runs;
    private final EvalResultRepository results;
    private final EvalCaseRepository cases;
    private final AgentDefRepository agents;
    private final MaDefRepository maDefs;
    private final WorkflowDefRepository workflowDefs;
    private final TrialEvalPort trialPort;
    private final OpenJudgeScorerPort openJudgePort;
    private final ReportBuilder reportBuilder;
    private final EvalRunFlight flight;
    private final EvalAssembler assembler;
    private final EvalTenantProvider tenantProvider;
    private final OperatorContext operatorContext;
    private final OperLogWriter operLogWriter;
    private final EvalProperties properties;
    private final ObjectMapper json;
    private final JudgeModelResolver judgeModelResolver;

    /**
     * @param runs            跑批仓储
     * @param results         结果仓储
     * @param cases           用例仓储
     * @param agents          Agent 只读
     * @param maDefs          方案只读（方案跑批开跑前校验）
     * @param workflowDefs    工作流只读（工作流跑批开跑前校验）
     * @param trialPort       试跑防腐口（单测 mock）
     * @param openJudgePort   OpenJudge 软评分（单测 mock）
     * @param reportBuilder   报告构建
     * @param flight          in-flight 会话
     * @param assembler       出参装配
     * @param tenantProvider  租户
     * @param operatorContext 操作人
     * @param operLogWriter   操作日志
     * @param properties      全局缺省
     * @param json            JSON
     * @param judgeModelResolver 打分模型凭据解析（本机环回透传给 sidecar）
     */
    public EvalRunnerAppService(EvalRunRepository runs, EvalResultRepository results, EvalCaseRepository cases,
                                AgentDefRepository agents, MaDefRepository maDefs, WorkflowDefRepository workflowDefs,
                                TrialEvalPort trialPort,
                                OpenJudgeScorerPort openJudgePort, ReportBuilder reportBuilder,
                                EvalRunFlight flight, EvalAssembler assembler, EvalTenantProvider tenantProvider,
                                OperatorContext operatorContext, OperLogWriter operLogWriter,
                                EvalProperties properties, ObjectMapper json,
                                JudgeModelResolver judgeModelResolver) {
        this.runs = runs;
        this.results = results;
        this.cases = cases;
        this.agents = agents;
        this.maDefs = maDefs;
        this.workflowDefs = workflowDefs;
        this.trialPort = trialPort;
        this.openJudgePort = openJudgePort;
        this.reportBuilder = reportBuilder;
        this.flight = flight;
        this.assembler = assembler;
        this.tenantProvider = tenantProvider;
        this.operatorContext = operatorContext;
        this.operLogWriter = operLogWriter;
        this.properties = properties;
        this.json = json;
        this.judgeModelResolver = judgeModelResolver;
    }

    /**
     * 显式开跑：CAS PENDING→RUNNING 后串行执行，收束终态并生成报告。
     *
     * @param runId 跑批
     * @return 收束后的跑批出参
     */
    public EvalRunResp execute(Long runId) {
        Long operatorId = operatorContext.requireUserId();
        EvalRun run = requireWritable(runId);

        if (run.getStatus() == EvalRunStatus.CANCELING) {
            throw new BizException(ErrorCode.BAD_REQUEST, "评测跑批正在取消，不能执行");
        }
        if (run.isTerminal()) {
            throw new BizException(ErrorCode.BAD_REQUEST,
                    "评测跑批已结束（" + run.getStatus().getLabel() + "），不能再执行");
        }
        if (run.getStatus() == EvalRunStatus.RUNNING) {
            throw new BizException(ErrorCode.BAD_REQUEST, "评测跑批已在执行中，不能重复 execute");
        }
        if (run.getStatus() != EvalRunStatus.PENDING) {
            throw new BizException(ErrorCode.BAD_REQUEST, "非法状态，不能执行：" + run.getStatus());
        }
        if (run.getTotalCases() == null || run.getTotalCases() <= 0) {
            throw new BizException(ErrorCode.BAD_REQUEST, "无可跑用例");
        }

        EvalTargetType targetType = EvalTargetType.parseOrAgent(run.getTargetType());
        Long targetId = run.getTargetId() != null ? run.getTargetId() : run.getAgentId();
        if (targetType == EvalTargetType.WORKFLOW) {
            WorkflowDef workflow = targetId == null ? null : workflowDefs.findById(targetId).orElse(null);
            if (workflow == null) {
                return failBeforeStart(run, operatorId, "工作流不存在：" + targetId);
            }
            if (workflow.getDefaultReleaseId() == null) {
                return failBeforeStart(run, operatorId, "工作流未发布：" + targetId);
            }
            run.setAgentSnapshotHash("workflow:" + targetId);
        } else if (targetType == EvalTargetType.MA) {
            MaDef ma = targetId == null ? null : maDefs.findById(targetId).orElse(null);
            if (ma == null) {
                return failBeforeStart(run, operatorId, "方案不存在：" + targetId);
            }
            if (ma.getEnabled() == null || ma.getEnabled() != 1) {
                return failBeforeStart(run, operatorId, "方案未启用：" + targetId);
            }
            run.setAgentSnapshotHash("ma:" + targetId);
        } else {
            AgentDef agent = targetId == null ? null : agents.findById(targetId).orElse(null);
            if (agent == null) {
                return failBeforeStart(run, operatorId, "Agent 不存在：" + targetId);
            }
            if (agent.getStatus() == null || agent.getStatus() != AgentStatus.ENABLED) {
                return failBeforeStart(run, operatorId, "Agent 未启用：" + targetId);
            }
            run.setAgentSnapshotHash(EvalAgentSnapshot.hash(agent, targetId));
        }

        JsonNode config = assembler.readNode(run.getConfigJson());
        long timeoutMs = EvalRunConfig.caseTimeoutMs(config, properties.getCaseTimeoutMs());
        boolean continueOnError = EvalRunConfig.continueOnCaseError(config, properties.isContinueOnCaseError());
        int repeatCount = run.getRepeatCount() == null || run.getRepeatCount() < 1
                ? EvalRunConfig.repeatCount(config) : run.getRepeatCount();

        EvalRunStateMachine.markRunning(run);
        if (runs.casUpdateState(run, EvalRunStatus.PENDING, operatorId) == 0) {
            throw new BizException(ErrorCode.DUPLICATE, "评测跑批已被其它请求启动，请刷新后查看");
        }

        Map<Long, EvalCase> caseById = loadCases(run);
        List<EvalResult> all = results.listByRun(run.getId());
        try {
            for (EvalResult stub : all) {
                EvalRun latest = runs.findById(run.getId()).orElse(run);
                if (latest.getStatus() == EvalRunStatus.CANCELING || latest.isTerminal()) {
                    log.info("评测跑批中途取消/终态，停止执行 run={}", runId);
                    break;
                }
                if (!stub.isUnfinished()) {
                    continue;
                }
                runOneCase(run, stub, caseById.get(stub.getCaseId()), config, timeoutMs,
                        repeatCount, continueOnError);

                if (!continueOnError && stub.getVerdict() == EvalVerdict.ERROR) {
                    results.markUnfinished(run.getId(), run.getTenantId(), EvalVerdict.SKIPPED, operatorId);
                    break;
                }
            }
        } finally {
            flight.clear(runId);
        }

        return finishExecute(runId, operatorId);
    }

    /**
     * cancel 级联：若有 in-flight session，经 TrialEvalPort 取消现网会话。
     *
     * @param runId 跑批
     */
    public void cancelInFlightTrial(Long runId) {
        flight.current(runId).ifPresent(sessionId -> {
            try {
                trialPort.cancelSession(sessionId);
            } catch (RuntimeException ex) {
                log.warn("评测级联取消 trial 失败 run={} session={}：{}", runId, sessionId, ex.getMessage());
            } finally {
                flight.clear(runId);
            }
        });
        for (EvalResult one : results.listByRun(runId)) {
            if (one.isUnfinished() && one.getSessionId() != null && !one.getSessionId().isBlank()) {
                try {
                    trialPort.cancelSession(one.getSessionId());
                } catch (RuntimeException ignored) {
                    // 收尾路径不因二次 cancel 失败而中断
                }
            }
        }
    }

    /**
     * 终态后生成/覆盖报告（供 cancel 与 execute 共用）。
     *
     * @param run        已终态跑批
     * @param all        结果行
     * @param operatorId 操作人
     */
    public void attachReport(EvalRun run, List<EvalResult> all, Long operatorId) {
        reportBuilder.buildAndAttach(run, all);
        runs.updateState(run, operatorId);
    }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    private EvalRunResp failBeforeStart(EvalRun run, Long operatorId, String message) {
        EvalRunStateMachine.moveTo(run, EvalRunStatus.FAILED);
        run.setErrorMessage(TextClip.trimmed(message, 1024));
        run.setGatePassed(null);
        runs.updateState(run, operatorId);
        attachReport(run, results.listByRun(run.getId()), operatorId);
        operLogWriter.write("eval", "executeFail", "eval_run", String.valueOf(run.getId()), message);
        return assembler.toRunResp(runs.findById(run.getId()).orElse(run));
    }

    /**
     * 跑一条用例。指定重复次数时，每一次都是独立执行：新建请求、不带上一次的会话或对话历史。
     * 每一次单独留下判定、输入、实际输出和调用追踪；全部跑完后再写汇总。
     */
    private void runOneCase(EvalRun run, EvalResult stub, EvalCase caseRow, JsonNode config, long timeoutMs,
                            int repeatCount, boolean continueOnError) {
        int times = repeatCount < 1 ? 1 : repeatCount;
        LocalDateTime caseStarted = LocalDateTime.now();
        stub.setStartedTime(caseStarted);
        ArrayNode repeats = json.createArrayNode();
        List<EvalVerdict> attemptVerdicts = new ArrayList<>();
        EvalResult lastAttempt = null;
        for (int index = 1; index <= times; index++) {
            EvalRun latest = runs.findById(run.getId()).orElse(run);
            if (latest.getStatus() == EvalRunStatus.CANCELING || latest.isTerminal()) {
                log.info("评测跑批中途取消/终态，停止重复 run={} case={}", run.getId(), stub.getCaseKey());
                break;
            }
            // 每一次都用空白结果行执行，避免把上一次的 session / 产物带进下一次
            EvalResult attempt = blankAttempt(stub);
            runOneAttempt(run, attempt, caseRow, config, timeoutMs);
            lastAttempt = attempt;
            attemptVerdicts.add(attempt.getVerdict());
            repeats.add(snapshotRepeat(index, attempt, caseRow));
            stub.setRepeatsJson(writeJson(repeats));
            results.updateOutcome(stub);
            if (!continueOnError && attempt.getVerdict() == EvalVerdict.ERROR) {
                break;
            }
        }
        if (lastAttempt != null) {
            copyAttemptOntoCase(stub, lastAttempt);
        }
        stub.setStartedTime(caseStarted);
        stub.setFinishedTime(LocalDateTime.now());
        String summary = EvalRepeatAggregator.summarize(attemptVerdicts);
        stub.setRepeatSummary(summary);
        stub.setVerdict(EvalRepeatAggregator.caseVerdict(times, summary, attemptVerdicts));
        // 单次运行保持该次自己的 rule_passed（ERROR 仍是 null）。
        // 重复多次时：只有每次都过才记 1；部分通过不能写成规则通过。
        if (times > 1) {
            if (EvalRepeatAggregator.ALWAYS_PASS.equals(summary)) {
                stub.setRulePassed(1);
            } else if (EvalRepeatAggregator.PENDING_ASSERT.equals(summary)) {
                stub.setRulePassed(null);
            } else if (summary != null) {
                stub.setRulePassed(0);
            }
        }
        stub.setRepeatsJson(writeJson(repeats));
        results.updateOutcome(stub);
    }

    /**
     * 单次独立执行：调现有 TrialEvalPort，不另起引擎。
     */
    private void runOneAttempt(EvalRun run, EvalResult stub, EvalCase caseRow, JsonNode config, long timeoutMs) {
        LocalDateTime started = LocalDateTime.now();
        stub.setStartedTime(started);
        EvalTrialRequest request = buildRequest(run, stub, caseRow, timeoutMs);
        try {
            EvalArtifact artifact = trialPort.runCase(request);
            applyArtifact(stub, artifact, caseRow, config, started);
        } catch (BizException ex) {
            markTrialError(stub, TextClip.trimmed(ex.getMessage(), 1024));
        } catch (RuntimeException ex) {
            markTrialError(stub, TextClip.trimmed("试跑异常：" + ex.getClass().getSimpleName(), 1024));
            log.warn("评测 case 抛错 run={} case={}：{}", run.getId(), stub.getCaseKey(), ex.toString());
        }
    }

    /**
     * 复制用例定位字段，判定与产物全部留空，保证下一次重复从空白开始。
     */
    private static EvalResult blankAttempt(EvalResult stub) {
        EvalResult attempt = new EvalResult();
        attempt.setId(stub.getId());
        attempt.setTenantId(stub.getTenantId());
        attempt.setRunId(stub.getRunId());
        attempt.setCaseKey(stub.getCaseKey());
        attempt.setCaseId(stub.getCaseId());
        attempt.setSortOrder(stub.getSortOrder());
        return attempt;
    }

    /**
     * 把最后一次重复的产物回写到用例行，详情页仍能打开最近一次追踪。
     * 各次明细在 repeats_json，不互相覆盖判定列表。
     */
    private static void copyAttemptOntoCase(EvalResult stub, EvalResult attempt) {
        stub.setRulePassed(attempt.getRulePassed());
        stub.setOpenjudgeStatus(attempt.getOpenjudgeStatus());
        stub.setScoresJson(attempt.getScoresJson());
        stub.setArtifactSummaryJson(attempt.getArtifactSummaryJson());
        stub.setSessionId(attempt.getSessionId());
        stub.setTraceId(attempt.getTraceId());
        stub.setCacheHit(attempt.getCacheHit());
        stub.setPromptBreakdownJson(attempt.getPromptBreakdownJson());
        stub.setLatencyMs(attempt.getLatencyMs());
        stub.setAssertionDetailsJson(attempt.getAssertionDetailsJson());
        stub.setOpenjudgeRawJson(attempt.getOpenjudgeRawJson());
        stub.setErrorMessage(attempt.getErrorMessage());
    }

    /**
     * 一次重复的落库快照：判定、输入、实际输出、会话与追踪。
     */
    private ObjectNode snapshotRepeat(int index, EvalResult attempt, EvalCase caseRow) {
        ObjectNode node = json.createObjectNode();
        node.put("repeat_index", index);
        if (attempt.getVerdict() != null) {
            node.put("verdict", attempt.getVerdict().name());
        }
        if (caseRow != null && caseRow.getInputJson() != null) {
            JsonNode input = assembler.readNode(caseRow.getInputJson());
            if (input != null) {
                node.set("input", input);
            }
        }
        JsonNode artifact = assembler.readNode(attempt.getArtifactSummaryJson());
        if (artifact != null) {
            node.set("artifact_summary", artifact);
            JsonNode answer = artifact.get("final_answer");
            if (answer != null && answer.isTextual()) {
                node.put("actual", answer.asText());
            }
        }
        if (attempt.getSessionId() != null) {
            node.put("session_id", attempt.getSessionId());
        }
        if (attempt.getTraceId() != null) {
            node.put("trace_id", attempt.getTraceId());
        }
        if (attempt.getRulePassed() != null) {
            node.put("rule_passed", attempt.getRulePassed());
        }
        if (attempt.getErrorMessage() != null) {
            node.put("error_message", attempt.getErrorMessage());
        }
        if (attempt.getLatencyMs() != null) {
            node.put("latency_ms", attempt.getLatencyMs());
        }
        JsonNode details = assembler.readNode(attempt.getAssertionDetailsJson());
        if (details != null) {
            node.set("assertion_details", details);
        }
        return node;
    }

    private String writeJson(JsonNode node) {
        try {
            return json.writeValueAsString(node);
        } catch (Exception ex) {
            return null;
        }
    }

    /**
     * 基础设施失败：ERROR stays ERROR；不跑 RuleScorer / OpenJudge；openjudge_status=SKIPPED（未评）。
     */
    private void markTrialError(EvalResult stub, String message) {
        stub.setVerdict(EvalVerdict.ERROR);
        stub.setErrorMessage(message);
        stub.setOpenjudgeStatus(OpenJudgeStatus.SKIPPED.name());
        stub.setRulePassed(null);
        stub.setAssertionDetailsJson(null);
        stub.setScoresJson(null);
        stub.setOpenjudgeRawJson(null);
        stub.setFinishedTime(LocalDateTime.now());
        if (stub.getLatencyMs() == null && stub.getStartedTime() != null) {
            stub.setLatencyMs((int) Math.min(
                    java.time.Duration.between(stub.getStartedTime(), stub.getFinishedTime()).toMillis(),
                    Integer.MAX_VALUE));
        }
    }

    /**
     * 落 artifact → RuleScorer →（可选）OpenJudge；verdict 只由规则决定。
     */
    private void applyArtifact(EvalResult stub, EvalArtifact artifact, EvalCase caseRow,
                               JsonNode config, LocalDateTime started) {
        stub.setStartedTime(started);
        stub.setFinishedTime(LocalDateTime.now());
        if (artifact == null) {
            markTrialError(stub, "试跑无返回产物");
            return;
        }
        stub.setSessionId(artifact.getSessionId());
        stub.setTraceId(artifact.getTraceId());
        stub.setLatencyMs(artifact.getLatencyMs());
        // 追踪里没有缓存命中时保持 null，禁止把未知写成 0
        stub.setCacheHit(cacheHitFlag(artifact.getCacheHit()));
        stub.setPromptBreakdownJson(writePromptBreakdown(artifact));
        stub.setArtifactSummaryJson(writeArtifactJson(artifact));
        stub.setErrorMessage(TextClip.trimmed(artifact.getErrorSummary(), 1024));

        String status = artifact.getStatus() == null ? "" : artifact.getStatus().trim().toUpperCase();
        boolean workflow = artifact.getWorkflowRunId() != null
                || Boolean.TRUE.equals(artifact.getPausedHuman())
                || artifact.getReachedTerminal() != null;
        // 停在人工节点且没有按声明继续：本条失败，不算通过，也不走待补断言
        if (Boolean.TRUE.equals(artifact.getPausedHuman())) {
            stub.setVerdict(EvalVerdict.FAIL);
            stub.setRulePassed(0);
            stub.setAssertionDetailsJson(null);
            stub.setScoresJson(null);
            stub.setOpenjudgeRawJson(null);
            stub.setOpenjudgeStatus(OpenJudgeStatus.SKIPPED.name());
            stub.setErrorMessage("停在人工节点");
            return;
        }
        if (workflow && !Boolean.TRUE.equals(artifact.getReachedTerminal())) {
            stub.setVerdict(EvalVerdict.FAIL);
            stub.setRulePassed(0);
            stub.setAssertionDetailsJson(null);
            stub.setScoresJson(null);
            stub.setOpenjudgeRawJson(null);
            stub.setOpenjudgeStatus(OpenJudgeStatus.SKIPPED.name());
            if (stub.getErrorMessage() == null || stub.getErrorMessage().isBlank()) {
                stub.setErrorMessage("工作流没到终态");
            }
            return;
        }
        if (!RunStatus.SUCCESS.name().equals(status)) {
            // 工作流已到失败终态：有断言就按规则判，没有断言仍待补；Agent / 方案保持 ERROR
            if (workflow && !EvalAssertions.missing(caseRow == null ? null : caseRow.getAssertionsJson(), json)) {
                RuleScoreResult failedScore = RuleScorer.score(artifact, parseAssertions(caseRow), json);
                stub.setRulePassed(0);
                stub.setAssertionDetailsJson(writeAssertionDetails(failedScore));
                stub.setVerdict(EvalVerdict.FAIL);
                stub.setOpenjudgeStatus(OpenJudgeStatus.SKIPPED.name());
                stub.setScoresJson(null);
                if (stub.getErrorMessage() == null || stub.getErrorMessage().isBlank()) {
                    stub.setErrorMessage("工作流未成功：" + (status.isEmpty() ? "UNKNOWN" : status));
                }
                return;
            }
            if (workflow && EvalAssertions.missing(caseRow == null ? null : caseRow.getAssertionsJson(), json)) {
                stub.setRulePassed(null);
                stub.setAssertionDetailsJson(null);
                stub.setVerdict(EvalVerdict.PENDING_ASSERT);
                stub.setOpenjudgeStatus(OpenJudgeStatus.SKIPPED.name());
                stub.setScoresJson(null);
                return;
            }
            stub.setVerdict(EvalVerdict.ERROR);
            stub.setRulePassed(null);
            stub.setAssertionDetailsJson(null);
            stub.setScoresJson(null);
            stub.setOpenjudgeRawJson(null);
            stub.setOpenjudgeStatus(OpenJudgeStatus.SKIPPED.name());
            if (stub.getErrorMessage() == null || stub.getErrorMessage().isBlank()) {
                stub.setErrorMessage("试跑未成功：" + (status.isEmpty() ? "UNKNOWN" : status));
            }
            return;
        }

        // 没有断言：跑出了产物也不能当通过，标待补断言，门禁失败
        if (EvalAssertions.missing(caseRow == null ? null : caseRow.getAssertionsJson(), json)) {
            stub.setRulePassed(null);
            stub.setAssertionDetailsJson(null);
            stub.setVerdict(EvalVerdict.PENDING_ASSERT);
            stub.setOpenjudgeStatus(OpenJudgeStatus.SKIPPED.name());
            stub.setScoresJson(null);
            return;
        }

        RuleScoreResult score = RuleScorer.score(artifact, parseAssertions(caseRow), json);
        stub.setRulePassed(score.isRulePassed() ? 1 : 0);
        stub.setAssertionDetailsJson(writeAssertionDetails(score));
        ObjectNode scoresRoot = ruleScoresNode(score);
        // verdict 钉死：仅规则
        stub.setVerdict(score.isRulePassed() ? EvalVerdict.PASS : EvalVerdict.FAIL);

        applyOpenJudge(stub, artifact, caseRow, config, scoresRoot);
        try {
            stub.setScoresJson(json.writeValueAsString(scoresRoot));
        } catch (Exception ex) {
            stub.setScoresJson(null);
        }
    }

    /**
     * 软评分：本 run 有 Judge 模型且开关未显式关 → 解凭据 → 调 Port；否则 DISABLED。
     * <p>开关口径钉死为 {@link EvalRunConfig#judgeEnabled(JsonNode)}：{@code enabled=true}
     * <b>且</b> {@code judge_model_instance_id} 非空才调用。只有开关没有模型（历史行、
     * 套件默认开但建跑未选模型）一律 DISABLED，<b>零</b> Judge 出站。
     * <p>凭据口径：按实例 id 从模型中心解密后<b>环回透传</b>给本机 sidecar；
     * 解不出（实例停用 / 凭证缺失 / 解密失败）→ 本 case {@code ERROR}，
     * <b>不</b>退回 sidecar 环境变量 Key 冒充所选实例。
     * <p>合并 scores.openjudge；永不改 verdict / gate。
     */
    private void applyOpenJudge(EvalResult stub, EvalArtifact artifact, EvalCase caseRow,
                                JsonNode config, ObjectNode scoresRoot) {
        JsonNode scoring = parseScoring(caseRow);
        boolean runEnabled = EvalRunConfig.judgeEnabled(config);
        Long judgeModelInstanceId = EvalRunConfig.judgeModelInstanceId(config);
        if (!EvalRunConfig.caseOpenjudgeEnabled(scoring, runEnabled) || judgeModelInstanceId == null) {
            stub.setOpenjudgeStatus(OpenJudgeStatus.DISABLED.name());
            return;
        }

        // 先解凭据：失败即本 case ERROR（软通道），不再出站、不改 verdict/gate
        OpenJudgeJudge judge;
        try {
            judge = judgeModelResolver.resolve(judgeModelInstanceId);
        } catch (JudgeModelUnavailableException ex) {
            writeJudgeUnavailable(stub, scoresRoot, judgeModelInstanceId, ex.getMessage(), config);
            return;
        } catch (RuntimeException ex) {
            // 兜底：任何实现异常都按「凭据不可用」处理，消息只留异常类型
            writeJudgeUnavailable(stub, scoresRoot, judgeModelInstanceId,
                    "打分模型凭据不可用：" + ex.getClass().getSimpleName(), config);
            return;
        }

        OpenJudgeRequest request = new OpenJudgeRequest();
        request.setCaseKey(stub.getCaseKey());
        request.setArtifact(artifact);
        request.setReference(extractReference(caseRow));
        request.setExpectTools(extractExpectTools(caseRow));
        request.setGraders(resolveGraders(config, scoring, request.getReference(), request.getExpectTools()));
        request.setJudgeModelInstanceId(judgeModelInstanceId);
        // 凭据只进请求体（本机环回），不写日志、不入库
        request.setJudge(judge);
        request.setBaseUrl(EvalRunConfig.openjudgeBaseUrl(config, properties.getOpenjudge().getBaseUrl()));
        request.setTimeoutMs(EvalRunConfig.openjudgeTimeoutMs(config, properties.getOpenjudge().getTimeoutMs()));

        OpenJudgeScoreResult oj = openJudgePort.score(request);
        if (oj == null) {
            oj = OpenJudgeScoreResult.of(OpenJudgeStatus.ERROR, "OpenJudge 无返回");
        }
        OpenJudgeStatus status = oj.getStatus() == null ? OpenJudgeStatus.ERROR : oj.getStatus();
        stub.setOpenjudgeStatus(status.name());
        // 第二道闸：即使 Adapter 漏抹，落库前再按 Key 脱敏
        stub.setOpenjudgeRawJson(TextClip.trimmed(OpenJudgeScorerAdapter.redact(oj.getRawJson(), judge.getApiKey()),
                OpenJudgeScorerAdapter.RAW_MAX_CHARS));

        ObjectNode ojNode = scoresRoot.putObject("openjudge");
        ojNode.put("status", status.name());
        // 记下本 case 实际使用的 Judge 实例，便于报告/排障对账（只记 id，不记 Key）
        ojNode.put("judge_model_instance_id", judgeModelInstanceId);
        ojNode.put("judge_model", judge.getModel());
        if (oj.getScore() != null) {
            ojNode.put("score", oj.getScore());
        }
        if (oj.getReason() != null) {
            ojNode.put("reason", OpenJudgeScorerAdapter.redact(oj.getReason(), judge.getApiKey()));
        }
        if (oj.getMetadata() != null) {
            ojNode.set("metadata", oj.getMetadata());
        }
        // required=true：本刀只记标志，不改 verdict / gate（交付钉死）
        if (EvalRunConfig.openjudgeRequired(config)
                && (status == OpenJudgeStatus.ERROR || status == OpenJudgeStatus.SKIPPED)) {
            ojNode.put("required_missed", true);
        }
    }

    /**
     * 凭据不可用时的收尾：status=ERROR、不出站、不改 verdict / gate。
     * <p>故意不写 rawJson（可能是解密细节），只写可读原因与实例 id。
     *
     * @param stub                结果行
     * @param scoresRoot          scores 根
     * @param judgeModelInstanceId 选中的实例 id
     * @param reason              中文原因（不含密钥）
     * @param config              合并配置（用于 required 标记）
     */
    private void writeJudgeUnavailable(EvalResult stub, ObjectNode scoresRoot, Long judgeModelInstanceId,
                                       String reason, JsonNode config) {
        String safeReason = reason == null || reason.isBlank() ? "打分模型凭据不可用" : reason;
        stub.setOpenjudgeStatus(OpenJudgeStatus.ERROR.name());
        log.warn("打分模型凭据不可用，本 case 跳过评分 case={} judgeModelInstanceId={}：{}",
                stub.getCaseKey(), judgeModelInstanceId, safeReason);
        ObjectNode ojNode = scoresRoot.putObject("openjudge");
        ojNode.put("status", OpenJudgeStatus.ERROR.name());
        ojNode.put("judge_model_instance_id", judgeModelInstanceId);
        ojNode.put("reason", safeReason);
        ojNode.put("error", "JUDGE_CREDENTIAL_UNAVAILABLE");
        if (EvalRunConfig.openjudgeRequired(config)) {
            ojNode.put("required_missed", true);
        }
    }

    private List<String> resolveGraders(JsonNode config, JsonNode scoring, String reference,
                                        List<String> expectTools) {
        List<String> caseGraders = EvalRunConfig.caseOpenjudgeGraders(scoring);
        if (!caseGraders.isEmpty()) {
            return caseGraders;
        }
        Set<String> set = new LinkedHashSet<>(EvalRunConfig.openjudgeDefaultGraders(
                config, properties.getOpenjudge().getDefaultGraders()));
        if (set.isEmpty()) {
            set.add("RelevanceGrader");
        }
        if (reference != null && !reference.isBlank()) {
            set.add("CorrectnessGrader");
        }
        if (expectTools != null && !expectTools.isEmpty()) {
            set.add("ToolSelectionGrader");
        }
        return new ArrayList<>(set);
    }

    private String extractReference(EvalCase caseRow) {
        JsonNode expect = parseExpect(caseRow);
        if (expect == null) {
            return null;
        }
        JsonNode ref = expect.get("reference");
        if (ref != null && ref.isTextual() && !ref.asText().isBlank()) {
            return ref.asText().trim();
        }
        return null;
    }

    private List<String> extractExpectTools(EvalCase caseRow) {
        JsonNode expect = parseExpect(caseRow);
        List<String> list = new ArrayList<>();
        if (expect == null) {
            return list;
        }
        JsonNode tools = expect.get("expect_tools");
        if (tools == null) {
            tools = expect.get("expectTools");
        }
        if (tools != null && tools.isArray()) {
            for (JsonNode one : tools) {
                if (one != null && one.isTextual() && !one.asText().isBlank()) {
                    list.add(one.asText().trim());
                }
            }
        }
        return list;
    }

    private JsonNode parseExpect(EvalCase caseRow) {
        if (caseRow == null || caseRow.getExpectJson() == null || caseRow.getExpectJson().isBlank()) {
            return null;
        }
        try {
            return json.readTree(caseRow.getExpectJson());
        } catch (Exception ex) {
            return null;
        }
    }

    private JsonNode parseScoring(EvalCase caseRow) {
        if (caseRow == null || caseRow.getScoringJson() == null || caseRow.getScoringJson().isBlank()) {
            return null;
        }
        try {
            return json.readTree(caseRow.getScoringJson());
        } catch (Exception ex) {
            return null;
        }
    }

    private JsonNode parseAssertions(EvalCase caseRow) {
        if (caseRow == null || caseRow.getAssertionsJson() == null || caseRow.getAssertionsJson().isBlank()) {
            return json.createArrayNode();
        }
        try {
            return json.readTree(caseRow.getAssertionsJson());
        } catch (Exception ex) {
            return json.getNodeFactory().textNode("invalid_assertions_json");
        }
    }

    private String writeAssertionDetails(RuleScoreResult score) {
        try {
            return json.writeValueAsString(score.getDetails() == null ? List.of() : score.getDetails());
        } catch (Exception ex) {
            return "[]";
        }
    }

    private ObjectNode ruleScoresNode(RuleScoreResult score) {
        ObjectNode root = json.createObjectNode();
        ObjectNode rule = root.putObject("rule");
        rule.put("blocking_total", score.getBlockingTotal());
        rule.put("blocking_failed", score.getBlockingFailed());
        rule.put("warning_failed", score.getWarningFailed());
        return root;
    }

    private EvalTrialRequest buildRequest(EvalRun run, EvalResult stub, EvalCase caseRow, long timeoutMs) {
        EvalTrialRequest req = new EvalTrialRequest();
        req.setTenantId(run.getTenantId());
        req.setTargetType(run.getTargetType() == null ? EvalTargetType.AGENT.name() : run.getTargetType());
        req.setTargetId(run.getTargetId() != null ? run.getTargetId() : run.getAgentId());
        req.setAgentId(run.getAgentId());
        req.setEvalRunId(run.getId());
        req.setCaseKey(stub.getCaseKey());
        req.setCaseId(stub.getCaseId());
        req.setTimeoutMs(timeoutMs);
        req.setCachePolicy("bypass");
        req.setLocale(EvalSpecs.DEFAULT_LOCALE);
        req.setPlanAction("auto_approve");
        req.setMessage("（空用例）");
        if (caseRow != null && caseRow.getInputJson() != null && !caseRow.getInputJson().isBlank()) {
            JsonNode input = assembler.readNode(caseRow.getInputJson());
            if (input != null && input.isObject()) {
                JsonNode message = input.get("message");
                if (message != null && message.isTextual() && !message.asText().isBlank()) {
                    req.setMessage(message.asText().trim());
                }
                JsonNode locale = input.get("locale");
                if (locale != null && locale.isTextual() && !locale.asText().isBlank()) {
                    req.setLocale(locale.asText().trim());
                }
                JsonNode plan = input.get("plan_action");
                if (plan != null && plan.isTextual() && !plan.asText().isBlank()) {
                    req.setPlanAction(plan.asText().trim());
                }
                JsonNode cache = input.get("cache_policy");
                if (cache != null && cache.isTextual() && !cache.asText().isBlank()) {
                    req.setCachePolicy(cache.asText().trim());
                }
                req.setTurns(readTurns(input));
                if ((req.getMessage() == null || req.getMessage().isBlank())
                        && req.getTurns() != null && !req.getTurns().isEmpty()) {
                    req.setMessage(req.getTurns().get(0));
                }
                JsonNode query = input.get("query");
                if ((req.getMessage() == null || req.getMessage().isBlank() || "（空用例）".equals(req.getMessage()))
                        && query != null && query.isTextual() && !query.asText().isBlank()) {
                    req.setMessage(query.asText().trim());
                }
                req.setWorkflowInput(input);
                EvalHumanDecl.fill(req, input);
            }
        }
        return req;
    }

    /**
     * 从 input.turns 抽出各轮用户话。元素可以是字符串，或带 message 的对象。
     */
    private java.util.List<String> readTurns(JsonNode input) {
        JsonNode turns = input.get("turns");
        if (turns == null || !turns.isArray() || turns.isEmpty()) {
            return java.util.List.of();
        }
        java.util.List<String> messages = new java.util.ArrayList<>();
        for (JsonNode one : turns) {
            if (one == null || one.isNull()) {
                continue;
            }
            if (one.isTextual() && !one.asText().isBlank()) {
                messages.add(one.asText().trim());
                continue;
            }
            JsonNode message = one.get("message");
            if (message != null && message.isTextual() && !message.asText().isBlank()) {
                messages.add(message.asText().trim());
            }
        }
        return messages;
    }

    private Map<Long, EvalCase> loadCases(EvalRun run) {
        Map<Long, EvalCase> map = new HashMap<>();
        for (EvalCase one : cases.listByVersion(run.getSuiteId(), run.getSuiteVersion())) {
            if (one.getId() != null) {
                map.put(one.getId(), one);
            }
        }
        return map;
    }

    private EvalRunResp finishExecute(Long runId, Long operatorId) {
        EvalRun run = requireWritable(runId);
        if (run.isTerminal()) {
            // 可能已被 cancel 收尾并写过报告；仍允许幂等再生成
            List<EvalResult> rows = results.listByRun(runId);
            attachReport(run, rows, operatorId);
            return assembler.toRunResp(runs.findById(runId).orElse(run));
        }
        if (run.getStatus() == EvalRunStatus.CANCELING) {
            return assembler.toRunResp(run);
        }
        List<EvalResult> all = results.listByRun(runId);
        boolean anyNull = all.stream().anyMatch(EvalResult::isUnfinished);
        if (anyNull) {
            results.markUnfinished(runId, run.getTenantId(), EvalVerdict.SKIPPED, operatorId);
            all = results.listByRun(runId);
        }
        EvalRunStateMachine.applyExecuteFinish(run, all);
        // gate_passed 已由状态机按规则口径写好；报告不改 gate
        reportBuilder.buildAndAttach(run, all);
        runs.updateState(run, operatorId);
        operLogWriter.write("eval", "execute", "eval_run", String.valueOf(runId),
                "评测执行结束 " + run.getStatus().name()
                        + "（pass=" + run.getPassed() + ", fail=" + run.getFailed()
                        + ", error=" + run.getErrored() + ", skip=" + run.getSkipped()
                        + ", gate=" + run.getGatePassed() + "）");
        log.info("评测跑批执行结束 run={} status={} passed={} failed={} errored={} skipped={} gate={}",
                runId, run.getStatus(), run.getPassed(), run.getFailed(), run.getErrored(),
                run.getSkipped(), run.getGatePassed());
        return assembler.toRunResp(runs.findById(runId).orElse(run));
    }

    /**
     * 缓存命中落库：true→1、false→0、未知→null。
     *
     * @param cacheHit 产物上的缓存命中，可空
     * @return 库内 TINYINT 口径
     */
    private static Integer cacheHitFlag(Boolean cacheHit) {
        if (cacheHit == null) {
            return null;
        }
        return Boolean.TRUE.equals(cacheHit) ? 1 : 0;
    }

    /**
     * 提示词分段落库。追踪里没有分段时返回 null。
     *
     * @param artifact 产物
     * @return JSON 文本或 null
     */
    private String writePromptBreakdown(EvalArtifact artifact) {
        if (artifact.getPromptBreakdown() == null || artifact.getPromptBreakdown().isEmpty()) {
            return null;
        }
        try {
            return json.writeValueAsString(artifact.getPromptBreakdown());
        } catch (Exception ex) {
            return null;
        }
    }

    /**
     * 产物摘要 JSON。缓存命中、结束原因在追踪缺失时写 null，不写 false / 编造原因。
     */
    private String writeArtifactJson(EvalArtifact artifact) {
        try {
            ObjectNode node = json.createObjectNode();
            node.put("session_id", artifact.getSessionId());
            node.put("trace_id", artifact.getTraceId());
            node.put("status", artifact.getStatus());
            node.put("final_answer", artifact.getFinalAnswer());
            if (artifact.getFinishReason() == null) {
                node.putNull("finish_reason");
            } else {
                node.put("finish_reason", artifact.getFinishReason());
            }
            if (artifact.getCacheHit() == null) {
                node.putNull("cache_hit");
            } else {
                node.put("cache_hit", artifact.getCacheHit());
            }
            if (artifact.getLatencyMs() != null) {
                node.put("latency_ms", artifact.getLatencyMs());
            }
            if (artifact.getLlmCallCount() != null) {
                node.put("llm_call_count", artifact.getLlmCallCount());
            }
            if (artifact.getToolCallCount() != null) {
                node.put("tool_call_count", artifact.getToolCallCount());
            }
            if (artifact.getToolCalls() != null) {
                node.set("tool_calls", json.valueToTree(artifact.getToolCalls()));
            }
            if (artifact.getRouteDecisions() != null && !artifact.getRouteDecisions().isEmpty()) {
                node.set("route_decisions", json.valueToTree(artifact.getRouteDecisions()));
            }
            if (artifact.getChildAgentIds() != null && !artifact.getChildAgentIds().isEmpty()) {
                node.set("child_agent_ids", json.valueToTree(artifact.getChildAgentIds()));
            }
            if (artifact.getRetrieveHits() != null && !artifact.getRetrieveHits().isEmpty()) {
                node.set("retrieve_hits", json.valueToTree(artifact.getRetrieveHits()));
            }
            if (artifact.getFiles() != null) {
                node.set("files", json.valueToTree(artifact.getFiles()));
            }
            if (artifact.getMembers() != null && !artifact.getMembers().isEmpty()) {
                node.set("members", json.valueToTree(artifact.getMembers()));
            }
            if (artifact.getHandoffs() != null && !artifact.getHandoffs().isEmpty()) {
                node.set("handoffs", json.valueToTree(artifact.getHandoffs()));
            }
            if (artifact.getSteps() != null && !artifact.getSteps().isEmpty()) {
                node.set("steps", json.valueToTree(artifact.getSteps()));
            }
            if (artifact.getPromptBreakdown() != null && !artifact.getPromptBreakdown().isEmpty()) {
                node.set("prompt_breakdown", json.valueToTree(artifact.getPromptBreakdown()));
            }
            if (artifact.getUsage() != null) {
                node.set("usage", json.valueToTree(artifact.getUsage()));
            }
            if (artifact.getTurns() != null && !artifact.getTurns().isEmpty()) {
                node.set("turns", json.valueToTree(artifact.getTurns()));
            }
            if (artifact.getWorkflowRunId() != null) {
                node.put("workflow_run_id", artifact.getWorkflowRunId());
            }
            if (artifact.getReachedTerminal() != null) {
                node.put("reached_terminal", artifact.getReachedTerminal());
            }
            if (artifact.getPausedHuman() != null) {
                node.put("paused_human", artifact.getPausedHuman());
            }
            if (artifact.getNodes() != null && !artifact.getNodes().isEmpty()) {
                node.set("nodes", json.valueToTree(artifact.getNodes()));
            }
            return json.writeValueAsString(node);
        } catch (Exception ex) {
            return null;
        }
    }

    private EvalRun requireWritable(Long id) {
        EvalRun run = runs.findById(id)
                .orElseThrow(() -> new BizException(ErrorCode.NOT_FOUND, "评测跑批不存在"));
        if (!run.getTenantId().equals(tenantProvider.currentTenantId())) {
            throw new BizException(ErrorCode.NOT_FOUND, "评测跑批不存在");
        }
        return run;
    }

}
