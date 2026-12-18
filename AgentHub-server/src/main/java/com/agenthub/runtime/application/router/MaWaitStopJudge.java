package com.agenthub.runtime.application.router;

import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.runtime.application.RouterTrialExecutor;
import com.agenthub.runtime.domain.model.EffectiveLimits;
import com.agenthub.runtime.domain.model.MaRunSpec;
import com.agenthub.runtime.domain.model.MeterScope;
import com.agenthub.runtime.domain.service.TrialFailure;
import com.agenthub.runtime.infra.agentscope.ReActTrialExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;

/**
 * 等待卡「停 / 答」的模型兜底判定。所属域：runtime 的 application（MA 专用）。
 *
 * <p>停 / 答：只在规则（{@code MaWaitStopIntent}）吃不准、且用户确实自己打字时才调用一次。
 * 不参与机械交接、不写交接短句、不规划下一步、不改名单；调用失败 / 超时 / 没有可用模型
 * 一律按「不当停、当作答复继续」，避免误杀正常答复。
 * 内容到达是另一条：失败、被拦下或没有结论时按还没判定处理，不立刻续跑，也不当成只选定了交付方式。
 *
 * <p>模型来源：复用方案已绑定的判路由 / 汇总模型（{@link RouterTrialExecutor#resolveRouterModel}，
 * 解析口径仍是 {@code AnswerAggregator} 那一份），不新增模型槽位；方案没绑定模型时直接跳过，
 * 不借用子 Agent 的模型。
 *
 * <p>为什么依赖 {@link RouterTrialExecutor} 而不是聚合器本体：聚合器在容器里没有 Bean，
 * 它是该执行器构造器内装配的协作者；本类若直接要聚合器，启动就找不到 Bean。
 *
 * <p>线程：请求线程内同步调用；单轮、不挂工具，最多一次出站。
 */
@Component
public class MaWaitStopJudge {

    private static final Logger log = LoggerFactory.getLogger(MaWaitStopJudge.class);

    /** 单次判定墙钟上限：判定只决定「停 / 继续」，不能拖住用户等待。 */
    private static final long JUDGE_TIMEOUT_MS = 10_000L;

    private final RouterTrialExecutor router;
    private final ReActTrialExecutor react;

    /**
     * @param router 容器里的编排执行器：判路由 / 汇总模型的唯一出口
     * @param react  单轮模型调用
     */
    public MaWaitStopJudge(RouterTrialExecutor router, ReActTrialExecutor react) {
        this.router = router;
        this.react = react;
    }

    /**
     * 判断用户自填回复是否应结束本轮。
     *
     * @param parent   编排根；旧 Agent 固定串行时可能为空
     * @param spec     方案执行来源；可空
     * @param userId   会话归属人（计量归属）
     * @param sessionId 会话主键
     * @param question 当前等待的问句；可空
     * @param options  当前可点选项文案；可空
     * @param reply    用户自填原文
     * @return true 表示结束本轮；模型不可用 / 失败 / 超时一律 false
     */
    public boolean shouldStop(AgentDef parent, MaRunSpec spec, long userId, long sessionId,
                              String question, List<String> options, String reply) {
        if (reply == null || reply.isBlank()) {
            return false;
        }
        Optional<Long> model = router.resolveRouterModel(parent, spec);
        if (model.isEmpty()) {
            // 方案没绑定可用模型：不强行借别的模型，按继续处理
            log.info("等待卡回复判定跳过：方案未绑定可用判路由 / 汇总模型 sessionId={}", sessionId);
            return false;
        }
        // 判定只允许 1 次 LLM 调用、不挂工具，上限写死
        EffectiveLimits limits = new EffectiveLimits(JUDGE_TIMEOUT_MS, 1, 10_000L, 0, 0,
                JUDGE_TIMEOUT_MS, 1, 1, 4_000);
        Long rootId = parent == null ? null : parent.getId();
        String text;
        try {
            text = react.evaluateWaitStop(
                    MeterScope.console(rootId, model.get(), sessionId, userId),
                    MaWaitStopTexts.systemPrompt(),
                    MaWaitStopTexts.judgeInput(question, options, reply),
                    limits);
        } catch (TrialFailure ex) {
            // 超时 / 出站失败都不算停止：用户答复照常交给下一步，避免误杀
            log.info("等待卡回复判定失败，按继续处理 sessionId={} reason={}", sessionId, ex.getMessage());
            return false;
        } catch (RuntimeException ex) {
            log.warn("等待卡回复判定异常，按继续处理 sessionId={} type={}", sessionId,
                    ex.getClass().getSimpleName());
            return false;
        }
        boolean stop = MaWaitStopTexts.isStop(text);
        log.info("等待卡回复判定完成 sessionId={} stop={}", sessionId, stop);
        return stop;
    }

    /**
     * 判断用户这次选择是材料本身、承诺下一条自己提供，还是只选定了交付方式。
     *
     * <p>只看模型给出的结构化结论，不按选项文案里的字样做特例。
     * 判定提示是平台手拼的短契约，出站前必须补上当前生效的平台前缀，
     * 否则会被「系统提示词未带平台前缀」拦下，模型一次都不会请求。
     * 模型不可用、被拦下、超时、抛错或没有给出三种结论之一时，返回未判定。
     * 未判定不能当成「已带来内容」立刻续跑，也不能当成「只选定了交付方式」。
     *
     * @param parent    编排根；旧 Agent 固定串行时可能为空
     * @param spec      方案执行来源；可空
     * @param userId    会话归属人（计量归属）
     * @param sessionId 会话主键
     * @param question  当前等待的问句；可空
     * @param options   当前可点选项文案；可空
     * @param reply     用户这次选择原文（服务端权威选项文案）
     * @return 三种结论之一；空回复按内容本身（不发出站）；失败按未判定
     */
    public MaWaitStopTexts.AnswerArrival arrival(AgentDef parent, MaRunSpec spec, long userId, long sessionId,
                                                 String question, List<String> options, String reply) {
        if (reply == null || reply.isBlank()) {
            return MaWaitStopTexts.AnswerArrival.CONTENT;
        }
        Optional<Long> model = router.resolveRouterModel(parent, spec);
        if (model.isEmpty()) {
            // 判不了就不能假定材料已经在这次选择里，也不能假定只是选定了交付方式
            log.info("回答内容判定跳过：方案未绑定可用判路由 / 汇总模型，按未判定 sessionId={}", sessionId);
            return MaWaitStopTexts.AnswerArrival.UNDECIDED;
        }
        EffectiveLimits limits = new EffectiveLimits(JUDGE_TIMEOUT_MS, 1, 10_000L, 0, 0,
                JUDGE_TIMEOUT_MS, 1, 1, 4_000);
        Long rootId = parent == null ? null : parent.getId();
        String text;
        try {
            /*
             * 判定提示不走模板装配。出站前补上当前生效的平台前缀，
             * 否则 AssembledPromptGuard 会直接拒绝。
             */
            text = react.evaluateAnswerReady(
                    MeterScope.console(rootId, model.get(), sessionId, userId),
                    react.systemPromptWithPrefix(MaWaitStopTexts.answerReadySystemPrompt()),
                    MaWaitStopTexts.answerReadyInput(question, options, reply),
                    limits);
        } catch (TrialFailure ex) {
            log.info("回答内容判定失败，按未判定 sessionId={} reason={}", sessionId, ex.getMessage());
            return MaWaitStopTexts.AnswerArrival.UNDECIDED;
        } catch (RuntimeException ex) {
            log.warn("回答内容判定异常，按未判定 sessionId={} type={}", sessionId,
                    ex.getClass().getSimpleName());
            return MaWaitStopTexts.AnswerArrival.UNDECIDED;
        }
        MaWaitStopTexts.AnswerArrival arrival = MaWaitStopTexts.arrivalOf(text);
        if (arrival == MaWaitStopTexts.AnswerArrival.UNDECIDED) {
            log.info("回答内容判定没有给出结论，按未判定 sessionId={}", sessionId);
            return arrival;
        }
        log.info("回答内容判定完成 sessionId={} arrival={}", sessionId, arrival);
        return arrival;
    }

    /**
     * 判断用户是否明确承诺在下一条消息里自己提供所需内容。
     *
     * <p>只选定交付方式不是这种承诺。未判定也按「先别当成内容已到」返回 true，
     * 避免判定失败后立刻把同一位重跑。
     *
     * @param parent    编排根；可空
     * @param spec      方案执行来源；可空
     * @param userId    会话归属人
     * @param sessionId 会话主键
     * @param question  当前等待的问句；可空
     * @param options   当前可点选项文案；可空
     * @param reply     用户这次选择原文
     * @return true 表示要等用户的下一条消息，或这次判定没有结论
     */
    public boolean awaitsNextMessage(AgentDef parent, MaRunSpec spec, long userId, long sessionId,
                                     String question, List<String> options, String reply) {
        MaWaitStopTexts.AnswerArrival arrival = arrival(parent, spec, userId, sessionId, question, options, reply);
        return arrival == MaWaitStopTexts.AnswerArrival.NEXT_MESSAGE
                || arrival == MaWaitStopTexts.AnswerArrival.UNDECIDED;
    }
}
