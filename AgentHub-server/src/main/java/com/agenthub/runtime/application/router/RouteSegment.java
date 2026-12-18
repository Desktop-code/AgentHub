package com.agenthub.runtime.application.router;

import com.agenthub.runtime.domain.model.MaMainNote;
import com.agenthub.runtime.domain.model.ParticipantView;
import com.agenthub.runtime.domain.model.TrialTurn;
import com.agenthub.runtime.domain.model.WorkflowRunView;

import java.util.List;

/**
 * 思考落库用的一个子 Agent 段。所属域：runtime 的 application（router）。
 *
 * @param routeLine           「路由到 {名}（key），依据：…」
 * @param turn                该子执行结果；失败时可空
 * @param error               失败摘要；成功为 null
 * @param children            目标方案内部的下一层跳（「方案 → 各子专家」逐块展示用）；其余为空表
 * @param reasoning           该段自己的判定推理（只有方案分流会有：方案在分给子专家前想的那一段）
 * @param workflow            工作流目标的执行卡片终态（只有 WORKFLOW 目标会非空）；落库后刷新仍能看卡片
 * @param conclusionName      目标方案自己的汇总结论名；没有真汇总时为 null
 * @param conclusionReasoning 目标方案汇总模型的推理；随「方案结论：X」一起落库
 * @param participant         开跑时的身份；与 SSE begin 同一份。没开跑（跳过 / 说明行）为 null
 * @param mainNote            主及时纠错的短交接 + 判定思考；写在本段之后、下一位 begin 之前
 */
public record RouteSegment(String routeLine, TrialTurn turn, String error, List<NestedRoute> children,
                           String reasoning, WorkflowRunView workflow, String conclusionName,
                           String conclusionReasoning, ParticipantView participant, MaMainNote mainNote) {

    /**
     * 兼容构造：普通子 Agent / 工作流目标没有下一层可展开，也没有自己的判定推理。
     *
     * @param routeLine 「路由到 {名}（key），依据：…」
     * @param turn      该子执行结果；失败时可空
     * @param error     失败摘要；成功为 null
     */
    public RouteSegment(String routeLine, TrialTurn turn, String error) {
        this(routeLine, turn, error, List.of(), null, null, null, null, null, null);
    }

    /**
     * 兼容构造：有下一层但没有自己的判定推理。
     *
     * @param routeLine 「路由到 {名}（key），依据：…」
     * @param turn      该子执行结果；失败时可空
     * @param error     失败摘要；成功为 null
     * @param children  下一层跳
     */
    public RouteSegment(String routeLine, TrialTurn turn, String error, List<NestedRoute> children) {
        this(routeLine, turn, error, children, null, null, null, null, null, null);
    }

    /**
     * 兼容构造：有判定推理、没有工作流卡片（方案分流走这条）。
     *
     * @param routeLine 路由行
     * @param turn      子执行结果
     * @param error     失败摘要
     * @param children  下一层跳
     * @param reasoning 本段判定推理
     */
    public RouteSegment(String routeLine, TrialTurn turn, String error, List<NestedRoute> children,
                        String reasoning) {
        this(routeLine, turn, error, children, reasoning, null, null, null, null, null);
    }

    /**
     * 兼容构造：有工作流卡片、没有目标方案汇总结论（工作流段与既有调用点走这条）。
     *
     * @param routeLine 路由行
     * @param turn      子执行结果
     * @param error     失败摘要
     * @param children  下一层跳
     * @param reasoning 本段判定推理
     * @param workflow  卡片终态
     */
    public RouteSegment(String routeLine, TrialTurn turn, String error, List<NestedRoute> children,
                        String reasoning, WorkflowRunView workflow) {
        this(routeLine, turn, error, children, reasoning, workflow, null, null, null, null);
    }

    /**
     * 兼容构造：结论名已有、身份稍后用 {@link #withParticipant} 补。
     *
     * @param routeLine           路由行
     * @param turn                子执行结果
     * @param error               失败摘要
     * @param children            下一层跳
     * @param reasoning           本段判定推理
     * @param workflow            卡片终态
     * @param conclusionName      汇总结论名
     * @param conclusionReasoning 汇总推理
     */
    public RouteSegment(String routeLine, TrialTurn turn, String error, List<NestedRoute> children,
                        String reasoning, WorkflowRunView workflow, String conclusionName,
                        String conclusionReasoning) {
        this(routeLine, turn, error, children, reasoning, workflow, conclusionName, conclusionReasoning,
                null, null);
    }

    /**
     * 兼容构造：身份已有、没有主及时纠错交接（停等补写 / 旧调用点走这条）。
     *
     * @param routeLine           路由行
     * @param turn                子执行结果
     * @param error               失败摘要
     * @param children            下一层跳
     * @param reasoning           本段判定推理
     * @param workflow            卡片终态
     * @param conclusionName      汇总结论名
     * @param conclusionReasoning 汇总推理
     * @param participant         开跑时的身份
     */
    public RouteSegment(String routeLine, TrialTurn turn, String error, List<NestedRoute> children,
                        String reasoning, WorkflowRunView workflow, String conclusionName,
                        String conclusionReasoning, ParticipantView participant) {
        this(routeLine, turn, error, children, reasoning, workflow, conclusionName, conclusionReasoning,
                participant, null);
    }

    /**
     * 挂上工作流卡片终态（不改其它字段）。
     *
     * @param view 卡片终态；null 时原样返回
     * @return 带卡片的段
     */
    public RouteSegment withWorkflow(WorkflowRunView view) {
        return view == null ? this
                : new RouteSegment(routeLine, turn, error, children, reasoning, view,
                        conclusionName, conclusionReasoning, participant, mainNote);
    }

    /**
     * 挂上开跑时的身份（不改其它字段）。
     *
     * @param who 参与者身份；null 时原样返回
     * @return 带身份的段
     */
    public RouteSegment withParticipant(ParticipantView who) {
        return who == null ? this
                : new RouteSegment(routeLine, turn, error, children, reasoning, workflow,
                        conclusionName, conclusionReasoning, who, mainNote);
    }

    /**
     * 挂上主及时纠错的短交接与判定思考（不改其它字段）。
     *
     * @param note 短交接记录；null 时原样返回
     * @return 带 note 的段
     */
    public RouteSegment withMainNote(MaMainNote note) {
        return note == null ? this
                : new RouteSegment(routeLine, turn, error, children, reasoning, workflow,
                        conclusionName, conclusionReasoning, participant, note);
    }

    /** 下一层跳防御性归一：null → 空表，写时间线时不必逐处判空。 */
    public RouteSegment {
        children = children == null ? List.of() : List.copyOf(children);
        reasoning = reasoning == null || reasoning.isBlank() ? null : reasoning;
        conclusionName = conclusionName == null || conclusionName.isBlank() ? null : conclusionName;
        conclusionReasoning =
                conclusionReasoning == null || conclusionReasoning.isBlank() ? null : conclusionReasoning;
    }
}
