package com.agenthub.runtime.application.router;

import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.agent.domain.model.AgentRuntimeConfig;
import com.agenthub.agent.domain.model.RouterAnswerMode;
import com.agenthub.obs.domain.ObsTraceScope;
import com.agenthub.runtime.application.prompt.SystemPromptAssembler;
import com.agenthub.runtime.application.TrialBindingLoader;
import com.agenthub.runtime.domain.model.EffectiveLimits;
import com.agenthub.runtime.domain.model.MaRunSpec;
import com.agenthub.runtime.domain.model.MeterScope;
import com.agenthub.runtime.domain.model.TrialTrace;
import com.agenthub.runtime.domain.model.TrialTurn;
import com.agenthub.runtime.domain.service.CauseDigest;
import com.agenthub.runtime.domain.service.modelreply.CompeteVerdictParser;
import com.agenthub.runtime.domain.service.limit.LimitHitReasons;
import com.agenthub.runtime.domain.service.TrialFailure;
import com.agenthub.runtime.domain.service.TrialProgress;
import com.agenthub.runtime.domain.service.TrialTexts;
import com.agenthub.runtime.infra.agentscope.ReActTrialExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static com.agenthub.runtime.application.router.ChildOutcome.hasAnswer;
import static com.agenthub.runtime.application.router.ChildOutcome.keyOf;

/**
 * 终答汇总：CONCAT 拼接 / SUMMARIZE 父模型整合 / VOTE 投票选一路原文。所属域：runtime。
 *
 * <p>为什么独立成类：这四种策略（含各自降级）原本散在 3000 行的模板执行器里，
 * 与模板分支、子执行、观测缠绕在一起。抽出来后模板执行器只负责「跑完子 Agent 拿到 outcomes」，
 * 汇总语义集中一处，便于单独审阅。
 *
 * <p><b>不可动的契约</b>：
 * <ul>
 *   <li>SUMMARIZE / VOTE 失败一律降级 CONCAT，但墙钟超时（finishReason=TIMEOUT）必须原样抛出，不降级；</li>
 *   <li>VOTE 票池 0 路 / 1 路不调模型，直接走既有口径；</li>
 *   <li>降级中文说明的文案不变；SUMMARIZE 的正文改为流式投递（边收边推），
 *       只有未投递时才在末尾补推整段，避免同一段正文被推两次。</li>
 * </ul>
 *
 * <p>构造方式：由 {@code RouterTrialExecutor} 在自身构造器内 new（非 Spring Bean），
 * 这样模板执行器的构造器签名不变，既有单测无需改动。
 */
public class AnswerAggregator {

    private static final Logger log = LoggerFactory.getLogger(AnswerAggregator.class);

    /** 投票时给评委看的单个子终答长度硬顶：超过就截断，避免一次评选吃掉父墙钟 */
    private static final int VOTE_ANSWER_LIMIT = 3000;

    /**
     * 模型综述的墙钟硬顶：它是收口卡上的一段附加说明，不能让整轮在最后一步无限等待。
     * 与主及时纠错同为 30 秒；父墙钟更短时取剩余时间。
     */
    private static final long ROUND_SUMMARY_TIMEOUT_CAP_MS = 30_000L;

    /**
     * 综述思考的展示硬顶：思考要落进收口 JSON、直播与回放共用，不能无限长。
     * 超长按整字截断并补省略号，避免一次收口把事件正文撑大。
     */
    private static final int ROUND_SUMMARY_THINKING_LIMIT = 4_000;

    /**
     * 一次成功的模型综述：正文 + 这次调用自己的思考。
     *
     * <p>两者一起挂在同一张收口卡上：思考是本次综述调用的推理，不是成员的思考；
     * 正文是模型写的那段综述。没有思考时 {@code thinking} 为空串，卡片不画空折叠行。
     *
     * @param text     综述正文
     * @param thinking 本次综述调用的思考；可空
     */
    public record RoundSummary(String text, String thinking) {

        /** 归一化：去首尾空白，空值统一成空串，避免下游对 null 分支。 */
        public RoundSummary {
            text = text == null ? "" : text.trim();
            thinking = thinking == null ? "" : thinking.trim();
        }
    }

    /** 判路由 / 汇总 / 投票的模型来源解析 */
    private final TrialBindingLoader loader;

    /** 父 Agent 的平台前缀（判路由 / 汇总 / 投票共用同一份用途模板） */
    private final SystemPromptAssembler prompts;

    /** 汇总与投票的模型调用 */
    private final ReActTrialExecutor react;

    /**
     * @param loader  解析判路由 / 汇总 / 投票用途的模型实例
     * @param prompts 拼平台前缀，保证三段提示词口径一致
     * @param react   调模型的执行器（summarize / judge）
     */
    public AnswerAggregator(TrialBindingLoader loader, SystemPromptAssembler prompts, ReActTrialExecutor react) {
        this.loader = loader;
        this.prompts = prompts;
        this.react = react;
    }

    /**
     * 一条消息里的多个问题：各自出正文，再给整轮一条收口。所属域：runtime。
     *
     * <p>为什么不能走 {@link #finishAnswer}：SUMMARIZE / VOTE 会把两问合成一段，
     * 用户要的是各车间自己的结论，而不是再调一次模型把拼接稿说成汇总。
     * 子正文已经在各自参与者块上。这里另走已有的「方案结论」通道，推出
     * {@link RoundCloseout}：各方案要点，不带 {@code ###} 拼接稿。
     * 落库名交给调用方写进本轮 {@code conclusionName}，刷新后仍是卡片之后的那一条。
     *
     * @param outcomes 各问的目标执行结果（含失败 / 跳过占位）
     * @return 收口正文作为终答；没有结果时正文为空、不记结论名
     */
    public AggregateOutcome separateAnswers(List<ChildOutcome> outcomes) {
        return separateAnswers(null, outcomes, null);
    }

    /**
     * 多问收口，并在直播上立刻推「方案结论」。
     *
     * <p>入口名是整轮身份。空名字退成「最终产物」，避免收口卡因为没有标题被丢掉，
     * 也不借用最后一个车间的名字。
     *
     * @param rootName 入口方案展示名；可空
     * @param outcomes 各问结果
     * @param progress 直播出口；可空（只准备落库正文）
     * @return 带结论名的终答；没有要点时不记结论名、也不推标记
     */
    public AggregateOutcome separateAnswers(String rootName, List<ChildOutcome> outcomes, TrialProgress progress) {
        if (outcomes == null || outcomes.isEmpty()) {
            TrialTurn empty = new TrialTurn();
            empty.setAssistantText("");
            return new AggregateOutcome(empty, List.of(), null, -1);
        }
        // 要点不是拼接稿：各专家全文已经在自己的卡上，这里再贴 ### 会被投影拆走
        String closeout = RoundCloseout.textOf(outcomes);
        if (closeout.isBlank()) {
            return new AggregateOutcome(mergeTurns(outcomes, ""), List.of(), null, -1);
        }
        String name = rootName == null || rootName.isBlank() ? "最终产物" : rootName.trim();
        if (progress != null) {
            // 先标记再正文，和真汇总同一顺序：投影靠标记另起一条，不续到最后一位专家
            progress.route("方案结论：" + name);
            progress.assistant(closeout);
        }
        return new AggregateOutcome(mergeTurns(outcomes, closeout), List.of(), null, -1, name, null);
    }

    /**
     * 按汇总策略产出终答。CONCAT 按序拼接；SUMMARIZE 用父模型一轮汇总；
     * VOTE 把成功子终答当票池选 1 路原文。等齐后再出终答（不做「先完成先推段」）。
     *
     * @param parent        编排根
     * @param spec          方案来源；可空
     * @param parentLimits  父墙钟与轮次上限
     * @param runtime       运行配置（汇总策略从这里读）
     * @param userText      用户原问
     * @param outcomes      全部子结果（含失败 / 跳过占位）
     * @param intents       派发时的意图列表
     * @param deadlineNanos 父墙钟截止
     * @param progress      可空
     * @param trace         可空
     * @param routeSpan     ROUTE 步骤 id；可空（汇总/投票 LLM 挂它下面）
     * @return 终答 + 需要进 SYSTEM 事件 / 时间线的说明
     * @throws TrialFailure 墙钟超时（不降级）
     */
    public AggregateOutcome finishAnswer(AgentDef parent, MaRunSpec spec, EffectiveLimits parentLimits,
                                         AgentRuntimeConfig runtime, String userText, List<ChildOutcome> outcomes,
                                         List<RoutedIntent> intents, long userId, long sessionId, long deadlineNanos,
                                         TrialProgress progress, ObsTraceScope trace, Long routeSpan) {
        String concat = concatAnswers(outcomes);
        RouterAnswerMode mode = runtime.answerModeEnum();
        List<String> notices = new ArrayList<>();
        String aggregateLine = null;
        /**
         * 汇总正文是否已经在汇总那一步边收边推给页面。
         * <p>true 时本方法末尾不得再整段推一次，否则页面会出现「流式正文 + 整段重影」；
         * 只有汇总没投递（无父模型 / 推正文前就失败降级）时才补推拼接正文。
         */
        boolean answerDelivered = false;
        if (mode == RouterAnswerMode.VOTE) {
            // 票池只收「有正文的成功子」；失败 / 跳过子仍占位但不参与投票
            List<ChildOutcome> pool = outcomes.stream().filter(item -> item.hasAnswer()).toList();
            VotePick pick = voteWinner(parent, spec, userText, pool, userId, sessionId, deadlineNanos,
                    parentLimits, progress, trace, routeSpan);
            int failed = 0;
            for (ChildOutcome outcome : outcomes) {
                if (outcome.error() != null && !outcome.skipped()) {
                    failed++;
                }
            }
            amendVoteAttrs(trace, routeSpan, pick, pool.size(), failed);
            notices.addAll(pick.notices());
            aggregateLine = pick.segmentLine();
            if (pick.winner() != null) {
                // 终答＝赢家原文，不做二次改写 / 拼接；token 与产物仍按全部子汇总。
                // 各位的结论已经按参与者推过，这里再推赢家会把同一段正文再贴一次。
                TrialTurn turn = mergeTurns(outcomes, pick.winner().turn().getAssistantText());
                return new AggregateOutcome(turn, notices, aggregateLine,
                        indexOfOutcome(outcomes, pick.winner()));
            }
        }
        if (mode == RouterAnswerMode.SUMMARIZE && outcomes.size() >= 1) {
            // 汇总模型与判路由同源：方案里配了就用方案的，否则回落 Agent 的 ROUTER/CHAT 槽
            Optional<Long> parentModel = resolveRouterModel(parent, spec);
            if (parentModel.isPresent()) {
                /*
                 * 汇总标记（「方案结论：X」）必须**先于**汇总模型的思考推出：
                 * 前端靠它另起一条汇总记录，汇总的推理才落进那一块，而不会续到最后一位子专家名下。
                 *
                 * <p>推出的时机是「这一步真的开始」（见 {@link AssistantRelay}）：模型一给思考 / 正文就成立。
                 * 整轮一个事件都没有（模型没配 / 调用即失败降级成 CONCAT）时，标记一个字都不推，
                 * 页面上不会多出一条内容其实是子专家拼接稿的「汇总」。
                 */
                String conclusionMark = spec != null
                        ? "方案结论：" + rootName(parent, spec)
                        : "终答汇总中…";
                AssistantRelay relay = progress == null ? null : new AssistantRelay(progress, conclusionMark);
                try {
                    RouterClock.assertBefore(deadlineNanos);
                    if (trace != null) {
                        // 汇总 LLM 挂在 ROUTE 下，与判路由 LLM 同级兄弟
                        trace.bindParent(routeSpan);
                    }
                    long remainingMs = Math.max(1000L, (deadlineNanos - System.nanoTime()) / 1_000_000L);
                    EffectiveLimits summarizeLimits = parentLimits.withTimeoutMs(
                            Math.min(parentLimits.timeoutMs(), remainingMs));
                    MeterScope scope = MeterScope.console(rootId(parent), parentModel.get(), sessionId, userId);
                    String prompt = summarizePrompt(rootName(parent, spec), userText);
                    String input = summarizeUser(userText, outcomes);
                    String summary;
                    if (relay == null) {
                        // 没有增量出口（如计划执行模式的收尾汇总）：保持整段返回
                        summary = react.summarize(scope, prompt, input, summarizeLimits);
                    } else {
                        ReActTrialExecutor.StreamedAnswer streamed =
                                react.summarizeStreamed(scope, prompt, input, summarizeLimits, relay);
                        summary = streamed.text();
                        // 已被 relay 推给页面：标记住，避免下面再整段补推
                        answerDelivered = streamed.delivered();
                    }
                    if (summary != null && !summary.isBlank()) {
                        TrialTurn turn = mergeTurns(outcomes, summary.trim());
                        if (progress != null) {
                            /*
                             * 兜底：流里没推过正文的路径（模型只给整段结果）也要先把汇总记录占好，
                             * 再把整段正文作为结论推出。重复调用无副作用。
                             */
                            if (relay != null) {
                                relay.begin();
                            } else {
                                progress.route(conclusionMark);
                            }
                            // 正文已经边收边推过，这里再推就是重影；没推过（流里没正文）才补
                            if (!answerDelivered) {
                                progress.assistant(turn.getAssistantText());
                                answerDelivered = true;
                            }
                        }
                        /*
                         * 只有「方案链路 + 汇总记录真的开始过」才落「方案结论：X」标记：
                         * 旧 Agent 路由没有方案块，落了也无处归属；降级拼接更不能冒充汇总。
                         * 推理随标记一起交出去，刷新后汇总思考框仍在。
                         */
                        String concluded = spec != null && relay != null && relay.began()
                                ? rootName(parent, spec) : null;
                        String summaryReasoning = relay == null ? null : relay.reasoning();
                        return new AggregateOutcome(turn, notices, aggregateLine, -1, concluded, summaryReasoning);
                    }
                    if (progress != null) {
                        progress.route("汇总无正文，已降级为拼接");
                    }
                } catch (TrialFailure ex) {
                    if (LimitHitReasons.TIMEOUT.equals(ex.getFinishReason())) {
                        throw ex;
                    }
                    if (progress != null) {
                        // 降级说明会进时间线：只给可读短句；完整堆栈已在汇总出站起源打过，这里只补一行摘要
                        log.warn("Router 汇总失败 sessionId={} type={} cause={}", sessionId,
                                ex.getClass().getSimpleName(), CauseDigest.of(ex));
                        progress.route("汇总暂时不可用，已改用分段拼接。");
                    }
                } catch (RuntimeException ex) {
                    // 汇总失败降级为拼接：用户面只要一句短话，控制台靠起源那份栈 + 这里一行摘要
                    log.warn("Router 汇总异常降级 sessionId={} type={} cause={}",
                            sessionId, ex.getClass().getSimpleName(), CauseDigest.of(ex));
                    if (progress != null) {
                        progress.route("汇总失败，已降级为拼接");
                    }
                } finally {
                    // 中途失败也可能已经推过一部分正文：失败路径同样记下，避免末尾再叠一整段
                    if (relay != null && relay.delivered()) {
                        answerDelivered = true;
                    }
                    if (trace != null) {
                        trace.bindParent(null);
                    }
                }
            } else if (progress != null) {
                progress.route("无父模型可汇总，已降级为拼接");
            }
        }
        TrialTurn turn = mergeTurns(outcomes, concat);
        // 纯拼接没有模型步。补一个挂在本层 ROUTE 下的节点，拓扑才认得出综答。
        // 真汇总 / 投票已经另开过 LLM，这里不再补，避免多出一个拼接节点。
        if (mode == RouterAnswerMode.CONCAT) {
            RouterObs.noteConcat(trace, routeSpan);
        }
        // 多子 / 投票 / 汇总已经按参与者交出过结论：再推拼接稿会把子正文复制一遍。
        // 只剩「单子失败、当时没有流式正文」才补一段失败说明。
        boolean participantsAlreadyShown = outcomes.size() > 1
                || mode == RouterAnswerMode.SUMMARIZE
                || mode == RouterAnswerMode.VOTE;
        boolean needPush = !participantsAlreadyShown
                && outcomes.size() == 1
                && outcomes.get(0).error() != null;
        // 汇总已经推过正文时不再补推：前半段是流式原文、后半段是拼接全文，拼起来会是一段错乱答复。
        if (progress != null && needPush && !answerDelivered) {
            progress.assistant(turn.getAssistantText());
        }
        return new AggregateOutcome(turn, notices, aggregateLine, -1);
    }

    /**
     * 判路由 / 汇总模型解析：方案优先，旧 Agent 试跑才回落 Agent 模型槽。
     *
     * <p>方案链路没有 Agent 根：{@code parent} 为 null，模型只认方案的 judge 槽；
     * 只有旧单兵 ROUTER 试跑才会带 parent 去读 agent_def。
     *
     * @param parent 旧 Agent 试跑的 ROUTER；方案链路为 null
     * @param spec   方案执行来源；可空
     * @return 模型实例 id；都不可用时为空
     */
    public Optional<Long> resolveRouterModel(AgentDef parent, MaRunSpec spec) {
        if (spec != null && spec.judgeModelInstanceId() != null) {
            return Optional.of(spec.judgeModelInstanceId());
        }
        if (parent == null || parent.getId() == null) {
            return Optional.empty();
        }
        return loader.findRouterModel(parent.getId());
    }

    /**
     * 本轮计划收口后的「模型综述」：平台汇总已经形成，再用方案主模型写一段短综述。
     *
     * <p>模型来源与主及时纠错同一套「方案主侧」解析（{@link #resolveRouterModel}），
     * 不新增用途槽、不改模板。输入只来自收口 JSON 的结构化字段；
     * 模型缺失、墙钟不足、超时、出站失败、空回复或不可解析一律返回空，
     * 由调用方降级为平台拼接，绝不因此把整轮收口改成失败。
     *
     * <p>本次调用自己的思考与正文一起返回：它只展示在这张收口卡上，不会回流给模型，
     * 也不是成员的思考。没有思考时 {@code thinking} 为空串。
     *
     * @param parent        编排根；方案链路为 null
     * @param spec          方案执行来源；可空
     * @param closingJson   平台收口 JSON（只读 lanes / text / artifacts）
     * @param userId        平台用户
     * @param sessionId     会话
     * @param deadlineNanos 父墙钟截止
     * @return 综述正文 + 本次调用的思考；任何不满足条件或失败时为空
     */
    public Optional<RoundSummary> summarizeRoundClosing(AgentDef parent, MaRunSpec spec, String closingJson,
                                                        long userId, long sessionId, long deadlineNanos) {
        if (closingJson == null || closingJson.isBlank()) {
            return Optional.empty();
        }
        Optional<Long> model = resolveRouterModel(parent, spec);
        if (model.isEmpty()) {
            // 没有方案主模型就不生成综述：不借子 Agent 的模型，也不阻断已经成功的收口
            log.info("模型综述跳过：方案未配置可用的判路由 / 汇总模型 maId={}",
                    spec == null ? null : spec.maId());
            return Optional.empty();
        }
        long remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L;
        if (remainingMs <= 1_000L) {
            // 父墙钟已经不够一次综述：直接省略，不在这里制造超时
            return Optional.empty();
        }
        String input = MaRoundSummaryTexts.summaryInput(closingJson);
        if (input.isBlank()) {
            // 收口 JSON 里没有可用的结构化字段（脏数据 / 旧格式）：宁可不综述，也不喂原始 JSON
            log.info("模型综述跳过：收口 JSON 没有可用结构化字段 maId={}",
                    spec == null ? null : spec.maId());
            return Optional.empty();
        }
        long timeout = Math.min(remainingMs, ROUND_SUMMARY_TIMEOUT_CAP_MS);
        // 综述只允许 1 次 LLM 调用、不挂工具：上限写死，避免被模型带进多轮
        EffectiveLimits limits = new EffectiveLimits(timeout, 1, 10_000L, 0, 0, timeout, 1, 1, 4_000);
        try {
            /*
             * 综述提示是平台手拼的固定契约，不走 SystemPromptAssembler：
             * 出站前必须补上当前生效 L1，否则 Guard 会以「系统提示词未带平台前缀」拒绝，
             * 模型一次都不会请求，最后只剩一张没有综述的平台汇总。
             */
            ReActTrialExecutor.StreamedAnswer reply = react.evaluateRoundSummary(
                    MeterScope.console(parent == null ? null : parent.getId(), model.get(), sessionId, userId),
                    react.systemPromptWithPrefix(MaRoundSummaryTexts.systemPrompt()),
                    input, limits);
            Optional<String> parsed = MaRoundSummaryTexts.parse(reply.text());
            // 正文解析不出来就不挂：此时思考也不能单独出现，降级时整张卡回到平台拼接
            return parsed.map(text -> new RoundSummary(text, thinkingOf(reply.thinking())));
        } catch (TrialFailure ex) {
            // 超时 / 出站失败不影响已成功的整轮：只降级为平台拼接
            log.info("模型综述失败，降级为平台拼接 reason={}", ex.getMessage());
            return Optional.empty();
        } catch (RuntimeException ex) {
            log.warn("模型综述异常，降级为平台拼接 type={}", ex.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    /**
     * 收口卡要展示的综述思考：先脱敏再按硬顶截断。
     *
     * <p>脱敏与成员思考同一口径（{@link TrialTexts#redact}），避免 Key / Token 随收口 JSON
     * 进直播或落库；截断保留完整字符，不切断 JSON 之外的展示文本。
     *
     * @param raw 模型思考原文；可空
     * @return 可展示的思考；没有时为空串
     */
    private static String thinkingOf(String raw) {
        String text = TrialTexts.redact(raw);
        if (text.isEmpty()) {
            return "";
        }
        if (text.length() <= ROUND_SUMMARY_THINKING_LIMIT) {
            return text;
        }
        return text.substring(0, ROUND_SUMMARY_THINKING_LIMIT) + "…";
    }

    /**
     * 编排根主键：方案试跑没有 Agent 根，返回 null；旧 Agent 试跑返回 Agent 主键。
     *
     * @param parent 旧 Agent 试跑的 ROUTER；可为 null
     * @return Agent 主键或 null
     */
    private static Long rootId(AgentDef parent) {
        return parent == null ? null : parent.getId();
    }

    /**
     * 编排根展示名：方案名优先（方案就是根），旧 Agent 路径用 Agent 名。
     *
     * @param parent 旧 Agent 试跑的 ROUTER；可为 null
     * @param spec   方案来源；可空
     * @return 展示名；都为空时 null
     */
    private static String rootName(AgentDef parent, MaRunSpec spec) {
        if (spec != null) {
            return RouterObs.maRootName(spec);
        }
        return parent == null ? null : parent.getName();
    }

    /**
     * 投票选优：成功子终答进票池，评选模型选 1 路原文。
     *
     * <p>与 COMPETE 的边界：COMPETE 是模板层的「同题竞争」，终态恒只出 winner；
     * 这里是<b>汇总策略</b>，票池可来自判路由的不同 sub_query，选不出就降级 CONCAT。
     *
     * @param parent        编排根
     * @param spec          方案来源；可空
     * @param userText      用户原问
     * @param pool          成功子结果，顺序即候选顺序
     * @param deadlineNanos 父墙钟截止
     * @param progress      可空
     * @param trace         可空
     * @param routeSpan     ROUTE 步骤 id；可空
     * @return 赢家（null 表示降级）+ 说明
     * @throws TrialFailure 墙钟超时（不降级）
     */
    private VotePick voteWinner(AgentDef parent, MaRunSpec spec, String userText, List<ChildOutcome> pool,
                                long userId, long sessionId, long deadlineNanos, EffectiveLimits parentLimits,
                                TrialProgress progress, ObsTraceScope trace, Long routeSpan) {
        if (pool.isEmpty()) {
            return VotePick.failed("投票：没有成功子终答，已按分段拼接");
        }
        // 只有一路成功：投票没有意义，直接出该子终答，省一次模型出站
        if (pool.size() == 1) {
            ChildOutcome only = pool.get(0);
            return new VotePick(only, false,
                    List.of("投票：仅一路成功（" + keyOf(only) + "），已跳过投票直接出终答"),
                    "投票：仅 1 个成功子，跳过投票（winner=" + keyOf(only) + "）");
        }
        Optional<Long> judgeModel = resolveRouterModel(parent, spec);
        if (judgeModel.isEmpty()) {
            return VotePick.failed("投票：未配置评选模型（maJudgeModelInstanceId / maJudgeModel），已降级为分段拼接");
        }
        try {
            RouterClock.assertBefore(deadlineNanos);
            long remainingMs = Math.max(1000L, (deadlineNanos - System.nanoTime()) / 1_000_000L);
            EffectiveLimits voteLimits = parentLimits.withTimeoutMs(Math.min(parentLimits.timeoutMs(), remainingMs));
            if (progress != null) {
                progress.route("终答投票中：比较 " + pool.size() + " 份子终答…");
            }
            if (trace != null) {
                // 投票 LLM 挂在 ROUTE 下，与判路由 / 汇总 LLM 同级兄弟
                trace.bindParent(routeSpan);
            }
            String reply = react.judge(
                    MeterScope.console(rootId(parent), judgeModel.get(), sessionId, userId),
                    votePrompt(rootName(parent, spec), userText, pool), voteUserText(userText, pool), voteLimits);
            // 解析契约与 COMPETE 共用同一份 Parser：两处都是 {"winner","reason"}，禁止各写一套格式
            Optional<CompeteVerdictParser.Verdict> verdict = CompeteVerdictParser.parse(reply,
                    pool.stream().map(ChildOutcome::keyOf).toList());
            if (verdict.isEmpty()) {
                return VotePick.failed("投票：评选模型未给出合法赢家，已降级为分段拼接");
            }
            String winnerKey = verdict.get().winnerKey();
            ChildOutcome winner = pool.stream()
                    .filter(item -> winnerKey.equalsIgnoreCase(keyOf(item)))
                    .findFirst()
                    .orElse(null);
            if (winner == null) {
                return VotePick.failed("投票：评选模型未给出合法赢家，已降级为分段拼接");
            }
            String reason = verdict.get().reason().isBlank() ? "评选模型未给出理由" : verdict.get().reason();
            return new VotePick(winner, false,
                    List.of("投票：winner=" + keyOf(winner) + "（" + reason + "）"),
                    "投票：winner=" + keyOf(winner) + "，理由：" + reason);
        } catch (TrialFailure ex) {
            // 墙钟超时是统一硬拦，不降级：父预算已被吃掉，后续推送不可信
            if (LimitHitReasons.TIMEOUT.equals(ex.getFinishReason())) {
                throw ex;
            }
            log.warn("投票评选失败 sessionId={} type={} cause={}", sessionId,
                    ex.getClass().getSimpleName(), CauseDigest.of(ex));
            return VotePick.failed("投票：评选模型暂时不可用，已降级为分段拼接");
        } catch (RuntimeException ex) {
            log.warn("投票评选异常 sessionId={} type={} cause={}",
                    sessionId, ex.getClass().getSimpleName(), CauseDigest.of(ex));
            return VotePick.failed("投票：评选模型调用异常，已降级为分段拼接");
        } finally {
            if (trace != null) {
                trace.bindParent(null);
            }
        }
    }

    /**
     * 把投票结论补写到 ROUTE 的 attrs：泳道据此显示「投票（VOTE · winner）」。
     *
     * <p>ROUTE 在扇出阶段就已收尾，这里只追加字段，不改任何终态 / 正文列。
     *
     * @param trace     可空
     * @param routeSpan ROUTE 步骤 id；可空
     * @param pick      投票结论
     * @param ok        成功子数（票池大小）
     * @param failed    失败子数
     */
    private void amendVoteAttrs(ObsTraceScope trace, Long routeSpan, VotePick pick, int ok, int failed) {
        if (trace == null || routeSpan == null) {
            return;
        }
        String winner = pick.winner() == null ? "" : keyOf(pick.winner());
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("ma.vote.winner", winner);
        fields.put("ma.vote.degraded", pick.degraded() ? "true" : "false");
        fields.put("ma.vote.ok", String.valueOf(ok));
        fields.put("ma.vote.fail", String.valueOf(failed));
        trace.amendAttrs(routeSpan, fields);
    }

    /**
     * 投票的评委提示词：只要求输出 JSON，不辩论、不改写候选正文。
     *
     * @param rootName 编排根名（方案名 / 旧 Agent 名）；可空
     * @param userText 用户原问
     * @param pool     成功子结果
     * @return 系统提示
     */
    private String votePrompt(String rootName, String userText, List<ChildOutcome> pool) {
        StringBuilder prompt = new StringBuilder();
        // 平台前缀沿用 ROUTER 用途模板，避免与判路由 / 汇总两套前缀并存；
        // 装配器异常 / 未装配时返回 null，不能把投票提示词整段弄崩
        String assembled = prompts.buildRoot(rootName, userText);
        if (assembled != null && !assembled.isBlank()) {
            prompt.append(assembled).append("\n\n");
        }
        prompt.append("你是终答投票的评审。下面有 ").append(pool.size())
                .append(" 位专家针对用户问题给出的最终答复（可能分别回答了不同子问题）。\n")
                .append("请选出最能完整、准确回应用户问题的一份；只评价，不改写。\n")
                .append("只输出 JSON 对象：{\"winner\":\"<route_key>\",\"reason\":\"不超过 30 字的中文理由\"}。\n")
                .append("不要解释、不要 markdown、不要提及专家姓名。\n")
                .append("候选：\n");
        for (ChildOutcome outcome : pool) {
            prompt.append("- ").append(keyOf(outcome));
            // 意图说明单一真源：读 Agent 简介，不再读 ma_candidate.intent_desc
            String brief = RouterTexts.descriptionOf(outcome.intent().candidate().agent());
            if (brief != null) {
                prompt.append('：').append(brief);
            }
            prompt.append('\n');
        }
        return prompt.toString();
    }

    /**
     * 投票的用户侧正文：用户原问 + 各成功子终答（单条硬顶，防一次投票吃掉全部预算）。
     *
     * @param userText 用户原问
     * @param pool     成功子结果
     * @return 用户消息正文
     */
    private String voteUserText(String userText, List<ChildOutcome> pool) {
        StringBuilder text = new StringBuilder();
        text.append("用户原问：\n").append(userText == null ? "" : userText.trim()).append("\n\n");
        text.append("各子终答：\n");
        for (ChildOutcome outcome : pool) {
            text.append("### [").append(keyOf(outcome)).append("] ").append(RouterTexts.sectionTitle(outcome)).append('\n');
            text.append(TrialTexts.clip(outcome.turn().getAssistantText(), VOTE_ANSWER_LIMIT)).append("\n\n");
        }
        return text.toString();
    }

    /**
     * CONCAT：按 outcomes 顺序拼接；跳过与失败写成明确占位，不伪装成正常答复。
     *
     * @param outcomes 子结果
     * @return 拼接正文
     */
    private String concatAnswers(List<ChildOutcome> outcomes) {
        StringBuilder text = new StringBuilder();
        for (ChildOutcome outcome : outcomes) {
            if (text.length() > 0) {
                text.append("\n\n");
            }
            // 章节名与参与者卡名同一套（子 Agent 展示名）。意图文案只留在投票 / 汇总提示词里。
            text.append("### ").append(RouterTexts.concatHeading(outcome)).append('\n');
            if (outcome.skipped()) {
                // 跳过不是失败：明确写「已跳过」，避免用户以为子 Agent 跑挂了
                text.append("（已跳过）").append(outcome.error());
            } else if (outcome.error() != null) {
                text.append("（执行失败）").append(outcome.error());
            } else if (outcome.turn() != null && outcome.turn().getAssistantText() != null
                    && !outcome.turn().getAssistantText().isBlank()) {
                text.append(outcome.turn().getAssistantText().trim());
            } else {
                text.append("（无实质回答）");
            }
        }
        return text.toString();
    }

    /**
     * 合并子结果为一份终答载体：正文用调用方给的文本，token 取和，工具产物取最大，traces 拼接。
     *
     * <p>公开给模板执行器：COMPETE 与评审环的终答也要按同一口径汇总 token / traces，
     * 不能各写一套（否则同一轮的不同模板在计量上会不一致）。
     *
     * @param outcomes      子结果
     * @param assistantText 终答正文
     * @return 合并结果
     */
    public TrialTurn mergeTurns(List<ChildOutcome> outcomes, String assistantText) {
        TrialTurn merged = new TrialTurn();
        merged.setAssistantText(assistantText == null ? "" : assistantText);
        int prompt = 0;
        int completion = 0;
        int toolMax = 0;
        List<TrialTrace> traces = new ArrayList<>();
        for (ChildOutcome outcome : outcomes) {
            if (outcome.turn() == null) {
                continue;
            }
            if (outcome.turn().getPromptTokens() != null) {
                prompt += outcome.turn().getPromptTokens();
            }
            if (outcome.turn().getCompletionTokens() != null) {
                completion += outcome.turn().getCompletionTokens();
            }
            toolMax = Math.max(toolMax, outcome.turn().getToolResultMaxChars());
            merged.mergeFiles(outcome.turn().getFiles());
            if (outcome.turn().getTraces() != null) {
                traces.addAll(outcome.turn().getTraces());
            }
        }
        merged.setPromptTokens(prompt);
        merged.setCompletionTokens(completion);
        merged.setToolResultMaxChars(toolMax);
        merged.setTraces(traces);
        return merged;
    }

    /**
     * 汇总的系统提示：沿用 ROUTER 用途前缀，再追加「综合成一篇中文答复」的硬要求。
     *
     * @param rootName 编排根名（方案名 / 旧 Agent 名）；可空
     * @param userText 用户原问（模板里的 {{user_query}} 需要值）
     * @return 系统提示
     */
    private String summarizePrompt(String rootName, String userText) {
        StringBuilder prompt = new StringBuilder();
        // ROUTER 用途模板里的 {{user_query}} 需要本轮原问；否则父汇总阶段读不到用户问了什么
        // 平台前缀沿用 ROUTER 用途模板，避免与判路由 / 汇总两套前缀并存；
        // 装配器异常 / 未装配时返回 null，不能把汇总提示词整段弄崩
        String assembled = prompts.buildRoot(rootName, userText);
        if (assembled != null && !assembled.isBlank()) {
            prompt.append(assembled).append("\n\n");
        }
        prompt.append("你是路由父助手。下方给出用户原问与各子 Agent 的回答（已打码敏感信息）。\n");
        prompt.append("请综合成一篇连贯、完整的中文答复，不要罗列「子 Agent」字样，不要编造子回答中没有的事实。\n");
        return prompt.toString();
    }

    /**
     * 汇总的用户侧正文：用户原问 + 各子回答（跳过 / 失败写占位）。
     *
     * @param userText 用户原问
     * @param outcomes 子结果
     * @return 用户消息正文
     */
    private String summarizeUser(String userText, List<ChildOutcome> outcomes) {
        StringBuilder text = new StringBuilder();
        text.append("用户原问：\n").append(userText == null ? "" : userText.trim()).append("\n\n");
        text.append("各子回答：\n");
        for (ChildOutcome outcome : outcomes) {
            text.append("- ").append(RouterTexts.sectionTitle(outcome)).append("：");
            if (outcome.skipped()) {
                text.append("（已跳过）").append(outcome.error());
            } else if (outcome.error() != null) {
                text.append("（失败）").append(outcome.error());
            } else if (outcome.turn() != null) {
                text.append(outcome.turn().getAssistantText() == null ? "" : outcome.turn().getAssistantText().trim());
            }
            text.append('\n');
        }
        return text.toString();
    }

    /**
     * 在 outcomes 里按对象身份定位赢家下标。
     *
     * <p>用 {@code ==} 而不是 equals：需要的是「同一份子结果」，不是内容恰好相同的另一份。
     *
     * @param outcomes 子结果列表
     * @param target   赢家
     * @return 下标；找不到为 -1
     */
    private static int indexOfOutcome(List<ChildOutcome> outcomes, ChildOutcome target) {
        for (int i = 0; i < outcomes.size(); i++) {
            if (outcomes.get(i) == target) {
                return i;
            }
        }
        return -1;
    }

    /**
     * 汇总过程的中转站。所属域：runtime（应用层）。
     *
     * <p>职责三件：
     * <ol>
     *   <li>把汇总模型的增量原样转发给页面；</li>
     *   <li>记下「正文是否已经推过」——成功时调用方不能再整段补推（会重影），
     *       但推正文之前就失败降级时，末尾仍要补推拼接正文，否则页面空白；</li>
     *   <li>按「先思考、后结论」的次序放行：汇总标记先推（前端据此另起一条），
     *       随后的推理落在这一条上；标记的推出时机是**这一步真的开始**——
     *       模型一给出思考或正文就成立，一个事件都没有（未配模型 / 调用即失败）则一条都不推。</li>
     * </ol>
     *
     * <p>只转发判路由 / 汇总用得上的五类回调。汇总调用不挂工具、不产计划 / 产物 / 子计划，
     * 其余默认空实现直接继承 {@link TrialProgress}，不必逐个补齐。
    */
    private static final class AssistantRelay implements TrialProgress {

        /** 真正的页面出口 */
        private final TrialProgress delegate;

        /** 汇总记录的标记行（「方案结论：X」）；在这一步真正开始时推出 */
        private final String conclusionMark;

        /** 是否已经推过非空正文；用 volatile 是因为增量来自模型响应线程 */
        private volatile boolean delivered;

        /** 汇总标记是否已经推出（幂等闸） */
        private volatile boolean began;

        /** 汇总模型自己的推理抄本：随「方案结论：X」一起落库，刷新后思考框仍在 */
        private final StringBuilder reasoning = new StringBuilder();

        /**
         * @param delegate       页面出口；非空
         * @param conclusionMark 汇总记录的标记行；非空
         */
        private AssistantRelay(TrialProgress delegate, String conclusionMark) {
            this.delegate = delegate;
            this.conclusionMark = conclusionMark;
        }

        /**
         * @return true 表示正文已经推给页面，调用方不得再整段补推
         */
        boolean delivered() {
            return delivered;
        }

        /**
         * @return 汇总记录是否真的开始过（标记已推）。没开始就不该落「方案结论」标记，
         *         否则刷新后平白多出一条内容其实是拼接稿的汇总
         */
        boolean began() {
            return began;
        }

        /**
         * @return 汇总模型的推理原文；没有推理时为空串
         */
        String reasoning() {
            return reasoning.toString();
        }

        /**
         * 开始这一条汇总记录：先推标记（前端据此另起一条），再放行随后的过程增量。
         *
         * <p>幂等：多次调用只生效一次。触发点是「这一步真的开始」：模型的第一个
         * 思考增量，或第一段正文；两者都没有（未配模型 / 调用即失败降级）时不会触发。
         */
        void begin() {
            if (began) {
                return;
            }
            synchronized (this) {
                if (began) {
                    return;
                }
                delegate.route(conclusionMark);
                began = true;
            }
        }

        /** {@inheritDoc} */
        @Override
        public void phase(String phase) {
            delegate.phase(phase);
        }

        /** {@inheritDoc} */
        @Override
        public void route(String summary) {
            delegate.route(summary);
        }

        /**
         * 汇总模型的思考：这一步真的开始的第一手证据。
         *
         * <p>先成立记录、再把增量钉在这条记录上（{@code reasoningPinned}）：
         * 不钉的话增量会被算到最后一位子专家名下——那就是「最后那位被放大成整轮结论」。
         * 只有整段推理、没有细粒度增量时，这段同样作为一段真实思考推出。
         */
        @Override
        public void reasoning(String delta) {
            if (delta == null || delta.isEmpty()) {
                return;
            }
            // 抄一份再下发：落库用的是同一段真实推理，不额外调用、不改写
            reasoning.append(delta);
            begin();
            delegate.reasoningPinned(delta);
        }

        /** {@inheritDoc} */
        @Override
        public void toolStart(String name) {
            delegate.toolStart(name);
        }

        /** {@inheritDoc} */
        @Override
        public void tool(String name, String arguments, String result, boolean success) {
            delegate.tool(name, arguments, result, success);
        }

        /**
         * 正文增量：先确保汇总记录成立（思考先行时早已成立），再转发正文。
         *
         * <p>正文到达即标记「已投递」，调用方不再整段补推；降级路径没有正文，
         * 也不会因此凭空多出一条汇总记录。
         */
        @Override
        public void assistant(String delta) {
            if (delta == null || delta.isEmpty()) {
                return;
            }
            delivered = true;
            begin();
            delegate.assistant(delta);
        }

        /**
         * 正文撤回：原样转发给下游。
         *
         * <p>这里不建立汇总记录、也不回滚「已投递」：撤回后终答若由流式补上会再次走
         * {@link #assistant(String)}；若终答整段走收尾（模型没走流式），
         * {@code ReActTrialExecutor} 会在 finish 里自行补推，不需要本层改判。
         */
        @Override
        public void assistantRetracted(String text) {
            delegate.assistantRetracted(text);
        }
    }
}
