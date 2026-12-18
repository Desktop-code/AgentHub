package com.agenthub.runtime.domain.model;

import lombok.Data;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 方案「停在某个成员处等用户回复」时的完整可恢复状态。所属域：runtime。
 *
 * <p>最小可续跑集合：这一轮的用户原文与模型输入、停在第几位（pausedMember / remaining）、
 * 问句与选项（choice）、刚才那位已经答出的正文（pausedAnswer，续跑时作为上一段结论交回）、
 * 已经跑完且已落库的成员（done + writtenKeys）。
 *
 * <p>writtenKeys 的语义：这些路由键的「身份行 + 路由行」已经写进会话时间线。
 * 停等补写时据此跳过已完成成员；续跑成功时同一位被问专家的 begin 不能再写第二次，
 * 只追加它这次续跑新产生的思考 / 终稿，卡片才不会分裂成两张。
 */
@Data
public class MaPauseSnapshot {

    /** 会话主键 */
    private Long sessionId;
    /** 方案定义 id；旧 Agent 固定串行没有方案时为空 */
    private Long maDefId;
    /**
     * 停等时那条调用追踪的 traceId。
     *
     * <p>选项卡 / 输入框续跑仍是同一轮的继续，续跑要接回这条链路，不能在「调用追踪」里
     * 另开一条新问题。为空（老等待行）时续跑按原口径新开，不报错。
     */
    private String traceId;
    /** 方案展示名（「方案结论：X」与停止文案用） */
    private String schemeName;
    /** 当前模板：FIXED_SEQUENCE / ROUTER_THEN_SEQUENCE；续跑只支持这两类串行 */
    private String template;
    /** 嵌套层级；本刀只支持 0 */
    private int depth;
    /** 当前层方案路由键；根层为空 */
    private String parentKey;
    /** 发出询问的那位成员（含其完整 turn 与身份） */
    private MaPauseMember pausedMember;
    /** 发出询问的成员刚才答出的正文；续跑时作为「上一段结论」交回 */
    private String pausedAnswer;
    /** 问句 + 选项；waiting=true */
    private AgentChoice choice;
    /** 已经跑完的成员（含完整 turn，用于停等补写与续跑前置摘要） */
    private List<MaPauseMember> done = new ArrayList<>();
    /** 还没跑的成员（只带路由信息） */
    private List<MaPauseMember> remaining = new ArrayList<>();
    /** 超出上限被跳过的成员（保留给汇总与再次停等） */
    private List<MaPauseMember> skipped = new ArrayList<>();
    /** 本次停等之前就已经写进时间线的路由键（再停等时用于去重） */
    private Set<String> preWrittenKeys = new LinkedHashSet<>();
    /**
     * {@link #done} 前缀里「上一次停等已经完整写过」的成员数。
     * 再次停等时这段只作为续跑前置摘要，不再补写正文；其后才是本轮新完成、需要补写事件的成员。
     */
    private int seedDoneSize;
    /** 本次停等之后应当视为「已写身份 / 路由」的路由键（落库 + 续跑去重用） */
    private Set<String> writtenKeys = new LinkedHashSet<>();
    /** 本轮用户原文（续跑时仍作为整体目标） */
    private String userText;
    /** 本轮送给模型的用户侧文本（含记忆 / 近轮；续跑时原样复用） */
    private String modelUser;
    /** 入口参与者身份；停等补写时据此还原「对话入口」块，续跑不再重写 */
    private ParticipantView gateway;
    /** 入口判定 / 方案分流推理；首轮停等落库，续跑不重复 */
    private String judgeReasoning;
    /**
     * 入口判定模型的推理（入口卡专属，不落等待表）。
     *
     * <p>为什么单独一段：嵌套方案停等时，{@link #judgeReasoning} 装的是方案自己的
     * 规划 / 分流推理，入口那一段在进入方案层前就已产生，若不带出来，停等落库只会
     * 写方案推理，刷新后入口卡的「查看思考过程」就空了。
     *
     * <p>不落库：它只用于本次停等补写事件；写进 {@code agent_run_event} 后，
     * 刷新与回放都以事件表为准，等待快照不必再存一份。
     */
    private String entryReasoning;
    /** 多意图决策块（机器 JSON）；与普通轮同口径，续跑不重复 */
    private String decisionBlock;
    /** 方案本轮计划 id；空表示这次停等来自未开启本轮计划的旧运行 */
    private String maPlanId;
    /** 方案本轮计划版本；续跑沿用同一张计划卡 */
    private int maPlanVersion = 1;
    /**
     * 本轮计划是否按依赖派工；续跑沿用同一张多路计划卡。
     * 旧等待行缺省 false，回放仍按当时的单列记录展示。
     */
    private boolean maPlanDependencyDispatch;
    /**
     * 本轮「主及时纠错」的生效值；停等时锁定，续跑即使方案配置被改也按这一份恢复。
     * 默认 false，旧等待行 / 未配置方案按关闭处理。
     */
    private boolean maMainCorrection;
    /** 本轮各闸门已发生的回修轮次；续跑恢复上限计数，避免到顶后又能自动打回 */
    private Map<String, Integer> gateReworks = new LinkedHashMap<>();
    /** 本轮各成员已被主及时纠错交回的次数；与闸门回修分开计数，续跑同样恢复 */
    private Map<String, Integer> mainReworks = new LinkedHashMap<>();
    /**
     * 本轮各闸门因缺结构化结论已重新检查的次数；与回修次数分开。
     * 落库时与 mainReworks 合写进同一 JSON 列（键前缀 {@code miss::}），避免再加列。
     */
    private Map<String, Integer> gateMissingRetries = new LinkedHashMap<>();
    /**
     * 本轮已锁定的闸门声明；停等时写入，续跑按这一份恢复。
     * 不因某位已完成成员停用而清空；老等待行缺此字段时为空表。
     */
    private List<MaPlanGate> planGates = new ArrayList<>();
    /**
     * 动态加人的触发类型：GATE_REWORK_EXHAUSTED / MAIN_CORRECTION_EXHAUSTED。
     *
     * <p>只在「本次停等的成因本来就缺人、且走不下去」时由执行侧打标；落库只用于
     * 让确认后的续跑知道该按闸门还是主纠错路径接队列。提议被确认时会转存进
     * {@link #maDynamicAddPending} 并在这里清空，避免用户选「不补」后再次误触发。
     */
    private String maDynamicAddTrigger;
    /** 触发原因的短摘要（检查未满足条件 / 偏离原因）；只进补人提示词与短句 */
    private String maDynamicAddReason;
    /**
     * 动态加人确认卡挂起的补人提议；普通停等为空。
     *
     * <p>有值表示这次停等问的是「要不要补人」：确认前名单 / 版本 / 成员卡都没有改，
     * 只有用户点「补上并继续」后才由续跑入口应用 {@link #maDynamicAddTrigger} 与这份成员表。
     * 落库时随 {@code decision_block} 的 JSON 信封保存，刷新 / 回放不丢。
     */
    private MaDynamicAddPending maDynamicAddPending;
    /**
     * 本次停等是否来自「到顶卡已用过」的收束。
     *
     * <p>只在内存里从执行侧传到拓扑落点：有值表示不能再推选择卡，拓扑先尝试动态补人，
     * 补不了就按 {@link #gateConclusion} 结束本轮。不落等待表，用户刷新时看到的
     * 要么是补人确认卡，要么是已经结束的失败轮，不会回到旧到顶卡。
     */
    private boolean gateCapConsumed;
    /** 到顶卡用过后仍不通过时的收束说明；只用于失败收口，不再生成可点选项 */
    private String gateConclusion;
    /**
     * 这次回复只选定了交付方式：续跑不要停等用户本人贴正文，也不要把问句和选项文案拼回去。
     *
     * <p>只活在这一次续跑的内存里，不进等待表。下一轮停等是新快照，不会把这个标记带过去。
     */
    private transient boolean useRoundDelivery;

    /** 防御性归一：null 列表 / 集合 → 空容器。反序列化与装配都走这里。 */
    public MaPauseSnapshot() {
        done = new ArrayList<>();
        remaining = new ArrayList<>();
        skipped = new ArrayList<>();
        preWrittenKeys = new LinkedHashSet<>();
        writtenKeys = new LinkedHashSet<>();
        planGates = new ArrayList<>();
    }

    /**
     * @return 发出询问的成员路由键；没有时为空串
     */
    public String pausedKey() {
        return pausedMember == null || pausedMember.getRouteKey() == null
                ? "" : pausedMember.getRouteKey().trim();
    }

    /**
     * @return 发出询问的成员参与者 id；没有时为空串
     */
    public String pausedParticipantId() {
        return pausedMember == null || pausedMember.getParticipantId() == null
                ? "" : pausedMember.getParticipantId().trim();
    }
}
