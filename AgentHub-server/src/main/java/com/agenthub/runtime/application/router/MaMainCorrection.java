package com.agenthub.runtime.application.router;

import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.runtime.domain.model.AgentChoice;
import com.agenthub.runtime.domain.model.EffectiveLimits;
import com.agenthub.runtime.domain.model.MaMainNote;
import com.agenthub.runtime.domain.model.MaMainVerdict;
import com.agenthub.runtime.domain.model.MaRunSpec;
import com.agenthub.runtime.domain.model.MeterScope;
import com.agenthub.runtime.domain.model.ParticipantView;
import com.agenthub.runtime.domain.service.modelreply.MaMainCorrectionParser;
import com.agenthub.runtime.domain.service.TrialFailure;
import com.agenthub.runtime.domain.service.TrialProgress;
import com.agenthub.runtime.infra.agentscope.ReActTrialExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Optional;

/**
 * 主及时纠错：一次判断，以及用这份短交接身份写出直播帧。所属域：runtime 的 application（MA 专用）。
 *
 * <p>判断只在「非闸门成员交卷、即将交给下一位」时由 {@link ChildRunner} 调用；开关关闭时
 * {@link #create} 直接返回 null，不产生任何模型调用，交接与改前逐字一致。
 *
 * <p>短交接帧也由本类写出。直播和回放必须用 {@link #noteParticipant} 这一份身份，
 * 帧顺序（身份、短句、思考、终态，有选项时再追加选项）留在这里。
 * {@link NestedAttribution} 只夹住归属，不决定帧内容。
 *
 * <p>模型：复用方案自己的判路由 / 汇总模型（{@link AnswerAggregator#resolveRouterModel}），
 * 不新增用途槽、不改模板、不把方案主变成 REACT。单轮、不挂工具，正文是机器 JSON，
 * 平台用 {@link MaMainCorrectionParser} 直接读；思考由本类收进 {@link MaMainVerdict#thinking()}，
 * 由调用方挂到那条短交接下面。
 *
 * <p>降级：模型缺失 / 超时 / 输出不可解析一律按「没有严重偏离」继续按原计划交下一位
 * （有检查角色时仍由它验收；没有检查角色也不补造一次检查）。
 * 判定失败不能打断主链，也不能伪装成打回。
 * <p>同一成员连续交回的上限只保留 {@link #MASTER_CORRECTION_CAP} 这一份，串行队列和计划成员访次都读它。
 *
 * <p>提示词：平台这份短契约必须经 {@code ReActTrialExecutor#systemPromptWithPrefix}
 * 补上当前生效 L1 后再出站；少了这一步会被前缀校验在发请求前拒绝，
 * 看起来像「判过了」，实际模型一次都没调用。
 */
public final class MaMainCorrection {

    private static final Logger log = LoggerFactory.getLogger(MaMainCorrection.class);

    /** 单次判定最多占用的墙钟上限：判定只是交接前的一次轻量检查，不能拖住整轮。 */
    private static final long JUDGE_TIMEOUT_CAP_MS = 30_000L;

    /**
     * 「主及时纠错」对同一成员的连续交回上限：到顶仍严重偏离就停等问用户，不自动换人。
     *
     * <p>与闸门回修的 {@code MaPlanGate.maxRounds()} 分开：主纠错次数不占检查的打回名额。
     */
    static final int MASTER_CORRECTION_CAP = 2;

    private final ReActTrialExecutor react;
    private final long modelInstanceId;
    private final Long rootId;
    private final long userId;
    private final long sessionId;
    private final long deadlineNanos;

    private MaMainCorrection(ReActTrialExecutor react, long modelInstanceId, Long rootId,
                             long userId, long sessionId, long deadlineNanos) {
        this.react = react;
        this.modelInstanceId = modelInstanceId;
        this.rootId = rootId;
        this.userId = userId;
        this.sessionId = sessionId;
        this.deadlineNanos = deadlineNanos;
    }

    /**
     * 按开关与方案模型装配一次判定器。
     *
     * <p>返回 null 表示本轮完全不做主及时纠错：开关关闭、旧方案未配置、没有方案来源、
     * 或方案没有可用的判路由 / 汇总模型。调用方据此走原来的机械短交接，零额外模型调用。
     *
     * @param answers      模型解析（方案判路由模型优先）
     * @param react        单轮模型调用
     * @param parent       编排根；可空
     * @param spec         方案执行来源；可空
     * @param userId       平台用户
     * @param sessionId    会话
     * @param deadlineNanos 父墙钟截止
     * @return 判定器；不满足条件时 null
     */
    public static MaMainCorrection create(AnswerAggregator answers, ReActTrialExecutor react,
                                          AgentDef parent, MaRunSpec spec, long userId, long sessionId,
                                          long deadlineNanos) {
        if (answers == null || react == null || spec == null) {
            return null;
        }
        Optional<Long> model = answers.resolveRouterModel(parent, spec);
        if (model.isEmpty()) {
            // 没有方案主模型就不判断：不能借子 Agent 的模型替代，也不能因此阻断交接
            log.info("主及时纠错跳过：方案未配置可用的判路由 / 汇总模型 maId={}", spec.maId());
            return null;
        }
        Long rootId = parent == null ? null : parent.getId();
        return new MaMainCorrection(react, model.get(), rootId, userId, sessionId, deadlineNanos);
    }

    /**
     * 判断一次是否严重偏离。
     *
     * <p>输入只含任务、成员展示名与交卷正文（有长度上限）；模型只回结构化 JSON。
     * 任何失败都降级为「没有严重偏离」，思考能收多少收多少。
     *
     * @param task        本轮任务
     * @param label       刚交卷成员展示名
     * @param deliverable 该成员刚交出的正文
     * @return 结构化结论；不可能是 null
     */
    public MaMainVerdict judge(String task, String label, String deliverable) {
        long remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L;
        if (remainingMs <= 1_000L) {
            // 父墙钟已经不够一次判定：直接对齐，把时间留给检查角色，不在这里制造超时
            return MaMainVerdict.aligned(null);
        }
        long timeout = Math.min(remainingMs, JUDGE_TIMEOUT_CAP_MS);
        // 判定只允许 1 次 LLM 调用、不挂工具：上限写死，避免被模型带进多轮
        EffectiveLimits limits = new EffectiveLimits(timeout, 1, 10_000L, 0, 0, timeout, 1, 1, 4_000);
        StringBuilder thinking = new StringBuilder();
        String reply;
        try {
            /*
             * 判定提示是平台手拼的固定契约，不走 SystemPromptAssembler：
             * 出站前必须补上当前生效 L1，否则 Guard 会以「系统提示词未带平台前缀」拒绝，
             * 模型一次都不会请求，最终只剩一句被降级的「无严重偏离」。
             */
            reply = react.evaluate(
                    MeterScope.console(rootId, modelInstanceId, sessionId, userId),
                    react.systemPromptWithPrefix(MaMainCorrectionTexts.systemPrompt()),
                    MaMainCorrectionTexts.judgeInput(task, label, deliverable),
                    limits, capture(thinking));
        } catch (TrialFailure ex) {
            // 超时 / 出站失败都不算偏离：交接继续按原计划走；有检查角色时它仍会上场
            log.info("主及时纠错判定失败，按无严重偏离继续 label={} reason={}", label, ex.getMessage());
            return MaMainVerdict.aligned(thinking.toString());
        } catch (RuntimeException ex) {
            log.warn("主及时纠错判定异常，按无严重偏离继续 label={} type={}", label,
                    ex.getClass().getSimpleName());
            return MaMainVerdict.aligned(thinking.toString());
        }
        return MaMainCorrectionParser.parse(reply, thinking.toString())
                .orElseGet(() -> MaMainVerdict.aligned(thinking.toString()));
    }

    /**
     * 只收思考的出口：判定正文是机器 JSON，不能流进对话；路由 / 工具也不该产生。
     */
    private static TrialProgress capture(StringBuilder thinking) {
        return new TrialProgress() {
            @Override
            public void phase(String phase) {
            }

            @Override
            public void route(String summary) {
            }

            @Override
            public void reasoning(String delta) {
                if (delta != null && !delta.isEmpty()) {
                    thinking.append(delta);
                }
            }

            @Override
            public void tool(String name, String arguments, String result, boolean success) {
            }

            @Override
            public void assistant(String delta) {
            }
        };
    }

    /**
     * 合成「只承载思考」的方案主短交接身份；直播与回放必须用同一份 id / 名称。
     *
     * <p>kind 单列成 {@link com.agenthub.runtime.domain.model.ParticipantView#KIND_SCHEME_MAIN}：
     * 前端据此把这条渲染成交接消息，不把它当方案卡或成员卡。
     *
     * @param note 短交接记录
     * @return 短交接身份
     */
    public static ParticipantView noteParticipant(MaMainNote note) {
        return ParticipantView.schemeMain(note.participantId(), note.participantName(), 0);
    }

    /**
     * 直播侧落一条方案主短交接：身份 + 短句 + 判定思考。
     *
     * <p>顺序与回放一致（身份 → 短句 → 思考）：前端才能把这思考挂在这条短句下面。
     * 每条交接用独立参与者 id，前一条的思考不会被后一条接走。
     *
     * @param progress 增量出口；可空
     * @param note     短交接记录；可空
     */
    public static void emitMainNote(TrialProgress progress, MaMainNote note) {
        if (progress == null || note == null || note.line().isBlank()) {
            return;
        }
        ParticipantView who = noteParticipant(note);
        /*
         * 留一条可检索的短句出站记录：手测「开关开着却只看到机械交接」时，
         * 先看这条日志能不能证明判定短句真的发给了直播出口，再决定查前端投影还是查判定。
         * 只写身份、短句与思考长度，不写思考正文。
         */
        log.info("主及时纠错短句出站 participant={} kind={} line={} reasonChars={} reasoningChars={}",
                who.id(), who.kind(), note.line(),
                note.reason() == null ? 0 : note.reason().length(),
                note.reasoning() == null ? 0 : note.reasoning().length());
        /*
         * 这一单元自带身份，不许被外层参与者包装器改挂。
         *
         * <p>短句常常是从外层方案的包装器里发出来的：包装器会在每次转发前先声明「这段是方案的」，
         * 短句帧因此被改挂回方案，随后紧跟的确认卡也继承方案身份。投影按「成员访次 / 短句身份」
         * 认人，两边都对不上就会把卡丢掉——现象正是「直播里名单出来了，名单下面没有确认卡，
         * 刷新回放却有」。这里把「身份 → 短句 → 判定思考 → 终态」整段夹住，
         * 期间任何包装器只转发、不改挂，直播与落库读到的都是这条短句自己的身份。
         */
        NestedAttribution.pin(() -> {
            progress.beginParticipant(who);
            progress.attributeParticipant(who.id());
            // 严重偏离时把判定依据接在短句后面同一路下发：前端按同一段正文渲染在短句下方
            progress.route(note.displayLine());
            if (note.reasoning() != null) {
                // 判定思考是整段收完的，不该按流式跟滚铺开；与汇总结论的思考同一出口
                progress.reasoningPinned(note.reasoning());
            }
            progress.endParticipant(who, "done", null);
        });
    }

    /**
     * 直播侧落一条方案主短交接，并在同一身份下挂它的停等选项。
     *
     * <p>为什么选项要跟短句一起发：动态补人的确认卡问的是「要不要补这位」，
     * 它不是任何成员访次，只能挂在「准备补谁 + 这一版名单」那条短句下面。
     * 两张帧必须在同一个身份单元里写出：短句发完就解开会话身份的话，
     * 紧接着的选项会被外层包装器改挂回方案，投影认不出这条短句，卡就被丢掉
     * （直播没有、刷新却有）。这里把选项并进同一段夹持，直播与刷新回放读同一份位置。
     *
     * @param progress 增量出口；可空
     * @param note     短交接记录；可空
     * @param choice   紧跟短句的停等选项；空表示只发短句
     */
    public static void emitMainNote(TrialProgress progress, MaMainNote note, AgentChoice choice) {
        if (choice == null) {
            emitMainNote(progress, note);
            return;
        }
        if (progress == null || note == null || note.line().isBlank()) {
            return;
        }
        ParticipantView who = noteParticipant(note);
        log.info("主及时纠错短句出站 participant={} kind={} line={} reasonChars={} reasoningChars={} choice=1",
                who.id(), who.kind(), note.line(),
                note.reason() == null ? 0 : note.reason().length(),
                note.reasoning() == null ? 0 : note.reasoning().length());
        // 与两参版本同一段夹持：身份 → 短句 → 思考 → 终态 → 选项，全程只转发不改挂
        NestedAttribution.pin(() -> {
            progress.beginParticipant(who);
            progress.attributeParticipant(who.id());
            progress.route(note.displayLine());
            if (note.reasoning() != null) {
                progress.reasoningPinned(note.reasoning());
            }
            progress.endParticipant(who, "done", null);
            /*
             * 选项排在终态之后：投影按帧顺序读时，「短句 → 名单 → 卡」与刷新回放完全一致，
             * 不会因为卡先到、短句后到而在直播里短暂画到别处。
             */
            progress.choice(choice);
        });
    }
}
