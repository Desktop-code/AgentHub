package com.agenthub.eval.infra;

import com.agenthub.common.error.BizException;
import com.agenthub.common.error.ErrorCode;
import com.agenthub.common.text.TextClip;
import com.agenthub.eval.application.EvalRunFlight;
import com.agenthub.eval.domain.model.EvalArtifact;
import com.agenthub.eval.domain.model.EvalTargetType;
import com.agenthub.eval.domain.model.EvalTrialRequest;
import com.agenthub.eval.domain.service.TrialEvalPort;
import com.agenthub.eval.domain.service.WorkflowEvalPort;
import com.agenthub.runtime.api.dto.EventResp;
import com.agenthub.runtime.api.dto.MessageResp;
import com.agenthub.runtime.api.dto.SessionResp;
import com.agenthub.runtime.application.TrialRunAppService;
import com.agenthub.runtime.application.session.TrialSessionAppService;
import com.agenthub.runtime.domain.model.RunStatus;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.request.RequestAttributes;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * TrialEvalPort 实现。所属域：eval 的 infra。
 * <p><b>唯一允许碰到 runtime 的出站口</b>：只调用
 * {@link TrialSessionAppService#create(Long)} / {@link TrialSessionAppService#rename(Long, String)} /
 * {@link TrialSessionAppService#cancel(Long)} 与
 * {@link TrialRunAppService#send(Long, String)} / {@link TrialRunAppService#approvePlan(Long)}。
 * <p>刻意不做：直调 ReAct/Executor、自开 HTTP 打 8080、OpenJudge、Embedding。
 * <p>channel=EVAL：现网会话表无 channel 列，本实现把 {@code eval:{runId}:{caseKey}} 写入
 * session_title，便于观测过滤（定稿 §2.2 的「标题带 eval_run_id + case_key」）。
 * <p>产物过程字段由 {@link EvalTraceArtifactReader} 从这次会话的调用追踪读取；
 * 工作区留下的文件由 {@link EvalWorkspaceFileReader} 从会话文件清单读取。
 * 不再从事件摘要拼工具名，也不把成败一律写成成功。
 * <p>重试：session 级 ≤1；超时用单次 Future.get，到期 cancel 会话，不再重炸。
 * <p><b>鉴权透传（hotfix）</b>：超时 worker 无 Spring {@code RequestContextHolder}，
 * Sa-Token 读不到登录态 →「未登录或登录已过期」。开跑前 {@link EvalSaRequestContext#capture()}，
 * worker 内 {@link EvalSaRequestContext#runWith} 恢复；不改 trial 门面签名、不第二套 HTTP 客户端。
 */
@Slf4j
@Component
public class TrialEvalPortImpl implements TrialEvalPort {

    /** 终答截断上限，避免 artifact_summary_json 膨胀 */
    private static final int FINAL_ANSWER_MAX = 4000;

    private final TrialSessionAppService sessions;
    private final TrialRunAppService runs;
    private final EvalTraceArtifactReader traces;
    private final EvalWorkspaceFileReader files;
    private final EvalRunFlight flight;
    private final WorkflowEvalPort workflowEval;

    /**
     * @param sessions 试跑会话门面
     * @param runs     试跑发送门面
     * @param traces   从调用追踪回填产物（可空结果不判 ERROR）
     * @param files    从工作区清单回填留下的产物文件
     * @param flight   in-flight 登记，供 cancel 级联
     */
    public TrialEvalPortImpl(TrialSessionAppService sessions, TrialRunAppService runs,
                             EvalTraceArtifactReader traces, EvalWorkspaceFileReader files,
                             EvalRunFlight flight) {
        this(sessions, runs, traces, files, flight, null);
    }

    /**
     * @param sessions     试跑会话门面
     * @param runs         试跑发送门面
     * @param traces       从调用追踪回填产物（可空结果不判 ERROR）
     * @param files        从工作区清单回填留下的产物文件
     * @param flight       in-flight 登记，供 cancel 级联
     * @param workflowEval 工作流现网运行入口；工作流评测必填
     */
    @Autowired
    public TrialEvalPortImpl(TrialSessionAppService sessions, TrialRunAppService runs,
                             EvalTraceArtifactReader traces, EvalWorkspaceFileReader files,
                             EvalRunFlight flight,
                             WorkflowEvalPort workflowEval) {
        this.sessions = sessions;
        this.runs = runs;
        this.traces = traces;
        this.files = files;
        this.flight = flight;
        this.workflowEval = workflowEval;
    }

    /**
     * {@inheritDoc}
     * <p>超时：在独立线程跑 send；到期取消会话并抛 BizException，由 Runner 收成 ERROR。
     * <p>身份：在请求线程捕获 {@link RequestAttributes}，worker 内恢复后再调 trial 门面。
     */
    @Override
    public EvalArtifact runCase(EvalTrialRequest request) {
        if (request == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "评测试跑请求不能为空");
        }
        EvalTargetType targetType = EvalTargetType.parseOrAgent(request.getTargetType());
        Long targetId = request.getTargetId() != null ? request.getTargetId() : request.getAgentId();
        if (targetType == EvalTargetType.WORKFLOW) {
            return runWorkflowCase(request);
        }
        if (targetId == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "评测试跑请求缺少被测对象");
        }
        if ((request.getMessage() == null || request.getMessage().isBlank())
                && (request.getTurns() == null || request.getTurns().isEmpty())) {
            throw new BizException(ErrorCode.BAD_REQUEST, "评测用例 message 不能为空");
        }
        // 必须在任何 worker 提交之前捕获：RequestContextHolder 不可继承
        RequestAttributes webAttrs = EvalSaRequestContext.capture();
        EvalSaRequestContext.requirePresent(webAttrs);

        long timeoutMs = Math.max(1_000L, request.getTimeoutMs());
        long wallStart = System.currentTimeMillis();

        // create / rename 仍在请求线程：与试跑页同鉴权前提。方案走现成 createFromMa，不另起引擎
        SessionResp session = targetType == EvalTargetType.MA
                ? sessions.createFromMa(targetId)
                : sessions.create(targetId);
        String sessionId = String.valueOf(session.getId());
        // 尽早登记，cancel 才能命中「还在 send 里」的会话
        if (request.getEvalRunId() != null) {
            flight.bind(request.getEvalRunId(), sessionId);
        }
        // 标题带 eval 标记；失败不阻断（rename 冲突极少，吞掉只打日志）
        try {
            sessions.rename(session.getId(), buildEvalTitle(request));
        } catch (RuntimeException ex) {
            log.warn("评测会话标题写入失败 session={}：{}", sessionId, ex.getMessage());
        }

        ExecutorService pool = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "eval-trial-" + sessionId);
            t.setDaemon(true);
            return t;
        });
        // send / approve 在 worker：恢复 RequestContextHolder，否则 Sa-Token 报未登录
        Future<EvalArtifact> future = pool.submit(() ->
                EvalSaRequestContext.runWith(webAttrs, () -> executeCase(session.getId(), sessionId, request)));
        try {
            EvalArtifact artifact = future.get(timeoutMs, TimeUnit.MILLISECONDS);
            if (artifact.getLatencyMs() == null) {
                artifact.setLatencyMs((int) Math.min(System.currentTimeMillis() - wallStart, Integer.MAX_VALUE));
            }
            return artifact;
        } catch (TimeoutException ex) {
            future.cancel(true);
            safeCancel(sessionId);
            throw new BizException(ErrorCode.BAD_REQUEST,
                    "评测 case 超时（" + timeoutMs + "ms）：" + request.getCaseKey());
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause() == null ? ex : ex.getCause();
            if (cause instanceof BizException biz) {
                throw biz;
            }
            throw new BizException(ErrorCode.INTERNAL, "评测试跑失败：" + brief(cause));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            safeCancel(sessionId);
            throw new BizException(ErrorCode.BAD_REQUEST, "评测试跑被中断：" + request.getCaseKey());
        } finally {
            pool.shutdownNow();
            if (request.getEvalRunId() != null) {
                flight.clear(request.getEvalRunId());
            }
        }
    }

    /**
     * 工作流评测：走现网试跑入口，超时与鉴权口径与 Agent 评测相同。
     *
     * @param request 须带工作流主键
     * @return 产物
     */
    private EvalArtifact runWorkflowCase(EvalTrialRequest request) {
        if (workflowEval == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "工作流评测入口未就绪");
        }
        if (request.getTargetId() == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "评测试跑请求缺少被测对象");
        }
        if ((request.getMessage() == null || request.getMessage().isBlank())
                && (request.getTurns() == null || request.getTurns().isEmpty())
                && (request.getWorkflowInput() == null || request.getWorkflowInput().isEmpty())) {
            throw new BizException(ErrorCode.BAD_REQUEST, "评测用例 message 不能为空");
        }
        RequestAttributes webAttrs = EvalSaRequestContext.capture();
        EvalSaRequestContext.requirePresent(webAttrs);
        long timeoutMs = Math.max(1_000L, request.getTimeoutMs());
        long wallStart = System.currentTimeMillis();
        ExecutorService pool = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "eval-workflow-" + request.getTargetId());
            t.setDaemon(true);
            return t;
        });
        Future<EvalArtifact> future = pool.submit(() ->
                EvalSaRequestContext.runWith(webAttrs, () -> workflowEval.runCase(request)));
        try {
            EvalArtifact artifact = future.get(timeoutMs + 1_000L, TimeUnit.MILLISECONDS);
            if (artifact.getLatencyMs() == null) {
                artifact.setLatencyMs((int) Math.min(System.currentTimeMillis() - wallStart, Integer.MAX_VALUE));
            }
            return artifact;
        } catch (TimeoutException ex) {
            future.cancel(true);
            throw new BizException(ErrorCode.BAD_REQUEST,
                    "评测 case 超时（" + timeoutMs + "ms）：" + request.getCaseKey());
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause() == null ? ex : ex.getCause();
            if (cause instanceof BizException biz) {
                throw biz;
            }
            throw new BizException(ErrorCode.INTERNAL, "评测试跑失败：" + brief(cause));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new BizException(ErrorCode.BAD_REQUEST, "评测试跑被中断：" + request.getCaseKey());
        } finally {
            pool.shutdownNow();
            if (request.getEvalRunId() != null) {
                flight.clear(request.getEvalRunId());
            }
        }
    }

    /**
     * {@inheritDoc}
     * <p><b>事务边界（必看）</b>：本方法必须运行在调用方事务之外。评测取消是
     * {@code EvalRunAppService.cancel} 里的 {@code @Transactional} 事务，而试跑会话
     * {@code TrialSessionAppService.cancel} 是 REQUIRED 事务；会话「本轮正在执行」抛
     * {@code BizException} 时，Spring 会把<b>外层</b>事务标记 rollback-only。
     * 即便这里 catch 掉异常，外层 commit 仍会抛 {@code UnexpectedRollbackException}（前端看到「系统繁忙」）。
     * 因此用 {@code NOT_SUPPORTED} 挂起外层事务，让会话取消失败只回滚它自己的事务，
     * 评测侧仍可正常把 run 收尾为 FAILED / PARTIAL。
     */
    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void cancelSession(String sessionId) {
        safeCancel(sessionId);
    }

    /**
     * 同一会话按轮次发送。多轮结果挂在 artifact.turns 下，不拆成平级用例。
     */
    private EvalArtifact executeCase(Long sessionPk, String sessionId, EvalTrialRequest request) {
        List<String> turns = request.getTurns() == null || request.getTurns().isEmpty()
                ? List.of(request.getMessage())
                : request.getTurns();
        MessageResp last = null;
        List<EvalArtifact.TurnSummary> summaries = new ArrayList<>();
        int index = 1;
        for (String message : turns) {
            last = executeTurn(sessionPk, request, message);
            EvalArtifact.TurnSummary one = new EvalArtifact.TurnSummary();
            one.setIndex(index++);
            one.setMessage(message);
            one.setSessionId(sessionId);
            if (last != null) {
                one.setStatus(last.getStatus());
                one.setFinalAnswer(TextClip.trimmed(last.getAssistantPreview(), FINAL_ANSWER_MAX));
            }
            summaries.add(one);
        }
        EvalArtifact artifact = toArtifact(sessionId, last, 0);
        artifact.setTurns(summaries);
        if (!summaries.isEmpty()) {
            summaries.get(summaries.size() - 1).setTraceId(artifact.getTraceId());
        }
        return artifact;
    }

    /**
     * 发一轮消息；若停在待批准计划，按 plan_action 自动批/拒（EVAL 通道默认 auto_approve）。
     */
    private MessageResp executeTurn(Long sessionId, EvalTrialRequest request, String message) {
        MessageResp resp = runs.send(sessionId, message);
        String action = request.getPlanAction() == null || request.getPlanAction().isBlank()
                ? "auto_approve" : request.getPlanAction().trim().toLowerCase(Locale.ROOT);
        // P&E：评测不得弹人工窗；skip 则保留 PENDING 状态交给 Runner 记 ERROR
        int guard = 0;
        while (resp != null && resp.isPlanPending() && guard++ < 3) {
            if ("auto_reject".equals(action)) {
                resp = runs.rejectPlan(sessionId);
                break;
            }
            if ("skip".equals(action)) {
                break;
            }
            resp = runs.approvePlan(sessionId);
        }
        return resp;
    }

    /**
     * 会话终态来自 trial 门面；工具、次数、缓存、分段、结束原因再从调用追踪回填。
     *
     * @param sessionId 评测会话
     * @param resp      最后一轮门面结果，可空
     * @param latencyMs 墙钟耗时
     * @return 产物摘要
     */
    private EvalArtifact toArtifact(String sessionId, MessageResp resp, long latencyMs) {
        EvalArtifact artifact = new EvalArtifact();
        artifact.setSessionId(sessionId);
        artifact.setLatencyMs((int) Math.min(latencyMs, Integer.MAX_VALUE));
        if (resp == null) {
            artifact.setStatus(RunStatus.FAILED.name());
            artifact.setErrorSummary("试跑无返回");
            traces.fill(artifact, sessionId);
            files.fill(artifact, sessionId);
            return artifact;
        }
        artifact.setStatus(resp.getStatus());
        artifact.setFinalAnswer(TextClip.trimmed(resp.getAssistantPreview(), FINAL_ANSWER_MAX));
        artifact.setErrorSummary(resp.getErrorSummary());
        if (resp.isPlanPending()
                && (artifact.getErrorSummary() == null || artifact.getErrorSummary().isBlank())) {
            artifact.setErrorSummary("计划待批准未自动处理");
        }
        // 用量先用事件合计垫底；追踪里有 token 时由 reader 覆盖
        artifact.setUsage(sumUsage(resp.getEvents()));
        traces.fill(artifact, sessionId);
        files.fill(artifact, sessionId);
        return artifact;
    }

    private EvalArtifact.UsageSummary sumUsage(List<EventResp> events) {
        if (events == null || events.isEmpty()) {
            return null;
        }
        int prompt = 0;
        int completion = 0;
        boolean any = false;
        for (EventResp event : events) {
            if (event.getTokenPrompt() != null) {
                prompt += event.getTokenPrompt();
                any = true;
            }
            if (event.getTokenCompletion() != null) {
                completion += event.getTokenCompletion();
                any = true;
            }
        }
        if (!any) {
            return null;
        }
        EvalArtifact.UsageSummary usage = new EvalArtifact.UsageSummary();
        usage.setPrompt(prompt);
        usage.setCompletion(completion);
        usage.setTotal(prompt + completion);
        return usage;
    }

    private void safeCancel(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        Long workflowRunId = WorkflowEvalPortImpl.parseRunId(sessionId);
        if (workflowRunId != null) {
            if (workflowEval != null) {
                workflowEval.cancelRun(workflowRunId);
            }
            return;
        }
        try {
            sessions.cancel(Long.parseLong(sessionId));
        } catch (BizException ex) {
            // 已终态 / 正在执行等冲突：收尾路径允许吞掉，避免二次炸
            log.info("评测取消会话跳过 session={}：{}", sessionId, ex.getMessage());
        } catch (RuntimeException ex) {
            log.warn("评测取消会话失败 session={}：{}", sessionId, ex.getMessage());
        }
    }

    private static String buildEvalTitle(EvalTrialRequest request) {
        String caseKey = request.getCaseKey() == null ? "-" : request.getCaseKey();
        String raw = "eval:" + request.getEvalRunId() + ":" + caseKey;
        return TextClip.trimmed(raw, 64);
    }


    private static String brief(Throwable ex) {
        String message = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
        int cut = message.indexOf('\n');
        return cut > 0 ? message.substring(0, cut) : message;
    }
}
