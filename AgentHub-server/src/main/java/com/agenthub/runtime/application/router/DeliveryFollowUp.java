package com.agenthub.runtime.application.router;

import com.agenthub.runtime.domain.model.AgentChoice;
import com.agenthub.runtime.domain.model.GeneratedFile;
import com.agenthub.runtime.domain.model.MaGateResult;
import com.agenthub.runtime.domain.model.MaPauseMember;
import com.agenthub.runtime.domain.model.MaPauseSnapshot;
import com.agenthub.runtime.domain.model.MaPlanGate;
import com.agenthub.runtime.domain.model.MaPlanMember;
import com.agenthub.runtime.domain.model.TrialTurn;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 用户只选定交付方式之后，这一轮该怎么继续。所属域：runtime 的 application（MA 专用）。
 *
 * <p>这次选择不是材料本身，也不是用户承诺下一条自己贴正文。平台不因此停等，
 * 也不把问句和选项文案拼回去让同一位立刻重跑。
 * 检查这次已经记下结构化不通过（带未满足条件）时，按原有闸门策略交回修复，
 * 或在回修到顶、缺结论时仍停等；不因为交付里有一段自述就改去重跑同一位。
 * 这次还没有结构化不通过时，用本轮已经交付的正文继续原来的检查；没有正文也继续给出结论，不停等用户再贴。
 * 回修到顶、缺结论这些原有停等仍然停，不因为取消「等用户贴正文」被拆掉。
 *
 * <p>不按会话、成员名或选项文案分支。老快照没有这次上场的结构化结论时，不把上一步的缺口当成这次的不通过。
 */
public final class DeliveryFollowUp {

    private DeliveryFollowUp() {
    }

    /** 选定交付方式之后的续跑动作。 */
    public enum Kind {
        /** 这次已记下结构化不通过：按原有闸门回修交回交付者 */
        REWORK,
        /** 用本轮已有交付继续原来的检查，模型输入不带刚才的问句和选项 */
        CONTINUE,
        /** 结构化已经通过，且后面还有成员：检查不再重跑 */
        SKIP_GATE,
        /** 结构化已经通过，后面没有成员：本轮可以收束 */
        FINISH,
        /** 回修到顶或结论不完整：沿用原有停等，不等用户贴正文 */
        PAUSE,
        /** 到顶卡已经用过：按当前结论收束，不再出同一张卡 */
        CONCLUDE,
        /** 声明了要交回，但交付者或闸门已经不在方案里 */
        ERROR
    }

    /**
     * 一次续跑该怎么改队列。
     *
     * @param kind         动作
     * @param intents      替换后的执行队列；CONTINUE / PAUSE / CONCLUDE / FINISH / ERROR 时为空
     * @param sources      与 intents 同序的步骤元数据
     * @param modelText    CONTINUE 时送给检查的输入；其它动作为空
     * @param gateKey      要交回的闸门路由键
     * @param pauseChoice  PAUSE 时的平台选项
     * @param note         收束说明或失败原因
     */
    public record ResumePlan(Kind kind, List<RoutedIntent> intents, List<MaPauseMember> sources,
                             String modelText, String gateKey, AgentChoice pauseChoice, String note) {

        /**
         * @param kind        动作
         * @param intents     替换队列
         * @param sources     步骤元数据
         * @param modelText   检查输入
         * @param gateKey     闸门键
         * @param pauseChoice 停等选项
         * @param note        说明
         */
        public ResumePlan {
            intents = intents == null ? List.of() : List.copyOf(intents);
            sources = sources == null ? List.of() : List.copyOf(sources);
            modelText = modelText == null ? "" : modelText;
            gateKey = gateKey == null ? "" : gateKey;
            note = note == null ? "" : note;
        }
    }

    /**
     * 把原有闸门停等写回快照。到顶仍打动态补人标记，不等用户本人贴正文。
     *
     * @param state  当前停等快照
     * @param follow 续跑计划；只处理 PAUSE / CONCLUDE
     */
    public static void applyGatePause(MaPauseSnapshot state, ResumePlan follow) {
        if (state == null || follow == null) {
            return;
        }
        state.setUseRoundDelivery(false);
        if (follow.kind() == Kind.PAUSE) {
            if (follow.pauseChoice() != null) {
                state.setChoice(follow.pauseChoice().awaiting());
            }
            if (MaDynamicAddTexts.TRIGGER_GATE_EXHAUSTED_NOTE.equals(follow.note())) {
                state.setMaDynamicAddTrigger(MaDynamicAddTexts.TRIGGER_GATE_EXHAUSTED);
                state.setMaDynamicAddReason(follow.note());
            }
            return;
        }
        if (follow.kind() == Kind.CONCLUDE) {
            state.setGateCapConsumed(true);
            state.setGateConclusion(follow.note());
            state.setChoice(null);
            state.setMaDynamicAddTrigger(MaDynamicAddTexts.TRIGGER_GATE_EXHAUSTED);
            state.setMaDynamicAddReason(follow.note());
        }
    }

    /**
     * 根据这次上场已经记下的结构化结论和本轮交付，决定续跑动作。
     *
     * @param state    停等快照；可空
     * @param policy   已锁定的闸门策略；没有计划时为空
     * @param roundPlan 本轮计划；没有时为空
     * @param byKey    当前候选；用于跳过已经答过的询问型成员
     * @param intents  原续跑队列（第一位通常是被问的那位）
     * @param sources  与 intents 同序的步骤来源
     * @return 续跑计划；不可能是 null
     */
    public static ResumePlan plan(MaPauseSnapshot state, GateReworkPolicy policy,
                                  SchemeRoundPlanTracker roundPlan, Map<String, Candidate> byKey,
                                  List<RoutedIntent> intents, List<MaPauseMember> sources) {
        MaPauseMember paused = state == null ? null : state.getPausedMember();
        String task = taskOf(state, paused);
        MaGateResult recorded = recordedOf(paused);
        String gateKey = paused == null || paused.getRouteKey() == null ? "" : paused.getRouteKey().trim();
        MaPlanGate gate = policy == null ? null : policy.gateOf(gateKey);
        String delivererKey = gate == null || gate.reworkToKey() == null ? "" : gate.reworkToKey().trim();
        Body delivery = bodyOf(state == null ? List.of() : state.getDone(), delivererKey);
        if (gate != null && recorded != null && recorded.usable()) {
            int reworks = roundPlan == null ? 0 : roundPlan.reworkCount(gateKey);
            int missing = roundPlan == null ? 0 : roundPlan.missingVerdictCount(gateKey);
            boolean capUsed = roundPlan != null && roundPlan.capRechecked(gateKey);
            GateReworkPolicy.Decision decision = policy.decide(gateKey, recorded, reworks, missing, capUsed);
            /*
             * 结构化不通过且列出了未满足条件：按闸门策略交回，不看正文是否非空。
             * 一段修复自述也算非空，但不能因此把同一位检查立刻重跑、再问一遍交付方式。
             * 已有正文会作为上一版交给修复的成员，不拿去当「用户又贴了一份」。
             */
            if (decision.action() == GateReworkPolicy.Action.REWORK && recorded.failedWithUnmet()) {
                return rework(policy, roundPlan, byKey, state.getDone(), intents, sources, gateKey,
                        delivererKey, recorded, delivery, paused);
            }
            if (decision.action() == GateReworkPolicy.Action.PASS) {
                return skipGate(intents, sources);
            }
            if (decision.action() == GateReworkPolicy.Action.CONCLUDE) {
                return new ResumePlan(Kind.CONCLUDE, List.of(), List.of(), "", gateKey, null, decision.note());
            }
            if (decision.action() == GateReworkPolicy.Action.PAUSE) {
                AgentChoice choice = decision.choice() != null
                        ? decision.choice() : GateReworkPolicy.missingChoice(missing);
                return new ResumePlan(Kind.PAUSE, List.of(), List.of(), "", gateKey, choice, decision.note());
            }
        }
        // 还没有结构化不通过：有交付就用交付继续检查；没有就让检查按空交付给出结论，不问用户再贴
        String label = labelOf(policy == null ? null : policy.intentOf(delivererKey));
        String modelText = GateReworkTexts.continueWithDelivered(task, delivery.text(), label, delivery.files());
        return new ResumePlan(Kind.CONTINUE, List.of(), List.of(), modelText, gateKey, null, "");
    }

    /**
     * 这次上场若记下了可用的结构化结论，就原样读出来。
     *
     * <p>不读步骤上沿用的旧 unmet，也不从正文里猜。老快照没有这个字段时返回 null。
     *
     * @param paused 被问的那位；可空
     * @return 结构化结论；这次没记时为 null
     */
    static MaGateResult recordedOf(MaPauseMember paused) {
        if (paused == null || paused.getRecordedVerdict() == null || paused.getRecordedVerdict().isBlank()) {
            return null;
        }
        return new MaGateResult(paused.getRecordedVerdict(), paused.getRecordedUnmet(), paused.getRecordedReason());
    }

    /**
     * 组装交回修复的队列：交付者在前，同一道检查的复检在后，中间仍按当前计划。
     *
     * @param policy       闸门策略
     * @param roundPlan    本轮计划；没有时退回「修复 + 复检」两步
     * @param byKey        当前候选
     * @param intents      原队列
     * @param sources      原步骤来源
     * @param gateKey      闸门键
     * @param delivererKey 交付者键
     * @param recorded     这次的不通过结论
     * @param delivery     交付者本轮正文；交回时作为上一版，避免整份重写
     * @param paused       检查这次的正文
     * @return 回修计划；定位不到交付者或闸门时为 ERROR
     */
    private static ResumePlan rework(GateReworkPolicy policy, SchemeRoundPlanTracker roundPlan,
                                    Map<String, Candidate> byKey, List<MaPauseMember> done,
                                    List<RoutedIntent> intents, List<MaPauseMember> sources, String gateKey,
                                    String delivererKey, MaGateResult recorded, Body delivery,
                                    MaPauseMember paused) {
        RoutedIntent deliverer = policy.intentOf(delivererKey);
        RoutedIntent gate = policy.intentOf(gateKey);
        if (deliverer == null || gate == null) {
            String missing = deliverer == null ? "计划里没有可交回的交付者" : "闸门已不在方案里";
            return new ResumePlan(Kind.ERROR, List.of(), List.of(), "", gateKey, null,
                    "检查不通过，但" + missing);
        }
        // 已经答过的询问不再问第二遍；交付者和这次的检查不在这张跳过表里
        Set<String> skip = answeredAskOnly(done, byKey);
        List<MaPlanMember> order = roundPlan == null || roundPlan.plan() == null
                ? List.of()
                : PlanReworkReplay.order(roundPlan.plan().members(), delivererKey, gateKey, skip);
        List<RoutedIntent> nextIntents = new ArrayList<>();
        List<MaPauseMember> nextSources = new ArrayList<>();
        String gateText = gateTextOf(paused);
        List<String> unmet = recorded.unmet();
        if (order.isEmpty()) {
            addReworkStep(nextIntents, nextSources, deliverer, delivererKey, gateKey, unmet, delivery.text());
            addRecheckStep(nextIntents, nextSources, gate, gateKey, delivererKey, unmet, gateText);
        } else {
            for (MaPlanMember member : order) {
                if (member == null || member.key() == null) {
                    continue;
                }
                if (member.key().equals(delivererKey)) {
                    addReworkStep(nextIntents, nextSources, deliverer, delivererKey, gateKey, unmet, delivery.text());
                    continue;
                }
                if (member.key().equals(gateKey)) {
                    addRecheckStep(nextIntents, nextSources, gate, gateKey, delivererKey, unmet, gateText);
                    continue;
                }
                RoutedIntent intent = policy.intentOf(member.key());
                if (intent == null) {
                    continue;
                }
                nextIntents.add(intent);
                nextSources.add(normalSource());
            }
        }
        appendLeftovers(nextIntents, nextSources, intents, sources, gateKey, skip);
        if (nextIntents.isEmpty()) {
            return new ResumePlan(Kind.ERROR, List.of(), List.of(), "", gateKey, null,
                    "检查不通过，但没有可交回的步骤");
        }
        return new ResumePlan(Kind.REWORK, nextIntents, nextSources, "", gateKey, null, "");
    }

    /**
     * 已经交卷的询问型成员不再问第二遍。普通成员是否重跑仍由计划回放决定。
     *
     * @param done  已完成成员；可空
     * @param byKey 当前候选；可空
     * @return 要跳过的路由键
     */
    private static Set<String> answeredAskOnly(List<MaPauseMember> done, Map<String, Candidate> byKey) {
        Set<String> skip = new LinkedHashSet<>();
        if (done == null || byKey == null) {
            return skip;
        }
        for (MaPauseMember member : done) {
            if (member == null || member.getRouteKey() == null || member.getRouteKey().isBlank()) {
                continue;
            }
            Candidate candidate = byKey.get(member.getRouteKey().trim());
            if (candidate != null && SchemePlanRoster.isAskOnly(candidate)) {
                skip.add(member.getRouteKey().trim());
            }
        }
        return skip;
    }

    /**
     * 通过之后不再重跑检查。后面还有人就只跑剩下的；没有人就收束本轮。
     *
     * @param intents 原队列
     * @param sources 原步骤来源
     * @return 跳过检查或收束
     */
    private static ResumePlan skipGate(List<RoutedIntent> intents, List<MaPauseMember> sources) {
        List<RoutedIntent> rest = new ArrayList<>();
        List<MaPauseMember> restSources = new ArrayList<>();
        if (intents != null && intents.size() > 1) {
            rest.addAll(intents.subList(1, intents.size()));
            if (sources != null && sources.size() > 1) {
                restSources.addAll(sources.subList(1, Math.min(sources.size(), intents.size())));
            }
        }
        while (restSources.size() < rest.size()) {
            restSources.add(null);
        }
        if (rest.isEmpty()) {
            return new ResumePlan(Kind.FINISH, List.of(), List.of(), "", "", null, "");
        }
        return new ResumePlan(Kind.SKIP_GATE, rest, restSources, "", "", null, "");
    }

    /**
     * 计划回放没覆盖到、且不是这次检查的成员，仍排在复检之后。
     *
     * @param nextIntents 已组装的回修队列
     * @param nextSources 对应步骤
     * @param intents     原队列
     * @param sources     原步骤来源
     * @param gateKey     这次的检查
     * @param skip        已答过的询问
     */
    private static void appendLeftovers(List<RoutedIntent> nextIntents, List<MaPauseMember> nextSources,
                                       List<RoutedIntent> intents, List<MaPauseMember> sources,
                                       String gateKey, Set<String> skip) {
        Set<String> have = new LinkedHashSet<>();
        for (RoutedIntent intent : nextIntents) {
            String key = routeKey(intent);
            if (!key.isEmpty()) {
                have.add(key);
            }
        }
        if (intents == null) {
            return;
        }
        for (int i = 0; i < intents.size(); i++) {
            RoutedIntent intent = intents.get(i);
            String key = routeKey(intent);
            if (key.isEmpty() || have.contains(key) || key.equals(gateKey) || skip.contains(key)) {
                continue;
            }
            nextIntents.add(intent);
            MaPauseMember source = sources != null && i < sources.size() ? sources.get(i) : null;
            nextSources.add(source);
            have.add(key);
        }
    }

    private static void addReworkStep(List<RoutedIntent> intents, List<MaPauseMember> sources,
                                     RoutedIntent deliverer, String delivererKey, String gateKey,
                                     List<String> unmet, String previous) {
        intents.add(new RoutedIntent(deliverer.candidate(), deliverer.subQuery(), deliverer.reason(),
                GateReworkTexts.reworkLine(labelOf(deliverer)), deliverer.continuesPrevious()));
        sources.add(stepSource("REWORK", gateKey, delivererKey, unmet, previous));
    }

    private static void addRecheckStep(List<RoutedIntent> intents, List<MaPauseMember> sources,
                                      RoutedIntent gate, String gateKey, String delivererKey,
                                      List<String> unmet, String previous) {
        intents.add(new RoutedIntent(gate.candidate(), gate.subQuery(), gate.reason(),
                GateReworkTexts.recheckLine(labelOf(gate)), gate.continuesPrevious()));
        sources.add(stepSource("RECHECK", gateKey, delivererKey, unmet, previous));
    }

    private static MaPauseMember normalSource() {
        return stepSource("NORMAL", "", "", List.of(), "");
    }

    private static MaPauseMember stepSource(String kind, String gateKey, String delivererKey,
                                           List<String> unmet, String previous) {
        MaPauseMember member = new MaPauseMember();
        member.setStepKind(kind);
        member.setGateKey(gateKey);
        member.setDelivererKey(delivererKey);
        member.setUnmet(unmet == null ? new ArrayList<>() : new ArrayList<>(unmet));
        member.setPreviousGateText(previous == null ? "" : previous);
        return member;
    }

    /**
     * 本轮交付者的正文和产物。没有指定交付者时，取已完成成员里最后一份非空交付。
     *
     * @param done         已完成成员
     * @param delivererKey 交付者路由键；可空
     * @return 正文与文件名；没有时正文为空
     */
    static Body bodyOf(List<MaPauseMember> done, String delivererKey) {
        if (done == null || done.isEmpty()) {
            return Body.EMPTY;
        }
        String wanted = delivererKey == null ? "" : delivererKey.trim();
        Body found = Body.EMPTY;
        for (MaPauseMember member : done) {
            if (member == null) {
                continue;
            }
            String key = member.getRouteKey() == null ? "" : member.getRouteKey().trim();
            if (!wanted.isEmpty() && !wanted.equals(key)) {
                continue;
            }
            Body one = bodyOf(member);
            if (one.verifiable() || wanted.isEmpty()) {
                found = one.verifiable() ? one : found;
            }
            if (!wanted.isEmpty()) {
                found = one;
            }
        }
        return found;
    }

    private static Body bodyOf(MaPauseMember member) {
        String text = member.getAnswer() == null ? "" : member.getAnswer().trim();
        TrialTurn turn = member.getTurn();
        if (text.isEmpty() && turn != null && turn.getAssistantText() != null) {
            text = turn.getAssistantText().trim();
        }
        List<String> files = new ArrayList<>();
        if (turn != null && turn.getFiles() != null) {
            for (GeneratedFile file : turn.getFiles()) {
                if (file != null && file.fileName() != null && !file.fileName().isBlank()) {
                    files.add(file.fileName().trim());
                }
            }
        }
        return new Body(text, List.copyOf(files));
    }

    private static String gateTextOf(MaPauseMember paused) {
        if (paused == null) {
            return "";
        }
        if (paused.getAnswer() != null && !paused.getAnswer().isBlank()) {
            return paused.getAnswer().trim();
        }
        TrialTurn turn = paused.getTurn();
        if (turn == null) {
            return "";
        }
        if (turn.getMemberConclusion() != null && !turn.getMemberConclusion().isBlank()) {
            return turn.getMemberConclusion().trim();
        }
        return turn.getAssistantText() == null ? "" : turn.getAssistantText().trim();
    }

    private static String taskOf(MaPauseSnapshot state, MaPauseMember paused) {
        if (paused != null && paused.getSubQuery() != null && !paused.getSubQuery().isBlank()) {
            return paused.getSubQuery().trim();
        }
        if (state != null && state.getUserText() != null) {
            return state.getUserText().trim();
        }
        return "";
    }

    private static String labelOf(RoutedIntent intent) {
        if (intent == null || intent.candidate() == null || intent.candidate().agent() == null) {
            return "";
        }
        return RouterTexts.childLabel(intent.candidate().agent());
    }

    private static String routeKey(RoutedIntent intent) {
        if (intent == null || intent.candidate() == null || intent.candidate().route() == null
                || intent.candidate().route().getRouteKey() == null) {
            return "";
        }
        return intent.candidate().route().getRouteKey().trim();
    }

    /**
     * 一份交付的正文和产物名。
     *
     * @param text  成文结论；可空
     * @param files 产物文件名
     */
    record Body(String text, List<String> files) {

        static final Body EMPTY = new Body("", List.of());

        Body {
            text = text == null ? "" : text;
            files = files == null ? List.of() : List.copyOf(files);
        }

        /**
         * @return true 表示有成文结论或产物，检查能直接核对
         */
        boolean verifiable() {
            return !text.isBlank() || !files.isEmpty();
        }
    }
}
