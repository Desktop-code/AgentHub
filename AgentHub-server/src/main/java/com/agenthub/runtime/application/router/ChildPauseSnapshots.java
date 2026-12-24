package com.agenthub.runtime.application.router;

import com.agenthub.runtime.domain.model.AgentChoice;
import com.agenthub.runtime.domain.model.ChoiceCapture;
import com.agenthub.runtime.domain.model.MaPauseMember;
import com.agenthub.runtime.domain.model.MaPauseSnapshot;
import com.agenthub.runtime.domain.model.MaPlanMember;
import com.agenthub.runtime.domain.model.ParticipantView;
import com.agenthub.runtime.domain.service.ChoiceCaptureHolder;
import com.agenthub.runtime.domain.service.TrialProgress;
import com.agenthub.runtime.infra.agentscope.ReActTrialExecutor;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 停等快照与选项发布。所属域：runtime 的 application。
 *
 * <p>一次快照来自同一瞬间的已完成键、剩余键和计划计数。先写采集槽，再推
 * {@code choice.awaiting()}。{@code stepKind}、回修次数和主纠错次数随快照带走，续跑才能重建补课、复检和主纠错。
 */
final class ChildPauseSnapshots {

    private ChildPauseSnapshots() {
    }

    /**
     * 把当前 SequenceStep 的类型与输入写进停等成员，续跑才能重建补课 / 复检 / 主纠错。
     *
     * @param member 停等成员
     * @param step   当前步骤；可空
     */
    static void stampStep(MaPauseMember member, SequenceStep step) {
        if (member == null || step == null) {
            return;
        }
        member.setStepKind(step.kind().name());
        member.setGateKey(step.gateKey());
        member.setDelivererKey(step.delivererKey());
        member.setUnmet(new ArrayList<>(step.unmet()));
        member.setPreviousGateText(step.previousGateText());
    }
    /**
     * 动态加人触发原因裁剪：只留给补人提示词与方案主短句，不把整段检查正文 / 交卷正文塞进去。
     *
     * @param reason 原始原因；可空
     * @return 不超过 200 字的单行摘要
     */
    static String clipDynamicAddReason(String reason) {
        String text = reason == null ? "" : reason.trim().replaceAll("\\s+", " ");
        if (text.isEmpty()) {
            return "";
        }
        return text.length() <= 200 ? text : text.substring(0, 199) + "…";
    }
    /**
     * 把平台生成的停等选项写进本轮采集槽，并当场推进直播。
     *
     * <p>为什么不能只写采集槽：直播里的 choice 帧此前只来自成员叶子那条
     * {@code ReActTrialExecutor.settleChoice}；闸门停等 / 缺结论 / 主纠错到顶走的是本方法，
     * 于是平台选项在运行中根本看不到，只能等落库后的收尾合并补插——锚点又会落在更早的
     * 同名检查卡后面，看起来「选项卡事后插到上面」。这里在产生的这一刻就推一帧，
     * 位置紧跟当前访次；落库仍由 {@code pauseRun} 统一写，直播与回放各一份、顺序一致。
     *
     * @param choice   问句与选项；为空时不动
     * @param progress 本轮增量出口；可空（同步 / 窄测）
     */
    static void publishChoice(AgentChoice choice, TrialProgress progress) {
        if (choice == null) {
            return;
        }
        ChoiceCapture capture = ChoiceCaptureHolder.current();
        if (capture != null) {
            capture.accept(choice);
        }
        /*
         * 统一按「等待用户」推送：这三条路径产生选项后必然停等（补人成功时会 choiceRetract）。
         * 不标 waiting 的话前端不会把下一句当回复，卡片也点不动。
         */
        if (progress != null) {
            progress.choice(choice.awaiting());
        }
    }
    /**
     * 按成员路由键定位计划成员意图。
     *
     * <p>闸门策略带着名单时优先用它；没有闸门声明（{@code gatePolicy} 为空）时回落到本次
     * 执行的完整名单。主及时纠错与闸门无关，停等快照不能因为「没有闸门」就缺成员或丢计数。
     *
     * @param gatePolicy 闸门策略；可空
     * @param roster     本次执行的完整名单；可空
     * @param key        成员路由键
     * @return 成员意图；两处都定位不到时 null
     */
    static RoutedIntent planIntentOf(GateReworkPolicy gatePolicy, List<RoutedIntent> roster, String key) {
        RoutedIntent fromPolicy = gatePolicy == null ? null : gatePolicy.intentOf(key);
        if (fromPolicy != null) {
            return fromPolicy;
        }
        if (roster == null || key == null || key.isBlank()) {
            return null;
        }
        String wanted = key.trim();
        for (RoutedIntent intent : roster) {
            if (intent != null && wanted.equals(RoutedIntent.routeKeyOf(intent))) {
                return intent;
            }
        }
        return null;
    }
    /**
     * 本轮计划路径的停等快照：步骤类型、闸门次数、门禁声明一并写入。
     *
     * <p>主及时纠错与闸门无关：没有闸门声明时也要能落这份快照（{@code main_reworks_json} /
     * 开关锁定 / 同一 planId 不能丢），因此成员定位不能只依赖 {@link GateReworkPolicy}。
     *
     * @param scope          停等边界
     * @param roundPlan      本轮计划跟踪器
     * @param gatePolicy     闸门策略（与计划声明同一份）；没有闸门时可为空
     * @param roster         本次执行的完整名单（与 intents 同源）；闸门策略没覆盖到成员时按它兜底
     * @param pausedStep     当前停住的队列步骤（含类型与补课输入）
     * @param remainingSteps 队列里尚未执行的步骤
     * @param pausedOutcome  停住成员的结果
     * @param choice         问句与选项
     * @param outcomes       已执行结果
     * @param sessionId      会话
     * @return 控制流信号
     */
    static MaPauseSignal buildPlanPauseSnapshot(MaPauseScope scope, SchemeRoundPlanTracker roundPlan,
                                                        GateReworkPolicy gatePolicy, List<RoutedIntent> roster,
                                                        SequenceStep pausedStep,
                                                        List<SequenceStep> remainingSteps,
                                                        ChildOutcome pausedOutcome, AgentChoice choice,
                                                        List<ChildOutcome> outcomes, long sessionId) {
        return buildPlanPauseSnapshot(scope, roundPlan, gatePolicy, roster, pausedStep, remainingSteps,
                pausedOutcome, choice, outcomes, sessionId, null);
    }
    /**
     * 同 {@link #buildPlanPauseSnapshot(MaPauseScope, SchemeRoundPlanTracker, GateReworkPolicy,
     * List, SequenceStep, List, ChildOutcome, AgentChoice, List, long)}；
     * 并行波次停等时额外带上「已真正完成」的成员键，避免把同批未完成 / 缺结论的成员误记成 done。
     *
     * @param completedKeys 已真正完成的成员键；空表示按 outcomes 反推（串行链沿用旧口径）
     */
    static MaPauseSignal buildPlanPauseSnapshot(MaPauseScope scope, SchemeRoundPlanTracker roundPlan,
                                                        GateReworkPolicy gatePolicy, List<RoutedIntent> roster,
                                                        SequenceStep pausedStep,
                                                        List<SequenceStep> remainingSteps,
                                                        ChildOutcome pausedOutcome, AgentChoice choice,
                                                        List<ChildOutcome> outcomes, long sessionId,
                                                        Set<String> completedKeys) {
        return buildPlanPauseSnapshot(scope, roundPlan, gatePolicy, roster, pausedStep, remainingSteps,
                pausedOutcome, choice, outcomes, sessionId, completedKeys, "", "");
    }
    /**
     * 同 {@link #buildPlanPauseSnapshot(MaPauseScope, SchemeRoundPlanTracker, GateReworkPolicy,
     * List, SequenceStep, List, ChildOutcome, AgentChoice, List, long, Set)}；
     * 额外带上「动态加人」的触发标记：只有闸门回修到顶 / 主纠错到顶这类「缺人且走不下去」
     * 的停等才打标，拓扑据此在落定点尝试补人；其余停等（缺结论 / 理解有误）保持空标记。
     *
     * @param dynamicAddTrigger 触发类型；空表示本次停等不尝试补人
     * @param dynamicAddReason  触发原因摘要（已脱敏）；只进补人提示词与短句
     */
    static MaPauseSignal buildPlanPauseSnapshot(MaPauseScope scope, SchemeRoundPlanTracker roundPlan,
                                                        GateReworkPolicy gatePolicy, List<RoutedIntent> roster,
                                                        SequenceStep pausedStep,
                                                        List<SequenceStep> remainingSteps,
                                                        ChildOutcome pausedOutcome, AgentChoice choice,
                                                        List<ChildOutcome> outcomes, long sessionId,
                                                        Set<String> completedKeys,
                                                        String dynamicAddTrigger, String dynamicAddReason) {
        String pausedKey = pausedStep.stepKey();
        MaPauseSnapshot state = baseSnapshot(scope, sessionId);
        List<MaPauseMember> done = new ArrayList<>(scope.seedDone());
        Set<String> doneKeys = new LinkedHashSet<>();
        for (MaPauseMember member : done) {
            addKey(doneKeys, member.getRouteKey());
        }
        int pausedPlanIndex = roundPlan.stepIndexOf(pausedKey);
        /*
         * 并行波次可能让「计划序号在停等成员之后」的独立步骤先完成，
         * 因此 done 不能只扫停等位之前：按计划顺序扫全表，只收真正完成的成员。
         */
        for (int i = 1; i <= roundPlan.plan().size(); i++) {
            MaPlanMember member = roundPlan.plan().memberAt(i);
            if (member == null || i == pausedPlanIndex || doneKeys.contains(member.key())) {
                continue;
            }
            boolean completed = completedKeys == null
                    ? ChildOutcome.latestOutcome(outcomes, member.key()) != null
                    : completedKeys.contains(member.key());
            if (!completed) {
                continue;
            }
            ChildOutcome outcome = ChildOutcome.latestOutcome(outcomes, member.key());
            RoutedIntent intent = planIntentOf(gatePolicy, roster, member.key());
            if (outcome == null || intent == null) {
                continue;
            }
            done.add(pauseMemberOf(outcome, intent));
            doneKeys.add(member.key());
        }
        state.setDone(done);
        stampPlanIndexes(roundPlan, done);
        state.setSeedDoneSize(scope.seedDone().size());
        RoutedIntent pausedIntent = pausedStep.intent() != null
                ? pausedStep.intent() : planIntentOf(gatePolicy, roster, pausedKey);
        MaPauseMember paused = pauseMemberOf(pausedOutcome, pausedIntent);
        // 补课 / 复检 / 主纠错的类型与输入必须随 paused 落库，续跑不能一律建成普通步
        stampStep(paused, pausedStep);
        stampPlanIndex(roundPlan, paused);
        state.setPausedMember(paused);
        state.setPausedAnswer(ChildOutcome.assistantOf(pausedOutcome));
        // 动态加人触发标记：只在缺人且继续尝试仍走不下去的停等打标，普通询问不打标
        state.setMaDynamicAddTrigger(dynamicAddTrigger == null ? "" : dynamicAddTrigger.trim());
        state.setMaDynamicAddReason(clipDynamicAddReason(dynamicAddReason));
        state.setChoice(choice.awaiting());
        /*
         * 剩余队列优先按 SequenceStep 写入：复检、后续补课与主纠错不能丢。
         * 队列里没有、但计划里仍排在后面的普通成员再补上，避免名单缩水。
         */
        Set<String> remainingKeys = new LinkedHashSet<>();
        List<MaPauseMember> remaining = new ArrayList<>();
        if (remainingSteps != null) {
            for (SequenceStep next : remainingSteps) {
                if (next == null || next.intent() == null) {
                    continue;
                }
                MaPauseMember member = pauseMemberOf(next.intent());
                stampStep(member, next);
                remaining.add(member);
                addKey(remainingKeys, next.stepKey());
                addKey(remainingKeys, RoutedIntent.routeKeyOf(next.intent()));
            }
        }
        Set<String> skippedKeys = new LinkedHashSet<>();
        for (MaPauseMember skip : scope.skipped()) {
            addKey(skippedKeys, skip.getRouteKey());
        }
        /*
         * 剩余队列就是「当前计划里还没完成的步骤」，不按停等位置截断：
         * 闸门回修会按计划顺序把排在它前面、还没上场的成员一起带上，
         * 停等落在这里时若只从停等位置往后收，这些人续跑就再也不会出现。
         * 已完成的成员不进剩余队列，续跑不会重跑他们已经跑过的步骤。
         */
        for (int i = 1; i <= roundPlan.plan().size(); i++) {
            if (i == pausedPlanIndex) {
                continue;
            }
            MaPlanMember member = roundPlan.plan().memberAt(i);
            if (member == null || skippedKeys.contains(member.key())
                    || remainingKeys.contains(member.key()) || doneKeys.contains(member.key())) {
                continue;
            }
            RoutedIntent intent = planIntentOf(gatePolicy, roster, member.key());
            if (intent != null) {
                remaining.add(pauseMemberOf(intent));
                remainingKeys.add(member.key());
            }
        }
        state.setRemaining(remaining);
        stampPlanIndexes(roundPlan, remaining);
        /*
         * 按计划步序号重排：续跑第一步应当是当前计划里排在最前、还没完成的步骤，
         * 而不是「先入队的那条」。稳定排序保证同一步上的修复 / 复检仍保持先修复后复检。
         */
        remaining.sort(Comparator.comparingInt(member -> member.getPlanIndex() == null
                ? Integer.MAX_VALUE : member.getPlanIndex()));
        Set<String> written = new LinkedHashSet<>(scope.writtenKeys());
        for (MaPauseMember member : done) {
            addKey(written, member.getRouteKey());
        }
        addKey(written, paused.getRouteKey());
        for (MaPauseMember skip : scope.skipped()) {
            addKey(written, skip.getRouteKey());
        }
        state.setWrittenKeys(written);
        // 回修计数随快照落库：续跑恢复后，到顶的闸门不会重新获得自动打回次数
        state.setGateReworks(roundPlan.reworkCounts());
        // 主纠错次数单独落库；续跑恢复后不会无限交回同一位成员
        state.setMainReworks(roundPlan.mainCorrectionCounts());
        // 缺结论重试次数随快照落库：避免每次续跑又能空转「重新检查」
        state.setGateMissingRetries(roundPlan.missingVerdictCounts());
        // 本轮开关的生效值锁定在这里：停等期间改方案配置不影响续跑行为
        state.setMaMainCorrection(roundPlan.maMainCorrectionOn());
        // 门禁声明锁定进快照：续跑按这一份恢复，不因已完成成员停用而清空
        state.setPlanGates(new ArrayList<>(roundPlan.gates() == null ? List.of() : roundPlan.gates()));
        return new MaPauseSignal(state);
    }
    /**
     * 停等快照的公共字段：方案 / 层级 / 用户原文 / 计划坐标。
     *
     * @param scope     停等边界
     * @param sessionId 会话
     * @return 已填公共字段的快照
     */
    static MaPauseSnapshot baseSnapshot(MaPauseScope scope, long sessionId) {
        MaPauseSnapshot state = new MaPauseSnapshot();
        state.setSessionId(sessionId);
        state.setMaDefId(scope.maDefId());
        state.setSchemeName(scope.schemeName());
        state.setTemplate(scope.template());
        state.setDepth(scope.depth());
        state.setParentKey(scope.parentKey());
        state.setUserText(scope.userText());
        state.setModelUser(scope.modelUser());
        state.setGateway(scope.gateway());
        state.setJudgeReasoning(scope.judgeReasoning());
        state.setDecisionBlock(scope.decisionBlock());
        // 计划 id / 版本随停等快照落库：续跑沿用同一张计划卡，不另开时间线
        state.setMaPlanId(scope.planId());
        state.setMaPlanVersion(scope.planVersion());
        // 续跑沿用同一张计划卡的多路 / 单列口径，旧等待行缺省为 false
        SchemeRoundPlanTracker currentPlan = MaRoundPlanScope.current();
        state.setMaPlanDependencyDispatch(currentPlan != null && currentPlan.plan().dependencyDispatch());
        state.setSkipped(scope.skipped());
        state.setPreWrittenKeys(scope.writtenKeys());
        return state;
    }
    /**
     * 把「停在第 index 位」打包成可恢复快照。
     *
     * <p>done 只放**已经跑完**的成员（含 seedDone），paused 单独放当前询问者；
     * writtenKeys 记录本次停等之后视为已写身份 / 路由的键，续跑时据此避免重复 begin。
     *
     * @param scope     停等边界
     * @param intents   本轮串行意图（含续跑时已跑完的前缀）
     * @param index     停在 intents 的哪一位
     * @param outcomes  与 intents 同序的已执行结果（至少到 index）
     * @param choice    模型给出的问句与选项
     * @param sessionId 会话
     * @return 控制流信号
     */
    static MaPauseSignal buildPauseSnapshot(MaPauseScope scope, List<RoutedIntent> intents, int index,
                                                    List<ChildOutcome> outcomes, AgentChoice choice,
                                                    long sessionId) {
        MaPauseSnapshot state = new MaPauseSnapshot();
        state.setSessionId(sessionId);
        state.setMaDefId(scope.maDefId());
        state.setSchemeName(scope.schemeName());
        state.setTemplate(scope.template());
        state.setDepth(scope.depth());
        state.setParentKey(scope.parentKey());
        state.setUserText(scope.userText());
        state.setModelUser(scope.modelUser());
        state.setGateway(scope.gateway());
        state.setJudgeReasoning(scope.judgeReasoning());
        state.setDecisionBlock(scope.decisionBlock());
        // 计划 id / 版本随停等快照落库：续跑沿用同一张计划卡，不另开时间线
        state.setMaPlanId(scope.planId());
        state.setMaPlanVersion(scope.planVersion());
        // 续跑沿用同一张计划卡的多路 / 单列口径，旧等待行缺省为 false
        SchemeRoundPlanTracker currentPlan = MaRoundPlanScope.current();
        state.setMaPlanDependencyDispatch(currentPlan != null && currentPlan.plan().dependencyDispatch());
        state.setSkipped(scope.skipped());
        state.setPreWrittenKeys(scope.writtenKeys());
        List<MaPauseMember> done = new ArrayList<>(scope.seedDone());
        // 前缀这一段在上一轮停等时已经写过，再次停等只作续跑摘要，不重复补事件
        state.setSeedDoneSize(done.size());
        // 本次续跑里已经完成的成员（paused 之前）也要进 done，续跑时作为前置摘要与本轮拼接稿
        for (int i = 0; i < index && i < outcomes.size(); i++) {
            done.add(pauseMemberOf(outcomes.get(i), intents.get(i)));
        }
        state.setDone(done);
        MaPauseMember paused = pauseMemberOf(outcomes.get(index), intents.get(index));
        state.setPausedMember(paused);
        state.setPausedAnswer(outcomes.get(index).turn() == null
                ? "" : outcomes.get(index).turn().getAssistantText());
        state.setChoice(choice.awaiting());
        List<MaPauseMember> remaining = new ArrayList<>();
        for (int i = index + 1; i < intents.size(); i++) {
            remaining.add(pauseMemberOf(intents.get(i)));
        }
        state.setRemaining(remaining);
        // 本次停等之后：已完成 + 当前询问者 + 已跳过 + 本次之前已写，都视为已写身份 / 路由
        Set<String> written = new LinkedHashSet<>(scope.writtenKeys());
        for (MaPauseMember member : done) {
            addKey(written, member.getRouteKey());
        }
        addKey(written, paused.getRouteKey());
        for (MaPauseMember skip : scope.skipped()) {
            addKey(written, skip.getRouteKey());
        }
        state.setWrittenKeys(written);
        return new MaPauseSignal(state);
    }
    /**
     * 已执行成员 → 停等快照成员。
     *
     * @param outcome 成员结果
     * @param intent  成员意图
     * @return 快照成员
     */
    static MaPauseMember pauseMemberOf(ChildOutcome outcome, RoutedIntent intent) {
        MaPauseMember member = pauseMemberOf(intent);
        if (outcome == null) {
            return member;
        }
        member.setAnswer(outcome.turn() == null ? null : outcome.turn().getAssistantText());
        member.setError(outcome.error());
        member.setFailed(!outcome.skipped() && outcome.turn() == null);
        member.setSkipped(outcome.skipped());
        member.setTurn(outcome.turn());
        member.setReasoning(outcome.reasoning());
        member.setWorkflow(outcome.workflow());
        member.setChildren(outcome.children());
        member.setConclusionName(outcome.conclusionName());
        member.setConclusionReasoning(outcome.conclusionReasoning());
        // 主纠错的短句与判定思考一并进快照：停等时补写事件才带得出来，刷新 / 回放不丢
        member.setMainNote(outcome.mainNote());
        return member;
    }
    /**
     * 只有路由信息的成员（未执行 / 已跳过）。
     *
     * @param intent 成员意图
     * @return 快照成员
     */
    static MaPauseMember pauseMemberOf(RoutedIntent intent) {
        MaPauseMember member = new MaPauseMember();
        ParticipantView participant = NestedAttribution.participantOf(intent, intent.candidate());
        member.setRouteKey(intent.candidate().route().getRouteKey());
        member.setParticipantId(participant.id());
        member.setParticipantName(participant.name());
        member.setParticipantKind(participant.kind());
        member.setParticipantDepth(participant.depth());
        member.setSubQuery(intent.subQuery());
        member.setReason(intent.reason());
        member.setRouteLine(intent.routeLine());
        return member;
    }
    /**
     * 供编排层为「超限已跳过」成员构造同一个快照结构。
     *
     * @param intent 已跳过成员意图
     * @return 快照成员（skipped=true，无 turn）
     */
    static MaPauseMember pauseMemberOfSkipped(RoutedIntent intent) {
        MaPauseMember member = pauseMemberOf(intent);
        member.setSkipped(true);
        member.setError(intent.routeLine());
        return member;
    }
    /**
     * 给停等成员标上原计划步序号，供续跑按计划顺序重排；不在计划里的成员跳过。
     *
     * @param roundPlan 本轮计划跟踪器
     * @param members   快照成员
     */
    static void stampPlanIndexes(SchemeRoundPlanTracker roundPlan, List<MaPauseMember> members) {
        if (members == null || members.isEmpty()) {
            return;
        }
        for (MaPauseMember member : members) {
            stampPlanIndex(roundPlan, member);
        }
    }
    /**
     * 给单个停等成员标上原计划步序号与直接依赖；找不到时保持空，老快照行为不变。
     *
     * <p>依赖必须随快照落库：续跑会用这份成员表重建计划帧，缺 dependsOn 时前端算路会
     * 从两路塌成一段主轴，交接句按「上一条消息」串到另一条线路。计划里没有这位成员
     * （老快照 / 脏数据）时保持原值，不在这里猜。
     *
     * @param roundPlan 本轮计划跟踪器
     * @param member    快照成员
     */
    static void stampPlanIndex(SchemeRoundPlanTracker roundPlan, MaPauseMember member) {
        if (roundPlan == null || member == null || member.getRouteKey() == null) {
            return;
        }
        int index = roundPlan.stepIndexOf(member.getRouteKey());
        if (index > 0) {
            member.setPlanIndex(index);
        }
        /*
         * 同一 route_key 在锁定计划里的直接前置必须原样写入快照，空依赖也写成空列表。
         * 续跑会用这份成员表重建计划帧；漏写或把空依赖当成缺字段，重放帧就会丢掉 dependsOn。
         */
        MaPlanMember planMember = roundPlan.plan().memberAt(index);
        if (planMember != null) {
            List<String> deps = planMember.dependsOn() == null ? List.of() : planMember.dependsOn();
            member.setDependsOn(new ArrayList<>(deps));
        }
    }
    /**
     * 只收非空路由键；空键不参与去重（否则所有无名成员会被当成同一位）。
     *
     * @param keys 集合
     * @param key  路由键
     */
    static void addKey(Set<String> keys, String key) {
        if (key != null && !key.isBlank()) {
            keys.add(key.trim());
        }
    }
}
