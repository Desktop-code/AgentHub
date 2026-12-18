package com.agenthub.runtime.application.router;

import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.runtime.domain.model.MaMainNote;
import com.agenthub.runtime.domain.model.ParticipantView;
import com.agenthub.runtime.domain.model.TrialTurn;
import com.agenthub.runtime.domain.model.WorkflowRunView;

import java.util.ArrayList;
import java.util.List;

/**
 * 一个子 Agent 的执行结果。所属域：runtime。
 *
 * <p>三态：成功（有 turn）、失败（error 非空）、跳过（skipped=true，error 里是中文跳过说明）。
 * 「跳过不是失败」这条纪律由 {@link #hasAnswer()} 与各模板的终答汇总口径共同保证。
 * <p>按成员键找最后一份结果、结论文本是否为空、产物文件名，也只在这里算一次。
 *
 * @param intent  该子对应的执行意图
 * @param notices 子装配说明（源不可用 / 技能截断等）
 * @param turn    子终答与 token；失败 / 跳过时可空
 * @param error   失败或跳过说明；成功为 null
 * @param skipped true＝因超出并行上限未执行；false＝真跑过
 * @param children 目标方案内部的下一层跳（只有 MA 目标可能非空）；其余为空表
 * @param reasoning 该子自己的判定推理（只有方案分流会有）；落库后方案块的思考框仍在
 * @param workflow 工作流目标的执行卡片终态（只有 WORKFLOW 目标会非空）；落库后刷新仍能看卡片
 * @param conclusionName 目标方案自己的汇总结论名（只有 MA 目标、且真汇总开始过才非空）
 * @param conclusionReasoning 目标方案汇总模型的推理；随「方案结论：X」一起落库
 * @param participant 该子开跑时算定的参与者身份（直播 begin 用的同一份）；跳过 / 未识别时为空
 * @param mainNote   主及时纠错在本步之后署的短交接 + 判定思考；没有判定时为空
 */
public record ChildOutcome(RoutedIntent intent, List<String> notices, TrialTurn turn, String error,
                           boolean skipped, List<NestedRoute> children, String reasoning,
                           WorkflowRunView workflow, String conclusionName, String conclusionReasoning,
                           ParticipantView participant, MaMainNote mainNote) {

    /**
     * 兼容构造：普通子 Agent / 工作流目标没有下一层可展开。
     *
     * @param intent  执行意图
     * @param notices 装配说明；可空
     * @param turn    子终答
     * @param error   失败或跳过说明；成功为 null
     * @param skipped true＝未执行
     */
    public ChildOutcome(RoutedIntent intent, List<String> notices, TrialTurn turn, String error,
                        boolean skipped) {
        this(intent, notices, turn, error, skipped, List.of(), null, null, null, null, null, null);
    }

    /**
     * 兼容构造：有下一层跳、没有自己的判定推理（工作流 / 旧路径）。
     *
     * @param intent   执行意图
     * @param notices  装配说明
     * @param turn     子终答
     * @param error    失败说明
     * @param skipped  true＝未执行
     * @param children 下一层跳
     */
    public ChildOutcome(RoutedIntent intent, List<String> notices, TrialTurn turn, String error,
                        boolean skipped, List<NestedRoute> children) {
        this(intent, notices, turn, error, skipped, children, null, null, null, null, null, null);
    }

    /**
     * 兼容构造：有下一层跳与判定推理、没有汇总结论（目标方案汇总没跑 / 降级拼接）。
     *
     * @param intent    执行意图
     * @param notices   装配说明
     * @param turn      子终答
     * @param error     失败说明
     * @param skipped   true＝未执行
     * @param children  下一层跳
     * @param reasoning 该子自己的判定推理
     * @param workflow  工作流卡片终态
     */
    public ChildOutcome(RoutedIntent intent, List<String> notices, TrialTurn turn, String error,
                        boolean skipped, List<NestedRoute> children, String reasoning,
                        WorkflowRunView workflow) {
        this(intent, notices, turn, error, skipped, children, reasoning, workflow, null, null, null, null);
    }

    /** 下一层跳防御性归一：null → 空表，调用方不必逐处判空。 */
    public ChildOutcome {
        children = children == null ? List.of() : List.copyOf(children);
        reasoning = reasoning == null || reasoning.isBlank() ? null : reasoning;
        conclusionName = conclusionName == null || conclusionName.isBlank() ? null : conclusionName;
        conclusionReasoning =
                conclusionReasoning == null || conclusionReasoning.isBlank() ? null : conclusionReasoning;
    }

    /**
     * 成功结果：notices 做防御性拷贝，避免调用方后续修改子列表时污染汇总。
     *
     * @param intent  执行意图
     * @param notices 装配说明；可空
     * @param turn    子终答
     * @return 成功结果
     */
    public static ChildOutcome ok(RoutedIntent intent, List<String> notices, TrialTurn turn) {
        return new ChildOutcome(intent, notices == null ? List.of() : new ArrayList<>(notices), turn, null, false);
    }

    /**
     * 成功结果（目标方案）：额外带上方案内部每一跳、方案自己的判定推理与真汇总结论，
     * 供时间线逐块展示且刷新后汇总那条不丢。
     *
     * @param intent              执行意图
     * @param notices             装配说明；可空
     * @param turn                目标方案终答
     * @param children            方案内部每一跳；可空
     * @param reasoning           方案自己的分流判定推理；可空
     * @param conclusionName      方案自己的汇总结论名；没有真汇总时为 null
     * @param conclusionReasoning 汇总模型的推理；可空
     * @return 成功结果
     */
    public static ChildOutcome okScheme(RoutedIntent intent, List<String> notices, TrialTurn turn,
                                        List<NestedRoute> children, String reasoning,
                                        String conclusionName, String conclusionReasoning) {
        return new ChildOutcome(intent, notices == null ? List.of() : new ArrayList<>(notices), turn, null,
                false, children, reasoning, null, conclusionName, conclusionReasoning, null, null);
    }

    /**
     * 成功结果（目标方案）：额外带上方案内部每一跳与方案自己的判定推理，供时间线逐块展示。
     *
     * @param intent    执行意图
     * @param notices   装配说明；可空
     * @param turn      目标方案终答
     * @param children  方案内部每一跳；可空
     * @param reasoning 方案自己的分流判定推理；可空
     * @return 成功结果
     */
    public static ChildOutcome ok(RoutedIntent intent, List<String> notices, TrialTurn turn,
                                  List<NestedRoute> children, String reasoning) {
        return new ChildOutcome(intent, notices == null ? List.of() : new ArrayList<>(notices), turn, null,
                false, children, reasoning, null, null, null, null, null);
    }

    /**
     * 成功结果（工作流目标）：额外带上执行卡片的终态视图，刷新后卡片仍能重建。
     *
     * @param intent   执行意图
     * @param notices  装配说明；可空
     * @param turn     工作流投影正文
     * @param workflow 卡片终态；可空（空则前端只出正文，不出卡片）
     * @return 成功结果
     */
    public static ChildOutcome okWorkflow(RoutedIntent intent, List<String> notices, TrialTurn turn,
                                          WorkflowRunView workflow) {
        return new ChildOutcome(intent, notices == null ? List.of() : new ArrayList<>(notices), turn, null,
                false, List.of(), null, workflow, null, null, null, null);
    }

    /**
     * 成功结果（目标方案）：额外带上方案内部每一跳，供时间线逐块展示。
     *
     * @param intent   执行意图
     * @param notices  装配说明；可空
     * @param turn     目标方案终答
     * @param children 方案内部每一跳；可空
     * @return 成功结果
     */
    public static ChildOutcome ok(RoutedIntent intent, List<String> notices, TrialTurn turn,
                                  List<NestedRoute> children) {
        return new ChildOutcome(intent, notices == null ? List.of() : new ArrayList<>(notices), turn, null,
                false, children, null, null, null, null, null, null);
    }

    /**
     * 失败结果：保留中文失败摘要，不抛异常（一子失败其它继续）。
     *
     * @param intent 执行意图
     * @param error  失败摘要
     * @return 失败结果
     */
    public static ChildOutcome failed(RoutedIntent intent, String error) {
        return new ChildOutcome(intent, List.of(), null, error, false);
    }

    /**
     * 跳过结果：用于超出并行/串行上限的候选，时间线上仍要留一行。
     *
     * @param intent 执行意图
     * @param note   中文跳过说明
     * @return 跳过结果
     */
    public static ChildOutcome skipped(RoutedIntent intent, String note) {
        return new ChildOutcome(intent, List.of(), null, note, true);
    }

    /**
     * 补上执行时算定的参与者身份，返回一个新的不可变结果。
     *
     * <p>为什么由执行侧填、消费侧只读：嵌套方案的深度 / 父键来自 {@link MaNestedContext} 的
     * 线程内栈，子执行结束、栈已弹出之后再算只会退化成根层（{@code p-0-root-*}）。
     * 身份必须与直播 begin 同一时刻、同一份对象，落库与续跑都只认这一份。
     *
     * @param view 执行时算出的身份；可空（空则原样返回）
     * @return 带身份的新结果
     */
    public ChildOutcome withParticipant(ParticipantView view) {
        if (view == null) {
            return this;
        }
        return new ChildOutcome(intent, notices, turn, error, skipped, children, reasoning, workflow,
                conclusionName, conclusionReasoning, view, mainNote);
    }

    /**
     * 挂上方案主及时纠错的短交接与判定思考（不改其它字段）。
     *
     * <p>note 写在**本步之后**：直播顺序是「本步正文 → 短交接 → 下一位 begin」，
     * 落库也按同一顺序写，刷新后思考仍挂在这条短交接下面。
     *
     * @param note 短交接记录；null 时原样返回
     * @return 带 note 的新结果
     */
    public ChildOutcome withMainNote(MaMainNote note) {
        if (note == null) {
            return this;
        }
        return new ChildOutcome(intent, notices, turn, error, skipped, children, reasoning, workflow,
                conclusionName, conclusionReasoning, participant, note);
    }

    /**
     * 是否有可参与选优 / 投票 / 汇总的正文。
     *
     * @return true 表示非跳过、无错误且正文非空
     */
    public boolean hasAnswer() {
        return !skipped && error == null && turn != null
                && turn.getAssistantText() != null && !turn.getAssistantText().isBlank();
    }

    /**
     * 静态口径的同义方法：模板里大量「过滤有正文的子」写法用方法引用更顺。
     *
     * @param outcome 子结果；可空
     * @return 可参与选优时为 true
     */
    public static boolean hasAnswer(ChildOutcome outcome) {
        return outcome != null && outcome.hasAnswer();
    }

    /**
     * 候选 route_key；缺失时退回 Agent id，保证日志与时间线可读。
     *
     * @return 非空标识
     */
    public String key() {
        String key = intent.candidate().route().getRouteKey();
        if (key != null && !key.isBlank()) {
            return key.trim();
        }
        AgentDef agent = intent.candidate().agent();
        return agent == null || agent.getId() == null ? "unknown" : "#" + agent.getId();
    }

    /**
     * 静态口径的同义方法：日志、泳道与投票解析都按 route_key 对齐。
     *
     * @param outcome 子结果
     * @return 非空标识
     */
    public static String keyOf(ChildOutcome outcome) {
        return outcome.key();
    }

    /**
     * @param outcomes 已执行结果
     * @param key      成员路由键
     * @return 该成员最后一次结果；没有时 null
     */
    static ChildOutcome latestOutcome(List<ChildOutcome> outcomes, String key) {
        if (outcomes == null || key == null || key.isBlank()) {
            return null;
        }
        for (int i = outcomes.size() - 1; i >= 0; i--) {
            ChildOutcome outcome = outcomes.get(i);
            if (outcome != null && key.equals(outcome.key())) {
                return outcome;
            }
        }
        return null;
    }

    /**
     * @param outcome 成员结果
     * @return 成文结论；没有时为空串
     */
    static String assistantOf(ChildOutcome outcome) {
        return outcome == null || outcome.turn() == null ? "" : outcome.turn().getAssistantText();
    }

    /**
     * @param outcome 成员结果
     * @return true 表示正常成员没交出一句话结论
     */
    static boolean isBlankMemberConclusion(ChildOutcome outcome) {
        String line = outcome == null || outcome.turn() == null ? "" : outcome.turn().getMemberConclusion();
        return line == null || line.isBlank();
    }

    /**
     * 一位成员交给下一手的产物路径：只取文件名，不带工作区绝对路径、工具入参或结果原文。
     *
     * @param outcome 成员结果；可空
     * @return 产物文件名列表；没有产物时为空列表
     */
    static List<String> artifactsOf(ChildOutcome outcome) {
        if (outcome == null || outcome.turn() == null || outcome.turn().getFiles() == null) {
            return List.of();
        }
        return outcome.turn().getFiles().stream()
                .map(file -> file == null || file.fileName() == null ? "" : file.fileName().trim())
                .filter(name -> !name.isEmpty())
                .distinct()
                .toList();
    }
}
