package com.agenthub.runtime.application;

import com.agenthub.common.error.BizException;
import com.agenthub.common.text.UserFacingText;
import com.agenthub.memory.application.ContextWindowFacade;
import com.agenthub.memory.application.ExplicitMemoryExtractor;
import com.agenthub.memory.application.LongExtractService;
import com.agenthub.memory.application.MemoryPolicyAppService;
import com.agenthub.memory.application.MemoryRecallFacade;
import com.agenthub.memory.domain.model.MemoryItem;
import com.agenthub.memory.domain.model.MemoryPolicy;
import com.agenthub.memory.domain.model.WindowState;
import com.agenthub.memory.domain.service.MemoryTexts;
import com.agenthub.memory.domain.service.SessionTurnSource;
import com.agenthub.runtime.application.router.SchemeSessionFacts;
import com.agenthub.runtime.domain.model.MemoryFact;
import com.agenthub.runtime.domain.model.RunSession;
import com.agenthub.runtime.domain.model.TrialPlan;
import com.agenthub.runtime.domain.service.CauseDigest;
import com.agenthub.runtime.domain.service.LongMemoryNote;
import com.agenthub.runtime.domain.service.PromptInjectionHolder;
import com.agenthub.runtime.domain.service.SchemeHistoryWindow;
import com.agenthub.runtime.domain.service.TrialFailure;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 试跑和记忆、窗口的挂钩。所属域：runtime。
 * 用户轮只<b>投递</b>显式记住任务（异步，不等结果），随后处理窗口，再把摘要、近轮、短期记忆拼进用户消息。
 * 空闲收口后、取消、删除前才走会话级 LONG 抽取。每一轮成功或失败不抽。清空只丢热窗口并清批抽标记。
 * 抽取幂等 / 失败短路在 LongExtractService；本类只拼正文并转发。
 */
@Component
public class TrialMemoryCoordinator {

    private static final Logger log = LoggerFactory.getLogger(TrialMemoryCoordinator.class);

    private final MemoryPolicyAppService policies;
    private final ContextWindowFacade windows;
    private final MemoryRecallFacade recall;
    private final LongExtractService extracts;
    private final ExplicitMemoryExtractor explicitMemory;
    private final SessionTurnSource events;
    /** 方案会话丢掉旧轮后，用已落库的收口结论顶上；可空仅出现在不测预览的窄测 */
    private final SchemeSessionFacts schemeFacts;

    /**
     * @param policies       策略
     * @param windows        滑动窗口
     * @param recall         SHORT / LONG / AGENT
     * @param extracts       会话级长期偏好（空闲/取消/删除）
     * @param explicitMemory 显式记住的异步投递（N6：不得在请求线程等模型）
     * @param events         会话结束时重放正文
     * @param schemeFacts    方案会话收口里的结构化结论；预览超限且没有摘要时用来代替旧轮
     */
    public TrialMemoryCoordinator(MemoryPolicyAppService policies, ContextWindowFacade windows,
                                  MemoryRecallFacade recall, LongExtractService extracts,
                                  ExplicitMemoryExtractor explicitMemory, SessionTurnSource events,
                                  SchemeSessionFacts schemeFacts) {
        this.policies = policies;
        this.windows = windows;
        this.recall = recall;
        this.extracts = extracts;
        this.explicitMemory = explicitMemory;
        this.events = events;
        this.schemeFacts = schemeFacts;
    }

    /**
     * 在调用主聊天模型之前准备用户侧上下文。
     *
     * @param session  当前会话
     * @param userText 用户原文
     * @return 含摘要、近轮、短期记忆和当前用户话的文本
     * @throws TrialFailure Redis 或滚动摘要失败
     */
    public String prepareUser(RunSession session, String userText) {
        return prepareUser(session, userText, userText);
    }

    /**
     * 准备用户侧上下文，并允许「写进窗口的文本」和「显式记住看的原话」分开。
     *
     * <p>附件正文要留在窗口里，下一轮专家才读得到；显式记住仍只看用户打的字，
     * 避免文件里出现「记住」就被当成一条偏好。
     *
     * @param session    当前会话
     * @param windowText 写入窗口并拼进【当前用户】的文本，可含附件正文
     * @param memoryText 显式记住用的用户原话；空则不把附件正文送进记住通道
     * @return 含摘要、近轮、短期记忆和当前用户话的文本
     * @throws TrialFailure Redis 或滚动摘要失败
     */
    public String prepareUser(RunSession session, String windowText, String memoryText) {
        MemoryPolicy policy = policies.effective(session.getAgentId());
        long userId = session.getUserId() == null ? 0L : session.getUserId();
        String remembered = memoryText == null ? windowText : memoryText;
        try {
            // 用户再次开口 = 本会话进入新一轮：清掉上一次空闲批抽的终态标记
            // （DONE / FAILED / SKIPPED 任一都可能存在），让本次聊完再次空闲时表中无行、可以再抽一次。
            // 只删 memory_session_extract 的那一行，不改状态枚举、不碰显式「记住」通道；
            // 同一次空闲被扫两次仍由「已有终态 → already_processed」防重（期间没有用户轮，标记不会被清）。
            // agentId 为空是虚拟根，本方法正常不会被调用（调用方按 agent == null 直接跳过），这里仅作防御。
            if (session.getAgentId() != null) {
                extracts.clearSessionMarker(session.getId());
            }
            // 显式记住：主线程只做正则+开关判定，命中后投递到 memory 池即返回。
            // 这里绝不能再同步调抽取——那会 block 最长 60s，把本轮首字延迟整段吃掉（N6 红线）。
            // 刚抽出的偏好本轮不注入，下一轮 recallDurable 才读到，属预期行为。
            explicitMemory.dispatch(policy, session.getAgentId(), userId, session.getId(), remembered);
            WindowState state = windows.onUser(policy, session.getAgentId(), userId, session.getId(), windowText);
            List<MemoryItem> shorts = recall.shorts(policy, session.getAgentId(), session.getId());
            return windows.renderUser(state, windowText, shorts);
        } catch (BizException ex) {
            // 该文案会写成 ERROR 事件（用户可见）：只保留业务短句，Redis 地址一类细节不进用户面
            throw new TrialFailure(UserFacingText.safeMessage(ex, "本轮暂时无法继续，请稍后再试。"));
        }
    }

    /**
     * 只读拼会话前文：摘要 → 最近对话 → 当前用户，不写窗口、不做摘要、不投递记忆任务。
     *
     * <p>用途：工作台方案会话（虚拟根）与断点续作。它们没有 Agent 级窗口策略，
     * 但仍然需要「上一轮问了什么 / 用户刚选了什么」，否则入口判定与专家作答都只看得到一句话。
     *
     * <p>边界（与 {@link #prepareUser} 的分工）：
     * <ul>
     *   <li>不调 {@code windows.onUser} / {@code onAssistant}，方案会话的写窗口仍维持跳过；</li>
     *   <li>不塞短期记忆（判定与专家先统一按「前文 + 本轮」口径，避免多一套注入面）；</li>
     *   <li>近轮按现有记忆策略的轮数 / 字符上限裁掉旧轮；超限且没有已有摘要时，
     *       用收口里的结构化结论代替旧轮。没有结论就不补，只留最近若干轮。
     *       不为此新增一次摘要模型调用；</li>
     *   <li>Redis 不可用等异常降级为「只有当前用户段」的文本，保证占位标记仍在，
     *       子查询替换与判路由都不会把历史拼丢或重复。</li>
     * </ul>
     *
     * @param session  当前会话
     * @param userText 本轮用户原文
     * @return 含【会话摘要】/【最近对话】/【当前用户】的用户侧文本；失败时至少含【当前用户】
     */
    public String previewUser(RunSession session, String userText) {
        String current = userText == null ? "" : userText.trim();
        try {
            WindowState state = windows.previewWindow(session.getId());
            MemoryPolicy policy = policies.effective(session == null ? null : session.getAgentId());
            int maxTurns = policy == null || policy.getCtxMaxTurns() == null ? 12 : policy.getCtxMaxTurns();
            int maxChars = policy == null || policy.getCtxMaxChars() == null ? 16000 : policy.getCtxMaxChars();
            // 只读裁剪：不走 shrink，避免方案会话为了加上限去打摘要模型
            SchemeHistoryWindow.Result capped = SchemeHistoryWindow.cap(state, current, maxTurns, maxChars);
            WindowState window = capped.state();
            fillOverflowSubstitute(session, window, capped.overflow());
            return windows.renderUser(window, current, List.of());
        } catch (RuntimeException ex) {
            // 只读预览失败不能挡住本轮：降级为只有当前用户段，标记与 renderUser 保持一致
            log.warn("只读预览会话前文失败，已降级为仅当前用户 sessionId={} type={} cause={}",
                    session == null ? null : session.getId(),
                    ex.getClass().getSimpleName(), CauseDigest.of(ex));
            return "【当前用户】\n" + current;
        }
    }

    /**
     * 旧轮被裁掉且窗口里没有已有摘要时，用收口里的结构化结论填摘要段。
     * 没有结论就不补，禁止为补摘要再调模型。
     *
     * @param session  当前会话
     * @param window   已裁剪的窗口
     * @param overflow 是否丢掉了旧轮
     */
    private void fillOverflowSubstitute(RunSession session, WindowState window, boolean overflow) {
        if (!overflow || window == null) {
            return;
        }
        String existing = window.getSummary() == null ? "" : window.getSummary().trim();
        if (!existing.isBlank()) {
            return;
        }
        if (schemeFacts == null || session == null || session.getId() == null) {
            return;
        }
        List<String> facts = schemeFacts.collect(session.getId());
        if (facts == null || facts.isEmpty()) {
            return;
        }
        window.setSummary(String.join("\n", facts));
    }

    /**
     * 取本轮要注入的长期记忆：工作记忆 →【长期记忆说明】→ 用户偏好（本轮召回条目）。
     * <p>
     * <b>不再自己拼到系统提示尾部</b>：记忆在提示词里的位置是「业务段收口之后、Skill 与工具目录之前」，
     * 由 {@code PromptInjectionComposer} 统一安放。本方法只负责取数与成段，调用方把 block 交给装配器。
     * 原先的尾部追加以导致模型先读完工具清单才看到偏好，「该不该调工具」的判断带不上偏好。
     * <p>
     * 【长期记忆说明】是平台内置锁定文案（classpath 资源，见 {@link LongMemoryNote}）：
     * 只在长期记忆开启时拼，且与本轮是否召回到条目无关；关闭时整段不出现。
     * <p>
     * 同时带回本轮真正注入的 LONG 条目，供工具必填参数闸门判断「能否用已注入的长期记忆补参」。
     *
     * @param session 会话
     * @param query   本轮用户查询（含 OCR 文本）；空则 LONG 直接走 MySQL Top N，不做语义召回
     * @return 记忆段正文（关闭长期记忆且无工作记忆时为空串）与已注入记忆；策略关闭长期记忆时无召回条目
     */
    public Augmented recallDurable(RunSession session, String query) {
        MemoryPolicy policy = policies.effective(session.getAgentId());
        long userId = session.getUserId() == null ? 0L : session.getUserId();
        // 虚拟根没有 Agent：长期记忆按 0 号归属读取（等价「无 Agent 记忆」），
        // 不能直接拆 Long 导致空指针；会话内热窗口仍按会话 id 独立。
        long agentId = session.getAgentId() == null ? 0L : session.getAgentId();
        MemoryRecallFacade.Durable durable = recall.durable(policy, agentId, userId, query);
        // 长期记忆开关：只决定是否拼平台说明，不决定是否拼工作记忆（工作记忆走 AGENT 范围）
        boolean longEnabled = policy.getEnableLong() != null && policy.getEnableLong() == 1;
        StringBuilder block = new StringBuilder();
        if (!durable.agent().isBlank()) {
            block.append("【工作记忆】\n").append(durable.agent());
        }
        // 位置固定：已有工作记忆之后、本轮召回条目之前；没有条目也要出现，避免模型自称无权记忆
        if (longEnabled) {
            if (block.length() > 0) {
                block.append("\n\n");
            }
            block.append(LongMemoryNote.text());
        }
        if (!durable.pref().isBlank()) {
            if (block.length() > 0) {
                block.append("\n\n");
            }
            block.append("【用户偏好】\n").append(durable.pref());
        }
        // 只把真正拼进提示词的 LONG 转成事实，未注入的条目不得参与补参
        List<MemoryFact> facts = new ArrayList<>();
        for (MemoryItem item : durable.items()) {
            if (item == null) {
                continue;
            }
            facts.add(new MemoryFact(item.getFactKey(), item.getTitle(), item.getContent()));
        }
        return new Augmented(block.toString(), facts);
    }

    /**
     * @param memoryBlock   记忆段正文（{@code recallDurable} 的返回），已带【工作记忆】/【用户偏好】标记
     * @param injectedFacts 本轮已注入的长期记忆
     */
    public record Augmented(String memoryBlock, List<MemoryFact> injectedFacts) {

        public Augmented {
            injectedFacts = injectedFacts == null ? List.of() : List.copyOf(injectedFacts);
        }
    }

    /**
     * 模型调用前放上注入统计，供 LLM span 写入 attrs 和入参头。
     *
     * @param plan 已装配的计划
     */
    public void publishInjection(TrialPlan plan) {
        PromptInjectionHolder.set(plan == null ? null : plan.getInjection());
    }

    /**
     * 助手回复入库之后写入窗口。摘要失败不推翻已经生成的回复，只记日志。
     *
     * @param session 会话
     * @param text    助手正文
     */
    public void afterAssistant(RunSession session, String text) {
        if (text == null || text.isBlank()) {
            return;
        }
        MemoryPolicy policy = policies.effective(session.getAgentId());
        long userId = session.getUserId() == null ? 0L : session.getUserId();
        try {
            windows.onAssistant(policy, session.getAgentId(), userId, session.getId(), text);
        } catch (RuntimeException ex) {
            // 窗口写入失败会静默丢一轮上下文：带栈打，才能看出是 Redis 还是摘要模型的问题
            log.warn("助手轮写入窗口失败 sessionId={} type={} cause={}",
                    session.getId(), ex.getClass().getSimpleName(), CauseDigest.of(ex), ex);
        }
    }

    /**
     * 取消或删除前抽取长期偏好。成功或失败只是一轮结束，不能在那里抽。
     *
     * @param session 会话（取消时已是 CANCELLED；删除前可能仍是 RUNNING）
     */
    public void onClosed(RunSession session) {
        extractSessionLong(session);
    }

    /**
     * 空闲收口后的批抽入口（与 onClosed 同一条幂等路径）。
     * 调用方须已把会话标终态；本方法不改 status。
     *
     * @param session 已收口或仍 RUNNING 的会话快照
     */
    public void onIdleExtract(RunSession session) {
        extractSessionLong(session);
    }

    /**
     * 按本会话正文跑一次会话级 LONG 抽取（幂等在抽取服务）。
     */
    private void extractSessionLong(RunSession session) {
        if (session == null || session.getAgentId() == null || session.getUserId() == null) {
            log.info("会话级LONG跳过 reason=missing_ids sessionId={} agentId={} userId={}",
                    session == null ? null : session.getId(),
                    session == null ? null : session.getAgentId(),
                    session == null ? null : session.getUserId());
            return;
        }
        MemoryPolicy policy = policies.effective(session.getAgentId());
        String transcript = MemoryTexts.renderTurns(events.replay(session.getId()));
        log.info("会话级LONG进入 onSessionEnd sessionId={} agentId={} userId={} transcriptChars={}",
                session.getId(), session.getAgentId(), session.getUserId(),
                transcript == null ? 0 : transcript.length());
        extracts.onSessionEnd(policy, session.getAgentId(), session.getUserId(), session.getId(), transcript);
    }

    /**
     * 清空会话消息时丢掉热窗口，并清除批抽幂等标记，便于同一会话行之后再抽。
     *
     * @param sessionId 会话
     */
    public void invalidate(long sessionId) {
        try {
            windows.invalidate(sessionId);
        } catch (RuntimeException ex) {
            // 清空失败会导致下一轮继续带着旧上下文：带栈打，否则只能看到一句类名
            log.warn("清空上下文窗口失败 sessionId={} type={} cause={}",
                    sessionId, ex.getClass().getSimpleName(), CauseDigest.of(ex), ex);
        }
        extracts.clearSessionMarker(sessionId);
    }
}
