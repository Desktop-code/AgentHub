package com.agenthub.runtime.application.session;

import com.agenthub.common.error.BizException;
import com.agenthub.memory.application.MemoryPolicyAppService;
import com.agenthub.memory.application.SummaryModelResolver;
import com.agenthub.memory.domain.model.MemoryPolicy;
import com.agenthub.memory.domain.service.MemoryModelClient;
import com.agenthub.obs.domain.ObsTraceHolder;
import com.agenthub.runtime.domain.model.RunSession;
import com.agenthub.runtime.domain.model.TitleSource;
import com.agenthub.runtime.domain.model.TrialTurn;
import com.agenthub.runtime.domain.repository.RunSessionRepository;
import com.agenthub.runtime.domain.service.CauseDigest;
import com.agenthub.runtime.domain.service.PromptInjectionHolder;
import com.agenthub.runtime.domain.service.SessionTitleTexts;
import com.agenthub.runtime.infra.agentscope.TrialProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

import java.util.Optional;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * 首轮对话结束后异步生成会话标题。所属域：runtime。
 *
 * <p>职责：一轮成功收口后，由 {@link #maybeGenerateTitle} 判断要不要交标题任务；
 * 交了再拿问答正文，让 SUMMARY 槽模型概括成不超过 {@value SessionTitleTexts#TITLE_LIMIT}
 * 个汉字的短标题，写回 {@code agent_run_session.session_title}，来源标为 AUTO。
 * 收口处不写标题，也不用首问截断占位。
 *
 * <p>关键约束：
 * <ol>
 *   <li>跑在 {@code lightTaskExecutor} 上：这是「不阻塞用户响应、失败可降级」的轻量任务，
 *       不得丢进 router 池，也不能退回无界线程池；</li>
 *   <li>只在标题为空时写：用户可能已经手改（title_source=MANUAL），那种情况一律放弃。
 *       应用层判空只为省一次出站，真正的并发保护是仓储里那条带条件的 UPDATE；</li>
 *   <li>任何失败只记 warn 日志、不抛给调用方：标题是锦上添花，不能回头污染已经落库的一轮对话；
 *       失败时也不要把首问截断写成「最终标题」，否则会挡住后续补生成；</li>
 *   <li>{@code agentId} 可空（工作台虚拟根）：解析 SUMMARY 时走平台默认 / CHAT 降级；
 *       计量渠道仍用 CONSOLE，agentId 缺失时记 0；</li>
 *   <li>异步线程没有 Sa-Token 登录态，也不继承 {@code ObsTraceHolder} / {@code PromptInjectionHolder}，
 *       因此本类不读 {@code OperatorContext}，用户 id 一律从会话行取；出站仍走
 *       {@link MemoryModelClient}，计量渠道固定 CONSOLE。</li>
 * </ol>
 */
@Service
public class SessionTitleGeneratorAppService {

    private static final Logger log = LoggerFactory.getLogger(SessionTitleGeneratorAppService.class);

    /** 送进模型的单侧正文上限。标题只取主题，长正文既浪费 token 也容易让模型跑题 */
    private static final int SOURCE_LIMIT = 2000;

    /**
     * 标题提示词。硬性要求三点：只输出标题本身、不超过 10 个汉字、不要标点与解释。
     * 模型不一定会照做，因此后面还有一道 {@link SessionTitleTexts#clean(String)} 兜底。
     */
    private static final String INSTRUCTION = """
            请用不超过 10 个汉字概括以下对话的主题。直接输出标题，不要任何标点符号、引号或解释性文字。
            """;

    private final ThreadPoolTaskExecutor lightTaskExecutor;
    private final SummaryModelResolver summaryResolver;
    private final MemoryPolicyAppService memoryPolicies;
    private final MemoryModelClient models;
    private final RunSessionRepository sessions;
    private final TrialProperties properties;

    /**
     * @param lightTaskExecutor 标题任务实际运行的池。持有引用用于运行期观测（队列积压 / 占用线程数）：
     *                          本池拒绝策略是 CallerRuns，池满时任务会退回提交线程，运维需要能看到
     * @param summaryResolver   SUMMARY 槽解析（策略首选 → 槽 → 平台 → YAML → 可降 CHAT）
     * @param memoryPolicies    取该 Agent 的有效记忆策略，让标题跟随用户配置的摘要模型
     * @param models            出站调用，自带超时
     * @param sessions          读写 agent_run_session
     * @param properties        自动标题开关
     */
    public SessionTitleGeneratorAppService(@Qualifier("lightTaskExecutor") ThreadPoolTaskExecutor lightTaskExecutor,
                                           SummaryModelResolver summaryResolver,
                                           MemoryPolicyAppService memoryPolicies,
                                           MemoryModelClient models,
                                           RunSessionRepository sessions,
                                           TrialProperties properties) {
        this.lightTaskExecutor = lightTaskExecutor;
        this.summaryResolver = summaryResolver;
        this.memoryPolicies = memoryPolicies;
        this.models = models;
        this.sessions = sessions;
        this.properties = properties;
    }

    /**
     * 一轮成功收口后判断要不要提交异步标题。
     *
     * <p>为什么只在 message_count == 1 时触发：标题概括的是会话主题，首轮就定了；
     * 后续轮次再调模型纯属浪费 token。批准计划那条路径的 advance=false、轮次仍是 1，
     * 因此首轮「计划待批准 → 批准执行完」也能补上标题。调用方必须先落完轮次再进来，
     * 这里读到的才是累加后的轮次。
     *
     * <p>为什么这里不判标题是否已存在：判定要在异步线程读最新库值才准，
     * 由 {@link #asyncGenerateTitle} 自己做；这里只做「是否首轮、有没有助手正文」这一层过滤。
     *
     * <p>工作台虚拟根会话 {@code agentId} 常为空：优先把本轮粘性专家传给生成器解析 SUMMARY 槽；
     * 仍为空时生成器走平台 SUMMARY / CHAT 降级，不得因此整段跳过。
     * 本方法不写 {@code session_title}，也不把首问截断当成标题。
     *
     * <p>提交必须走传入的 {@code generator}。在本类里直接调 {@code this.asyncGenerateTitle}
     * 会绕过 Spring 异步代理，标题任务会堵在收口线程上。
     *
     * @param generator 真正提交异步任务的实例；收口方传入当前服务，判断逻辑不依赖它的字段
     * @param session   本轮会话（轮次已累加）
     * @param userText  用户这一轮原文
     * @param turn      本轮结果；助手正文为空（待批准）时不触发
     */
    public static void maybeGenerateTitle(SessionTitleGeneratorAppService generator, RunSession session,
                                           String userText, TrialTurn turn) {
        if (turn == null || turn.isAssistantSuppressed()) {
            return;
        }
        String answer = turn.getAssistantText();
        if (answer == null || answer.isBlank()) {
            return;
        }
        int count = session.getMessageCount() == null ? 0 : session.getMessageCount();
        if (count != 1) {
            return;
        }
        // 绑根会话用 agentId；工作台虚拟根用本轮粘性专家；都空则交给异步生成走平台槽
        Long modelAgentId = session.getAgentId() != null ? session.getAgentId() : session.getStickyAgentId();
        try {
            generator.asyncGenerateTitle(session.getId(), modelAgentId, userText, answer);
        } catch (RuntimeException ex) {
            // 线程池拒绝等提交期异常：标题可以没有，本轮响应必须正常返回
            log.warn("提交会话标题生成任务失败 sessionId={} type={} cause={}",
                    session.getId(), ex.getClass().getSimpleName(), CauseDigest.of(ex), ex);
        }
    }

    /**
     * 首轮对话结束后异步生成标题。调用方在整轮落库之后触发，不等待返回、不关心成败。
     *
     * @param sessionId       会话主键
     * @param agentId         Agent 主键，用于解析 SUMMARY 槽并计量；工作台虚拟根可空（走平台槽）
     * @param userQuery       用户这一轮的原始提问
     * @param assistantAnswer 助手这一轮的完整回答
     */
    @Async("lightTaskExecutor")
    public void asyncGenerateTitle(Long sessionId, Long agentId, String userQuery, String assistantAnswer) {
        if (sessionId == null) {
            log.warn("自动生成会话标题跳过 reason=missing_sessionId");
            return;
        }
        if (!properties.isAutoTitleEnabled()) {
            log.info("自动生成会话标题跳过 reason=switch_off sessionId={}", sessionId);
            return;
        }
        // 池线程可能先被别的任务借过：清掉线程级埋点，避免把上一次请求的 trace / 注入统计
        // 带进本任务的 LLM span（本任务没有自己的请求上下文，这些值都应为空）
        ObsTraceHolder.clear();
        PromptInjectionHolder.clear();
        logPoolState(sessionId);
        try {
            // 防御校验：任务排队期间用户可能已手改名，或已被另一条任务写过标题。
            // 有值就直接放弃，省掉一次出站；并发保护在仓储的条件 UPDATE 上。
            Optional<RunSession> found = sessions.findById(sessionId);
            if (found.isEmpty()) {
                log.info("自动生成会话标题跳过 reason=session_gone sessionId={}", sessionId);
                return;
            }
            RunSession session = found.get();
            if (hasTitle(session)) {
                log.info("自动生成会话标题跳过 reason=already_titled sessionId={} titleSource={}",
                        sessionId, session.getTitleSource());
                return;
            }
            String dialogue = dialogue(userQuery, assistantAnswer);
            if (dialogue.isEmpty()) {
                log.info("自动生成会话标题跳过 reason=empty_dialogue sessionId={}", sessionId);
                return;
            }
            // 解析 SUMMARY 槽：agentId 为空时跳过 Agent 绑定，直接平台 / ENV / CHAT 降级
            long modelId = requireSummaryModel(agentId);
            long userId = session.getUserId() == null ? 0L : session.getUserId();
            long meterAgentId = agentId == null ? 0L : agentId;
            String rawTitle = models.complete(meterAgentId, sessionId, userId, modelId, INSTRUCTION, dialogue);
            String cleanTitle = SessionTitleTexts.clean(rawTitle);
            if (cleanTitle.isEmpty()) {
                // 清洗后为空：不落库、不用首问冒充，左栏继续显示「新对话」，避免挡住后续补生成
                log.warn("自动生成会话标题放弃 reason=empty_after_clean sessionId={} modelId={} rawChars={}",
                        sessionId, modelId, rawTitle == null ? 0 : rawTitle.length());
                return;
            }
            // 条件写入：会话此刻仍无标题且未被手改才会命中，避免覆盖用户手动改的名字
            boolean written = sessions.updateAutoTitleIfAbsent(sessionId, cleanTitle, userId);
            log.info("自动生成会话标题结束 sessionId={} agentId={} modelId={} title={} written={}",
                    sessionId, agentId, modelId, cleanTitle, written);
        } catch (Exception e) {
            // 标题失败不能污染已经结束的一轮：只记日志，不重试、不抛给异步框架
            log.warn("自动生成会话标题失败, sessionId={}", sessionId, e);
        }
    }

    /**
     * 解析 SUMMARY 模型实例。
     *
     * @param agentId Agent 主键，可空（虚拟根走平台槽）
     * @return 可用实例 id
     * @throws BizException 三级解析与 CHAT 降级都无可用实例
     */
    private long requireSummaryModel(Long agentId) {
        MemoryPolicy policy = memoryPolicies.effective(agentId);
        return summaryResolver.requireSummary(policy, agentId);
    }

    /**
     * 判断该会话是否已有标题（含用户手改）。
     *
     * @param session 会话
     * @return true 表示已有标题或有手改标记，本次应放弃
     */
    private static boolean hasTitle(RunSession session) {
        if (TitleSource.MANUAL.name().equals(session.getTitleSource())) {
            return true;
        }
        return session.getSessionTitle() != null && !session.getSessionTitle().isBlank();
    }

    /**
     * 拼本轮问答正文，任何一侧为空都不影响另一侧。
     *
     * @param userQuery       用户提问，可空
     * @param assistantAnswer 助手回答，可空
     * @return 「用户：… / 助手：…」两行文本；两侧都空时返回空串
     */
    private static String dialogue(String userQuery, String assistantAnswer) {
        String user = clip(userQuery, SOURCE_LIMIT);
        String answer = clip(assistantAnswer, SOURCE_LIMIT);
        return (user.isEmpty() && answer.isEmpty()) ? "" : "用户：" + user + "\n助手：" + answer;
    }

    /**
     * 记录本池的占用与积压。标题任务出问题时，先看这里判断是模型慢还是池被别的任务占满。
     *
     * @param sessionId 会话，仅用于串起日志
     */
    private void logPoolState(Long sessionId) {
        ThreadPoolExecutor pool = lightTaskExecutor.getThreadPoolExecutor();
        if (pool == null) {
            return;
        }
        log.debug("自动生成会话标题开始 sessionId={} active={} queue={}",
                sessionId, pool.getActiveCount(), pool.getQueue().size());
    }

    /**
     * @param raw 原始文本，可空
     * @param max 最大字符数
     * @return 截断后的文本；空输入返回空串
     */
    private static String clip(String raw, int max) {
        if (raw == null) {
            return "";
        }
        String text = raw.trim();
        return text.length() <= max ? text : text.substring(0, max);
    }
}
