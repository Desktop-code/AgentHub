package com.agenthub.runtime.application.router;

import com.agenthub.runtime.domain.model.MaPauseMember;
import com.agenthub.runtime.domain.model.MaPauseSnapshot;
import com.agenthub.runtime.domain.model.ParticipantView;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 串行方案允许停等的边界。所属域：runtime。
 *
 * <p>为什么要单独一层 scope 而不是在 ChildRunner 里读会话：子执行只负责「跑成员」，
 * 是否允许停等、停等要带哪些上下文（方案名、用户原文、已跳过成员、已写键）由编排层决定。
 * 根层（depth=0）与一层嵌套（depth=1）的单链串行方案建 scope；并行模板、多成员串行
 * 与更深嵌套传 null，行为与现网逐字一致。
 *
 * <p>入口块与判定推理也在这里带上：停等发生时整轮还没落库，回放若要还原「入口 → 判定 →
 * 各成员」，就必须把已经推给直播的入口身份、判定推理与决策行一起存进等待态，
 * 否则刷新后用户已经看过的入口块会消失。
 *
 * @param maDefId       方案定义 id
 * @param schemeName    方案展示名
 * @param template      当前串行模板
 * @param depth         嵌套层级（0 = 入口本身，1 = 入口分到的方案）
 * @param parentKey     当前层方案路由键（根层为空）
 * @param userText      用户原文
 * @param modelUser     送给模型的用户侧文本（含记忆 / 近轮）
 * @param skipped       超出上限未执行的成员（保留给汇总与再次停等）
 * @param seedDone      续跑时已经跑完的成员（停等时用于拼前置摘要 / 补写事件）
 * @param writtenKeys   续跑时已经写进时间线的路由键
 * @param gateway       入口参与者身份；嵌套方案为空（首轮直播已经推过）
 * @param judgeReasoning 判路由 / 分流模型的推理；首轮停等要落库
 * @param decisionBlock 多意图决策块（机器 JSON）；与普通轮落库同口径
 * @param planId        方案本轮计划 id；空表示这次停等没有计划卡（旧方案）
 * @param planVersion   方案本轮计划版本；续跑沿用同一张卡
 */
public record MaPauseScope(Long maDefId, String schemeName, String template, int depth, String parentKey,
                           String userText, String modelUser, List<MaPauseMember> skipped,
                           List<MaPauseMember> seedDone, Set<String> writtenKeys,
                           ParticipantView gateway, String judgeReasoning, String decisionBlock,
                           String planId, int planVersion) {

    /** 防御性归一：null → 空容器，调用方不必逐处判空。 */
    public MaPauseScope {
        skipped = skipped == null ? new ArrayList<>() : new ArrayList<>(skipped);
        seedDone = seedDone == null ? new ArrayList<>() : new ArrayList<>(seedDone);
        writtenKeys = writtenKeys == null ? new LinkedHashSet<>() : new LinkedHashSet<>(writtenKeys);
        planId = planId == null || planId.isBlank() ? null : planId.trim();
        planVersion = Math.max(1, planVersion);
    }

    /**
     * 首次执行时的 scope：没有已完成 / 已写键。
     *
     * @param maDefId     方案 id
     * @param schemeName  方案名
     * @param template    串行模板
     * @param depth       嵌套层级：0 = 入口本身，1 = 入口分到的方案
     * @param parentKey   当前层方案路由键；根层为空
     * @param userText    用户原文
     * @param modelUser   模型侧用户文本
     * @param skipped     超限未执行的成员
     * @param gateway     入口身份；嵌套时为空（入口块由续跑时反查补写）
     * @param judgeReasoning 入口判定推理；可空
     * @param decisionBlock 决策块机器 JSON；可空
     * @param planId        方案本轮计划 id；未开启计划为空
     * @param planVersion   方案本轮计划版本；未开启计划为 1
     * @return 首次停等边界
     */
    public static MaPauseScope root(Long maDefId, String schemeName, String template, int depth, String parentKey,
                                    String userText, String modelUser, List<MaPauseMember> skipped,
                                    ParticipantView gateway, String judgeReasoning, String decisionBlock,
                                    String planId, int planVersion) {
        return new MaPauseScope(maDefId, schemeName, template, depth, parentKey, userText, modelUser,
                skipped, List.of(), Set.of(), gateway, judgeReasoning, decisionBlock, planId, planVersion);
    }

    /**
     * 续跑时的 scope：沿用首次停等的方案 / 用户原文，带回已完成成员与已写键。
     *
     * @param state 从库里读出的停等快照
     * @return 续跑停等边界
     */
    public static MaPauseScope resume(MaPauseSnapshot state) {
        return new MaPauseScope(state.getMaDefId(), state.getSchemeName(), state.getTemplate(),
                state.getDepth(), state.getParentKey(), state.getUserText(), state.getModelUser(),
                state.getSkipped(), state.getDone(), state.getWrittenKeys(), state.getGateway(),
                state.getJudgeReasoning(), state.getDecisionBlock(), state.getMaPlanId(),
                state.getMaPlanVersion());
    }

    /**
     * 续跑 scope：把「已被用户答复的询问者」并入已完成成员。
     *
     * <p>用于「这位只负责询问、答复后交给下一位」的续跑：询问者本人不再重跑，
     * 但续跑若又有人提问，新快照的 done 必须含它，否则计划成员与 STEP 编号会缩水，
     * 刷新后计划卡从 3 步变成 2 步。
     *
     * @param state    从库里读出的停等快照
     * @param answered 已被答复、不再重跑的询问者；可空
     * @return 续跑停等边界
     */
    public static MaPauseScope resumeWithAnswered(MaPauseSnapshot state, MaPauseMember answered) {
        List<MaPauseMember> seedDone = new ArrayList<>(state.getDone());
        if (answered != null) {
            seedDone.add(answered);
        }
        return new MaPauseScope(state.getMaDefId(), state.getSchemeName(), state.getTemplate(),
                state.getDepth(), state.getParentKey(), state.getUserText(), state.getModelUser(),
                state.getSkipped(), seedDone, state.getWrittenKeys(), state.getGateway(),
                state.getJudgeReasoning(), state.getDecisionBlock(), state.getMaPlanId(),
                state.getMaPlanVersion());
    }

    /**
     * 动态加人后换计划版本：同一轮后续若再停等 / 续跑，计划卡必须落在新版本上。
     *
     * <p>只改版本号与 planId 的展示口径，方案 / 用户原文 / 已写键等边界全部沿用。
     *
     * @param nextVersion 新版本号（从 1 开始）
     * @return 换版本后的停等边界
     */
    public MaPauseScope withPlanVersion(int nextVersion) {
        return new MaPauseScope(maDefId, schemeName, template, depth, parentKey, userText, modelUser,
                skipped, seedDone, writtenKeys, gateway, judgeReasoning, decisionBlock, planId, nextVersion);
    }
}
