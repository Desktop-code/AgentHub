package com.agenthub.runtime.application;

import com.agenthub.obs.domain.ObsTraceHolder;
import com.agenthub.obs.domain.ObsTraceScope;
import com.agenthub.obs.domain.TraceRecorder;
import com.agenthub.obs.domain.model.ObsStatus;
import com.agenthub.obs.domain.model.TraceStart;
import com.agenthub.obs.domain.service.ObsAttrs;
import com.agenthub.runtime.domain.model.RunSession;
import com.agenthub.runtime.domain.service.CauseDigest;
import com.agenthub.runtime.domain.service.OnlineTurnScoreHook;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 试跑和调用追踪的衔接。所属域：runtime。
 * 埋点失败不改变试跑结果。这里只开关 trace，步骤树由 Router、模型和工具回调写入。
 * 一轮请求收尾后只通知线上打分挂钩，不等待打分结果。
 */
@Component
public class TrialObsHooks {

    private static final Logger log = LoggerFactory.getLogger(TrialObsHooks.class);

    private final TraceRecorder recorder;
    /** 线上打分挂钩；没有实现时对话路径不变 */
    private final OnlineTurnScoreHook onlineScore;

    /**
     * 窄测装配：不挂线上打分。
     *
     * @param recorder 可观测写入。失败已在实现里吞掉
     */
    public TrialObsHooks(TraceRecorder recorder) {
        this(recorder, (OnlineTurnScoreHook) null);
    }

    /**
     * @param recorder    可观测写入。失败已在实现里吞掉
     * @param onlineScore 线上打分挂钩，可空
     */
    public TrialObsHooks(TraceRecorder recorder, OnlineTurnScoreHook onlineScore) {
        this.recorder = recorder;
        this.onlineScore = onlineScore;
    }

    /**
     * @param recorder    可观测写入
     * @param onlineScore 容器里的挂钩，没有实现时为空
     */
    @Autowired
    public TrialObsHooks(TraceRecorder recorder, ObjectProvider<OnlineTurnScoreHook> onlineScore) {
        this.recorder = recorder;
        this.onlineScore = onlineScore == null ? null : onlineScore.getIfAvailable();
    }

    /**
     * 一条用户消息对应一条 RUNNING trace，并绑到当前线程。
     *
     * @param session 试跑会话
     * @param title   用户原文
     * @return 打开成功时的范围；失败时为 null
     */
    public ObsTraceScope begin(RunSession session, String title) {
        return recorder.beginConsole(new TraceStart(session.getId(), session.getAgentId(), session.getUserId(), title))
                .map(scope -> {
                    ObsTraceHolder.bind(scope);
                    return scope;
                })
                .orElse(null);
    }

    /**
     * 停等续跑：把停等时收口的那条 trace 重新打开并绑到当前线程。
     *
     * <p>选项卡点选 / 输入框回答询问仍是同一轮的继续，续跑的步骤要接在原来那条链路上，
     * 不能在调用追踪里另开一条新问题。traceId 为空（老等待行）或行已不可续时返回 null，
     * 由调用方按原口径新开一条，步骤不会丢。
     *
     * @param traceId 停等时记下的业务 traceId；可空
     * @return 可继续开步的范围；不续跑时为 null
     */
    public ObsTraceScope resume(String traceId) {
        if (traceId == null || traceId.isBlank()) {
            return null;
        }
        return recorder.resumeConsole(traceId)
                .map(scope -> {
                    ObsTraceHolder.bind(scope);
                    return scope;
                })
                .orElse(null);
    }

    /**
     * @param scope 本轮 trace，可空
     */
    public void finishOk(ObsTraceScope scope) {
        // 轮结束先丢掉本轮旁路（检索复用等），再收口 trace
        clearTurnSlots(scope);
        if (scope != null) {
            recorder.finish(scope, ObsStatus.OK, null);
        }
    }

    /**
     * @param scope  本轮 trace，可空
     * @param reason 失败说明，入库前会打码
     */
    public void finishError(ObsTraceScope scope, String reason) {
        finishError(scope, reason, null);
    }

    /**
     * @param scope        本轮 trace，可空
     * @param reason       失败说明，入库前会打码
     * @param finishReason 可空；撞限时写 timeout / max_rounds 等
     */
    public void finishError(ObsTraceScope scope, String reason, String finishReason) {
        finishError(scope, reason, finishReason, null);
    }

    /**
     * 同 {@link #finishError(ObsTraceScope, String, String)}，另写一份脱敏 cause 到 trace 扩展信息。
     *
     * <p>为什么需要：trace 是面板最外层那一行。失败时只有一句人话，
     * 排查「连通测成功、试跑失败」就还得逐层展开步骤；把 cause 提到 trace 级一眼可见。
     *
     * @param cause 失败时的原始异常，可空；<b>调用方保证已脱敏</b>（本方法再经 ObsTexts 打一遍）
     */
    public void finishError(ObsTraceScope scope, String reason, String finishReason, Throwable cause) {
        if (scope == null) {
            return;
        }
        clearTurnSlots(scope);
        // attrs 只在真有 cause 时才写：为空时 ObsAttrs.withCause 返回 null，不会污染既有 attrs
        recorder.finish(scope, ObsStatus.ERROR, reason, finishReason,
                ObsAttrs.withCause(null, CauseDigest.of(cause)));
    }

    /**
     * 请求结束时丢掉线程上的 trace，避免线程池串到下一轮。
     * 本轮检索复用一并清掉，池线程即使还拿着旧 scope 也看不到上一轮的结果。
     * 对话终态已经落定后，才通知线上打分；通知失败不影响本轮结果。
     */
    public void clear() {
        ObsTraceScope scope = ObsTraceHolder.current();
        clearTurnSlots(scope);
        ObsTraceHolder.clear();
        notifyTurnFinished(scope == null ? null : scope.traceId());
    }

    /**
     * 本轮旁路数据随 trace 一起失效。scope 为空则什么都不做。
     *
     * @param scope 本轮 trace；可空
     */
    private static void clearTurnSlots(ObsTraceScope scope) {
        if (scope != null) {
            scope.clearTurnSlots();
        }
    }

    /**
     * 会话取消时，把尚未结束的 trace 和步骤改成 CANCELLED。
     *
     * @param sessionId 试跑会话
     */
    public void cancel(long sessionId) {
        recorder.cancelSession(sessionId, "已取消");
        notifySessionCancelled(sessionId);
    }

    /**
     * 通知线上打分。挂钩抛错只记日志，不回写对话终态。
     *
     * @param traceId 本轮追踪，可空
     */
    private void notifyTurnFinished(String traceId) {
        if (onlineScore == null || traceId == null || traceId.isBlank()) {
            return;
        }
        try {
            onlineScore.onTurnFinished(traceId);
        } catch (RuntimeException ex) {
            log.warn("线上打分通知失败 trace={}：{}", traceId, ex.getMessage());
        }
    }

    /**
     * 取消后补通知。失败只记日志。
     *
     * @param sessionId 会话
     */
    private void notifySessionCancelled(long sessionId) {
        if (onlineScore == null) {
            return;
        }
        try {
            onlineScore.onSessionCancelled(sessionId);
        } catch (RuntimeException ex) {
            log.warn("线上打分取消通知失败 session={}：{}", sessionId, ex.getMessage());
        }
    }
}
