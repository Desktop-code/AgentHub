package com.agenthub.runtime.application.router;

import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.agent.domain.model.AgentRuntimeConfig;
import com.agenthub.runtime.domain.model.MaRunSpec;
import com.agenthub.runtime.domain.service.TrialProgress;

import java.util.Optional;

/**
 * 本轮计划收口后挂模型综述。所属域：runtime（路由后串行）。
 *
 * <p>首跑 {@link RouterThenSequenceTopology} 与续跑 {@code RouterTrialExecutor} 共用这一处，
 * 不再各写一份。只在方案开关打开、且本轮真的出了平台收口时请求一次综述。
 *
 * <p>关键约束：
 * <ul>
 *   <li>开关关着直接返回：平台拼接已在 {@link RoundPlanClosing#emit} 时推过，这里不再调模型；</li>
 *   <li>综述成功：把这次调用自己的思考与正文挂回同一张 {@code ma-close-} 卡再推出去；</li>
 *   <li>失败 / 超时 / 空回复 / 模型不可用 / 调用中途抛出：再推压着的平台拼接，
 *       不改变整轮已经成功收口的结论。</li>
 * </ul>
 */
public final class RoundClosingModelSummary {

    private RoundClosingModelSummary() {
    }

    /**
     * 平台汇总之后补一次模型综述。
     *
     * <p>调用顺序固定：{@link RoundPlanClosing#emit} 先形成平台收口；开关打开时先不推页面，
     * 再走这里。成功时直播第一张收口就是「模型思考 → 综述正文 → 产物」。
     *
     * @param answers       综述出站；不可空
     * @param closing       刚出的平台收口；空表示本轮不允许收口
     * @param parent        编排根；方案链路可空
     * @param spec          方案执行来源；可空
     * @param runtime       运行配置（读模型综述开关）
     * @param userId        平台用户
     * @param sessionId     会话
     * @param deadlineNanos 父墙钟
     * @param progress      直播出口
     */
    public static void append(AnswerAggregator answers, RoundPlanClosing.Document closing, AgentDef parent,
                              MaRunSpec spec, AgentRuntimeConfig runtime, long userId, long sessionId,
                              long deadlineNanos, TrialProgress progress) {
        // 开关关着或本轮没有收口：平台拼接已按原口径处理，这里不再请求综述
        if (closing == null || runtime == null || !runtime.maModelSummaryOn() || answers == null) {
            return;
        }
        boolean attached = false;
        try {
            Optional<AnswerAggregator.RoundSummary> summary =
                    answers.summarizeRoundClosing(parent, spec, closing.bodyJson(), userId, sessionId, deadlineNanos);
            if (summary.isPresent()) {
                AnswerAggregator.RoundSummary result = summary.get();
                attached = RoundPlanClosing.attachModelSummary(
                        closing.planId(), result.text(), result.thinking(), progress);
            }
        } finally {
            // 没挂上综述（失败、空回复、模型不可用，或调用中途抛出）：这时才推平台拼接
            if (!attached) {
                RoundPlanClosing.publishHeld(closing.planId(), progress);
            }
        }
    }
}
