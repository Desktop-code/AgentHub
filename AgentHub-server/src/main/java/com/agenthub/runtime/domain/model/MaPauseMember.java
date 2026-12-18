package com.agenthub.runtime.domain.model;

import com.agenthub.runtime.application.router.NestedRoute;
import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 方案串行执行里的一位成员快照。所属域：runtime。
 *
 * <p>为什么要把「已经跑完的成员」也存下来：方案停等发生在请求线程里，此时整轮的
 * 分段事件还没落库。若只存「停在第几位」，用户刷新后前几位专家的卡片与正文会整段消失。
 * 因此停等时把已完成成员的终稿、思考、工具、文件、工作流卡与内层方案一并序列化，
 * 恢复时按原顺序补写；续跑成功后只追加新成员的段，已写过的键由 {@code writtenKeys} 拦住。
 *
 * <p>participant 字段拆平存：身份是回放挂卡的关键，拆平后前端 / SQL 排查也更直观。
 * 未执行的成员（remaining）只带路由信息，没有 turn / answer。
 */
@Data
public class MaPauseMember {

    /** 路由键（同一方案内稳定；续跑时按它从当前候选里重新取 AgentDef） */
    private String routeKey;
    /** 参与者稳定 id（与直播 begin 同一份，回放按它挂卡） */
    private String participantId;
    /** 参与者展示名 */
    private String participantName;
    /** 参与者类型，见 {@link ParticipantView} 的 KIND_* */
    private String participantKind;
    /** 嵌套层级；本刀只支持根层 0 */
    private int participantDepth;
    /** 交给该成员的子问题（固定串行即用户原问；路由后串行是判路由切分句） */
    private String subQuery;
    /** 判定依据，落库时写进路由行 */
    private String reason;
    /** 路由行（「路由到 …」）；可空 */
    private String routeLine;
    /** 该成员自己的判定推理；只有方案分流成员会有 */
    private String reasoning;
    /** 该成员的成文终答；失败 / 未执行时为空 */
    private String answer;
    /** 失败摘要；成功为 null */
    private String error;
    /** 失败标记（timeout / 配置错误等；跳过不算失败） */
    private boolean failed;
    /** 超出上限未执行的成员 */
    private boolean skipped;
    /** 完整执行结果（思考、工具、文件、token 口径）；未执行时为空 */
    private TrialTurn turn;
    /** 工作流目标的卡片终态；只有工作流成员会非空 */
    private WorkflowRunView workflow;
    /** 目标方案内部各跳；只有 MA 目标会非空 */
    private List<NestedRoute> children = new ArrayList<>();
    /** 目标方案自己的汇总结论名；只有 MA 目标真汇总过才非空 */
    private String conclusionName;
    /** 目标方案汇总模型的推理 */
    private String conclusionReasoning;
    /**
     * 串行队列步骤类型：NORMAL / REWORK / RECHECK / CHECK_RETRY / MAIN_FIX。
     * 可空：老快照缺字段时按普通步续跑，不启动报错。
     */
    private String stepKind;

    /**
     * 缺结论停等后用户选「让检查重新检查」的续跑步类型。
     *
     * <p>单独标记：这次重检要按新访次投影（新机械路由行、新卡），
     * 不能把新结论追加到上一轮的停等卡里。
     */
    public static final String STEP_CHECK_RETRY = "CHECK_RETRY";
    /** 所属闸门路由键；普通步为空 */
    private String gateKey;
    /** 被打回的交付者 / 主纠错对象路由键；普通步为空 */
    private String delivererKey;
    /** 检查列出的未满足条件；补课 / 复检 / 主偏离用 */
    private List<String> unmet = new ArrayList<>();
    /**
     * 这一次上场已经给出的结构化闸门结论（PASS / FAIL / NEED_USER）。
     *
     * <p>成员一边给出结论、一边询问时，停等会先挂起，闸门动作要等用户答完再决定。
     * 只选定交付方式时靠这份结论走原有交回，不能把上一步带进来的 {@link #unmet} 当成这一次的结论。
     * 老快照没有该字段，按「这次没有结构化结论」处理，不为旧会话回填。
     */
    private String recordedVerdict;
    /** 与 {@link #recordedVerdict} 一起落下的原因；老快照为空 */
    private String recordedReason;
    /** 这一次 FAIL 列出的未满足条件；与步骤上沿用的 {@link #unmet} 分开 */
    private List<String> recordedUnmet = new ArrayList<>();
    /** 检查上一轮成文结论；复检对照用；主纠错时亦可夹带上一版产物 */
    private String previousGateText;
    /**
     * 本轮计划里的前置成员 key；空表示无依赖。
     *
     * <p>续跑时按原计划顺序恢复：依赖只指向更早成员，因此已完成的前置一定在 done 或
     * remaining 的更前位置，串行续跑不会把有依赖的步骤提前派出去。
     */
    private List<String> dependsOn = new ArrayList<>();
    /**
     * 该成员在原计划里的步序号（从 1 开始）；旧等待行 / 非计划停等为空。
     *
     * <p>并行波次可能让「计划序号在停等成员之后」的独立步骤先完成；续跑按这个序号
     * 重排 done + paused + remaining，计划卡与依赖顺序才不会因为完成先后被打乱。
     */
    private Integer planIndex;
    /**
     * 主及时纠错挂在这一版交卷之后的短交接（短句 + 判定思考）；没判定过为空。
     *
     * <p>为什么必须存进停等快照：方案停等发生在请求线程里，此时整轮事件还没落库，
     * 已跑完成员的正文靠这份快照补写。漏存这一项，直播里出现过的判定短句与判定思考
     * 在刷新 / 回放 / 从历史打开时就整段消失。老等待行没有该字段，按「没有判定」处理。
     */
    private MaMainNote mainNote;

    /**
     * 还原成参与者身份。
     *
     * @return 参与者身份；id 为空时返回 null（跳过行没有身份）
     */
    public ParticipantView participant() {
        if (participantId == null || participantId.isBlank()) {
            return null;
        }
        return new ParticipantView(participantId, participantName == null ? "" : participantName,
                participantKind, routeKey, participantDepth);
    }
}
