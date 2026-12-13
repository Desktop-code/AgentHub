package com.agenthub.runtime.application.router;

import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.agent.domain.model.AgentRuntimeConfig;
import com.agenthub.runtime.domain.model.EffectiveLimits;
import com.agenthub.runtime.domain.model.MaPauseMember;
import com.agenthub.runtime.domain.model.MaPauseSnapshot;
import com.agenthub.runtime.domain.model.MaPlanGate;
import com.agenthub.runtime.domain.model.MaPlanMember;
import com.agenthub.runtime.domain.model.MaRunSpec;
import com.agenthub.runtime.domain.model.MeterScope;
import com.agenthub.runtime.domain.service.TrialFailure;
import com.agenthub.runtime.domain.service.TrialProgress;
import com.agenthub.runtime.infra.agentscope.ReActTrialExecutor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 方案级「动态加人」的落定点补人。所属域：runtime（方案主补人）。
 *
 * <p>只在停等边界被调用：闸门回修到顶 / 主及时纠错到顶，且本轮计划里确实没有
 * 能继续推进的已启用候选。此时让方案主（平台协调身份）从**本方案已启用候选**里
 * 追加成员，平台只校验、不改名单；校验不过就把原因交回模型重写，重写到硬顶仍不合法
 * 则返回空，由调用方按现有路径停等。
 *
 * <p>硬边界（不靠提示词自觉）：
 * <ul>
 *   <li>模型输出加人后的整份计划；平台只校验，不把新人接到原顺序末尾，也不自己改顺序；</li>
 *   <li>已有成员必须保留且相对顺序不变，新人从「尚未上场、且不是检查 / 询问 / 委托目标」的候选里选；</li>
 *   <li>同一落定点最多补 {@value MaDynamicAddTexts#MAX_ADDITIONS_PER_POINT} 位，
 *       整轮最多 {@value MaDynamicAddTexts#MAX_ADDITIONS_PER_PLAN} 位；</li>
 *   <li>校验与开跑计划同一套：闸门必须在计划里，并排在它所检查的交付之后。不通过就把原因交回模型重写。</li>
 * </ul>
 *
 * <p>降级：没有方案主模型、没有规划 Skill、模型超时、输出不可解析、校验不过——
 * 一律返回空，不抛异常打断主链，也不静默伪造一位成员。
 *
 * <p>装配：不作为独立 Bean，由 {@link SchemePlanCoordinator#dynamicAddAdvisor} 用
 * 同一份模型出口 / 提示装配 / 校验 / Skill 构造，避免为兜底补人再开一套出站。
 */
public class MaDynamicAdd {

    private static final Logger log = LoggerFactory.getLogger(MaDynamicAdd.class);

    private static final ObjectMapper JSON = new ObjectMapper();

    private final ReActTrialExecutor react;
    private final SchemePlanPromptFactory prompts;
    private final SchemePlanValidator validator;
    private final SchemePlanSkillProvider skills;
    private final AnswerAggregator answers;

    /**
     * @param react     单轮模型调用（同一套 AgentScope 出站）
     * @param prompts   计划提示装配（补人复用候选目录与 Skill）
     * @param validator 平台计划校验（与开跑计划同一套）
     * @param skills    协调规划 Skill 正文
     * @param answers   模型解析（方案判路由 / 汇总模型优先）
     */
    public MaDynamicAdd(ReActTrialExecutor react, SchemePlanPromptFactory prompts,
                        SchemePlanValidator validator, SchemePlanSkillProvider skills,
                        AnswerAggregator answers) {
        this.react = react;
        this.prompts = prompts;
        this.validator = validator;
        this.skills = skills;
        this.answers = answers;
    }

    /**
     * 一次合法的补人结果。成员 / 闸门是**整份新版本**，可直接交给
     * {@link SchemeRoundPlanTracker#revise(List, List)}；intents 只含追加成员。
     *
     * @param members        模型给出的整份新计划（已有成员相对顺序不变，新人插在模型选定的位置）
     * @param gates          按新计划校验出来的闸门声明（回修轮次沿用旧闸门）
     * @param intents        追加成员的执行意图
     * @param addedKeys      追加成员路由键
     * @param addedTitles    追加成员展示名
     * @param noteLine       方案主短交接句
     * @param reasoning      补人模型的思考；没有时为空串
     * @param replannedRoute 模型这次给出的执行计划（补人文字与下面那一小行用它展示）
     */
    public record Revision(List<MaPlanMember> members, List<MaPlanGate> gates, List<RoutedIntent> intents,
                           List<String> addedKeys, List<String> addedTitles, String noteLine,
                           String reasoning, List<MaPlanMember> replannedRoute) {
    }

    /**
     * 在落定点尝试补人。
     *
     * @param pause     停等快照（含触发标记、已交卷成员、未满足条件）
     * @param tracker   本轮计划跟踪器（提供当前名单 / 版本 / 已补次数）
     * @param spec      方案执行来源；可空（空则不做）
     * @param runtime   本轮运行配置；可空（空则不做）
     * @param parent    编排根；可空
     * @param candidates 本方案本轮已启用候选
     * @param roster    当前名单的执行意图（按计划顺序）
     * @param userText  本轮用户原文
     * @param modelUser 已注入记忆 / 近轮的上下文；可空
     * @param userId    平台用户
     * @param sessionId 会话主键
     * @param deadlineNanos 父墙钟截止
     * @param progress  思考出口；可空
     * @param cap       平台人数上限
     * @return 补人结果；不补时为空
     */
    public Optional<Revision> attempt(MaPauseSnapshot pause, SchemeRoundPlanTracker tracker,
                                      MaRunSpec spec, AgentRuntimeConfig runtime, AgentDef parent,
                                      List<Candidate> candidates, List<RoutedIntent> roster,
                                      String userText, String modelUser, long userId, long sessionId,
                                      long deadlineNanos, TrialProgress progress, int cap) {
        String trigger = pause == null || pause.getMaDynamicAddTrigger() == null
                ? "" : pause.getMaDynamicAddTrigger().trim();
        if (tracker == null || spec == null || spec.maId() == null || runtime == null) {
            return Optional.empty();
        }
        if (!MaDynamicAddTexts.TRIGGER_GATE_EXHAUSTED.equals(trigger)
                && !MaDynamicAddTexts.TRIGGER_MAIN_EXHAUSTED.equals(trigger)) {
            return Optional.empty();
        }
        // 整轮补人次数硬顶：补过 MAX 次后不再补，按现网停等路径收口，避免无限加人
        int additions = Math.max(0, tracker.version() - 1);
        if (additions >= MaDynamicAddTexts.MAX_ADDITIONS_PER_PLAN) {
            log.info("动态加人已达整轮上限，按现有停等路径收口 planId={} additions={}",
                    tracker.planId(), additions);
            return Optional.empty();
        }
        long remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L;
        if (remainingMs <= 1_000L) {
            // 父墙钟已经不够一次补人判定：直接按停等收口，不制造超时
            return Optional.empty();
        }
        List<MaPlanMember> members = tracker.plan().members();
        Set<String> fielded = new LinkedHashSet<>();
        for (MaPlanMember member : members) {
            fielded.add(member.key().toLowerCase(Locale.ROOT));
        }
        // 可补候选：本轮已启用、尚未上场、非检查 / 询问 / 委托目标；不能用方案外的人
        List<Candidate> available = new ArrayList<>();
        for (Candidate candidate : candidates == null ? List.<Candidate>of() : candidates) {
            String key = keyOf(candidate);
            if (key.isEmpty() || fielded.contains(key.toLowerCase(Locale.ROOT))) {
                continue;
            }
            if (SchemePlanRoster.isGate(candidate) || SchemePlanRoster.isAskOnly(candidate)
                    || candidate.delegatedTarget()) {
                continue;
            }
            available.add(candidate);
        }
        if (available.isEmpty()) {
            log.info("动态加人跳过：本方案没有尚未上场的可用候选 planId={} trigger={}",
                    tracker.planId(), trigger);
            return Optional.empty();
        }
        int room = Math.min(MaDynamicAddTexts.MAX_ADDITIONS_PER_POINT, cap - members.size());
        if (room <= 0) {
            log.info("动态加人跳过：计划人数已到平台上限 planId={} members={} cap={}",
                    tracker.planId(), members.size(), cap);
            return Optional.empty();
        }
        Long modelId = answers.resolveRouterModel(parent, spec).orElse(null);
        if (modelId == null) {
            log.info("动态加人跳过：方案未配置可用的方案主模型 maId={}", spec.maId());
            return Optional.empty();
        }
        String skillText;
        try {
            skillText = skills.requireText();
        } catch (TrialFailure ex) {
            // 没有规划 Skill 就不补人：不能凭一份临时提示词改名单
            log.info("动态加人跳过：缺少协调规划 Skill maId={} reason={}", spec.maId(), ex.getMessage());
            return Optional.empty();
        }
        Set<String> doneKeys = doneKeysOf(pause, trigger);
        List<String> availableLines = new ArrayList<>(available.size());
        for (Candidate candidate : available) {
            availableLines.add("- " + keyOf(candidate) + "｜" + RouterTexts.childLabel(candidate.agent()) + "｜"
                    + MaDynamicAddTexts.clip(RouterTexts.descriptionOf(candidate.agent()), 300));
        }
        String systemPrompt = MaDynamicAddTexts.systemPrompt(
                prompts.systemPrompt(spec, runtime, available, skillText, cap), room);
        String basePayload = MaDynamicAddTexts.payload(spec, userText, members, new ArrayList<>(doneKeys),
                availableLines, trigger, pause.getMaDynamicAddReason(), tracker.version());
        long timeout = Math.min(remainingMs, MaDynamicAddTexts.ADD_TIMEOUT_CAP_MS);
        // 补人只允许 1 次 LLM 调用、不挂工具：上限写死，避免被模型带进多轮
        EffectiveLimits limits = new EffectiveLimits(timeout, 1, 12_000L, 0, 0, timeout, 1, 1, 4_000);
        MeterScope scope = MeterScope.console(spec.maId(), modelId, sessionId, userId);
        String payload = basePayload;
        List<String> lastErrors = List.of();
        for (int attempt = 0; attempt <= MaDynamicAddTexts.MAX_REVISIONS; attempt++) {
            StringBuilder thinking = new StringBuilder();
            String reply;
            try {
                /*
                 * 系统提示已在提示装配里带过平台前缀（复用方案主 ROUTER 模板），
                 * 这里不能再调 systemPromptWithPrefix，否则前缀会叠两份。
                 */
                reply = react.plan(scope, systemPrompt, payload, limits, capture(thinking));
            } catch (TrialFailure ex) {
                log.info("动态加人判定失败，按现有停等路径收口 planId={} reason={}",
                        tracker.planId(), ex.getMessage());
                return Optional.empty();
            } catch (RuntimeException ex) {
                log.warn("动态加人判定异常，按现有停等路径收口 planId={} type={}", tracker.planId(),
                        ex.getClass().getSimpleName());
                return Optional.empty();
            }
            Outcome outcome = read(reply, members, tracker.plan().gates(), available, roster, candidates, room, cap);
            if (outcome.declined()) {
                // 模型看过候选后决定不加人：按现有停等收口，不改名单
                log.info("动态加人：模型没有追加成员，按现有停等路径收口 planId={}", tracker.planId());
                return Optional.empty();
            }
            if (outcome.errors().isEmpty()) {
                List<RoutedIntent> intents = new ArrayList<>(outcome.added().size());
                List<String> titles = new ArrayList<>(outcome.added().size());
                List<String> keys = new ArrayList<>(outcome.added().size());
                int total = outcome.plan().size();
                for (MaPlanMember added : outcome.added()) {
                    Candidate candidate = candidateOf(available, added.key());
                    if (candidate == null) {
                        continue;
                    }
                    titles.add(added.title().isBlank() ? RouterTexts.childLabel(candidate.agent()) : added.title());
                    keys.add(added.key());
                    intents.add(new RoutedIntent(candidate,
                            added.task().isBlank() ? userText : added.task(), "方案主动态补人",
                            RouterTexts.serialRouteLine("动态补人 ", candidate,
                                    indexOf(outcome.plan(), added.key()), total)));
                }
                if (intents.isEmpty()) {
                    return Optional.empty();
                }
                int nextVersion = tracker.version() + 1;
                // 补人文字处展示模型这次给出的整份计划；确认前不改名单、不升版本
                log.info("动态加人通过平台校验 planId={} version={} added={} trigger={}",
                        tracker.planId(), nextVersion, keys, trigger);
                return Optional.of(new Revision(outcome.plan(), outcome.gates(), List.copyOf(intents),
                        List.copyOf(keys), List.copyOf(titles),
                        MaDynamicAddTexts.noteLine(titles, nextVersion), thinking.toString(), outcome.plan()));
            }
            lastErrors = outcome.errors();
            log.warn("动态加人输出不合法 planId={} attempt={}/{} errors={}", tracker.planId(),
                    attempt + 1, MaDynamicAddTexts.MAX_REVISIONS + 1, lastErrors);
            // 只把失败原因交回模型重写；平台不改名单、不补人、不重排
            payload = basePayload + "\n\n【上一次计划不合法，请整份重写】\n- "
                    + String.join("\n- ", lastErrors) + "\n只输出完整 JSON，不要解释。";
        }
        log.info("动态加人连续 {} 次不合法，按现有停等路径收口 planId={} errors={}",
                MaDynamicAddTexts.MAX_REVISIONS + 1, tracker.planId(), lastErrors);
        return Optional.empty();
    }

    /**
     * 一次解析结果。
     *
     * @param plan     模型给出的整份计划；不合法或决定不加人时为空
     * @param added    相对当前计划新出现的成员
     * @param gates    按新计划算出的闸门声明
     * @param errors   不合法原因；空表示可用或模型决定不加人
     * @param declined true 表示计划合法，但模型没有加人
     */
    private record Outcome(List<MaPlanMember> plan, List<MaPlanMember> added, List<MaPlanGate> gates,
                           List<String> errors, boolean declined) {

        /** @param errors 失败原因 @return 不合法结果 */
        private static Outcome invalid(List<String> errors) {
            return new Outcome(List.of(), List.of(), List.of(), errors, false);
        }

        /** @return 模型决定维持当前计划、不加人 */
        private static Outcome noAddition() {
            return new Outcome(List.of(), List.of(), List.of(), List.of(), true);
        }
    }

    /**
     * 解析模型输出的整份计划，并按开跑计划那一套做平台校验。
     *
     * <p>不把原名单前缀拼回去，也不把新人接到末尾。模型少了已有成员、对调了已有成员、
     * 或闸门没排在它所检查的交付之后，都把原因交回模型重写。
     *
     * @param raw        模型正文
     * @param members    当前计划成员
     * @param gates      当前闸门声明（回修轮次与收口方式沿用，交回目标按新计划重算）
     * @param available  可补候选
     * @param roster     当前名单的执行意图（提供原成员候选）
     * @param candidates 本方案本轮已启用候选
     * @param room       本次最多补几位
     * @param cap        平台人数上限
     * @return 解析结果
     */
    private Outcome read(String raw, List<MaPlanMember> members, List<MaPlanGate> gates,
                         List<Candidate> available, List<RoutedIntent> roster, List<Candidate> candidates,
                         int room, int cap) {
        JsonNode root = readJson(raw);
        if (root == null) {
            return Outcome.invalid(List.of("补人输出不是可解析的 JSON 对象"));
        }
        JsonNode array = root.isArray() ? root : root.path("members");
        if (!array.isArray() || array.isEmpty()) {
            return Outcome.invalid(List.of("计划不能为空，必须输出加人后的完整 members 数组"));
        }
        // 校验用候选 = 本轮已启用候选 + 原成员候选（原成员即使中途被停用也不能因此判非法）
        List<Candidate> forValidation = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Candidate candidate : candidates == null ? List.<Candidate>of() : candidates) {
            addCandidate(forValidation, seen, candidate);
        }
        for (Candidate candidate : candidatesOf(members, roster)) {
            addCandidate(forValidation, seen, candidate);
        }
        for (Candidate candidate : available == null ? List.<Candidate>of() : available) {
            addCandidate(forValidation, seen, candidate);
        }
        // 原样把模型正文交给开跑计划那套校验：不在这里改 key、task 或 dependsOn
        SchemePlanValidator.PlanResult result = validator.validate(raw, forValidation, cap);
        if (!result.ok()) {
            return Outcome.invalid(result.errors());
        }
        List<String> orderErrors = originalOrderErrors(members, result.members());
        if (!orderErrors.isEmpty()) {
            return Outcome.invalid(orderErrors);
        }
        Set<String> originalKeys = new LinkedHashSet<>();
        for (MaPlanMember member : members) {
            originalKeys.add(member.key().toLowerCase(Locale.ROOT));
        }
        List<MaPlanMember> added = new ArrayList<>();
        for (MaPlanMember member : result.members()) {
            if (!originalKeys.contains(member.key().toLowerCase(Locale.ROOT))) {
                added.add(member);
            }
        }
        if (added.isEmpty()) {
            return Outcome.noAddition();
        }
        if (added.size() > room) {
            return Outcome.invalid(List.of("本次最多补 " + room + " 位，请只挑最关键的一位"));
        }
        List<String> poolErrors = new ArrayList<>();
        for (MaPlanMember member : added) {
            if (candidateOf(available, member.key()) == null) {
                poolErrors.add("成员「" + member.key() + "」不在本次可补候选内，不能补检查 / 询问 / 委托目标或方案外的人");
            }
        }
        if (!poolErrors.isEmpty()) {
            return Outcome.invalid(poolErrors);
        }
        return new Outcome(result.members(), List.copyOf(added),
                gatesOf(result.gateReworkTargets(), gates), List.of(), false);
    }

    /**
     * 已有成员必须还在，而且相对顺序不变。新人可以插在任意位置。
     *
     * <p>这里只报错，不把人补回去、也不把顺序改回去。
     *
     * @param before 当前计划成员
     * @param after  模型给出的计划成员
     * @return 失败原因；顺序合法时为空
     */
    private static List<String> originalOrderErrors(List<MaPlanMember> before, List<MaPlanMember> after) {
        List<String> expected = new ArrayList<>();
        for (MaPlanMember member : before == null ? List.<MaPlanMember>of() : before) {
            if (member != null && member.key() != null && !member.key().isBlank()) {
                expected.add(member.key().trim().toLowerCase(Locale.ROOT));
            }
        }
        Set<String> original = new LinkedHashSet<>(expected);
        List<String> actual = new ArrayList<>();
        for (MaPlanMember member : after == null ? List.<MaPlanMember>of() : after) {
            if (member == null || member.key() == null) {
                continue;
            }
            String key = member.key().trim().toLowerCase(Locale.ROOT);
            if (original.contains(key)) {
                actual.add(key);
            }
        }
        if (actual.equals(expected)) {
            return List.of();
        }
        return List.of("已有成员必须按原来的相对顺序保留，只能把新人插进计划，不能删人，也不能对调已有成员");
    }

    /**
     * 按新计划的交回目标生成闸门声明，回修轮次与收口方式沿用旧闸门。
     *
     * <p>交回目标来自校验器，不在这里改成「原交付者」或「会写文件的人」。
     *
     * @param targets  闸门 key → 它所检查的交付者 key
     * @param previous 当前闸门声明
     * @return 新计划的闸门声明
     */
    private static List<MaPlanGate> gatesOf(Map<String, String> targets, List<MaPlanGate> previous) {
        Map<String, MaPlanGate> old = new LinkedHashMap<>();
        for (MaPlanGate gate : previous == null ? List.<MaPlanGate>of() : previous) {
            if (gate != null && gate.gateKey() != null && !gate.gateKey().isBlank()) {
                old.putIfAbsent(gate.gateKey().trim().toLowerCase(Locale.ROOT), gate);
            }
        }
        if (targets == null || targets.isEmpty()) {
            return List.of();
        }
        List<MaPlanGate> gates = new ArrayList<>();
        for (Map.Entry<String, String> entry : targets.entrySet()) {
            if (entry.getKey() == null || entry.getKey().isBlank()
                    || entry.getValue() == null || entry.getValue().isBlank()) {
                continue;
            }
            MaPlanGate before = old.get(entry.getKey().trim().toLowerCase(Locale.ROOT));
            int rounds = before == null ? SchemePlanRoster.DEFAULT_GATE_REWORK_ROUNDS : before.maxRounds();
            String exhaust = before == null ? MaPlanGate.ON_EXHAUST_STOP : before.onExhaust();
            gates.add(new MaPlanGate(entry.getKey().trim(), entry.getValue().trim(), rounds, exhaust));
        }
        return List.copyOf(gates);
    }

    /**
     * @param plan 计划成员
     * @param key  成员键
     * @return 从 1 开始的位置；找不到时为 1
     */
    private static int indexOf(List<MaPlanMember> plan, String key) {
        if (plan == null || key == null) {
            return 1;
        }
        for (int i = 0; i < plan.size(); i++) {
            MaPlanMember member = plan.get(i);
            if (member != null && key.equalsIgnoreCase(member.key())) {
                return i + 1;
            }
        }
        return 1;
    }

    /**
     * @param target 候选收集目标
     * @param seen   已收入的小写键
     * @param candidate 候选
     */
    private static void addCandidate(List<Candidate> target, Set<String> seen, Candidate candidate) {
        String key = keyOf(candidate).toLowerCase(Locale.ROOT);
        if (!key.isEmpty() && seen.add(key)) {
            target.add(candidate);
        }
    }

    /**
     * 追加成员可用性：必须是本轮可补候选里的 route_key。
     *
     * @param available 可补候选
     * @param key       追加成员键
     * @return 候选；不在可补范围内时 null
     */
    private static Candidate candidateOf(List<Candidate> available, String key) {
        if (key == null || key.isBlank()) {
            return null;
        }
        for (Candidate candidate : available) {
            if (key.trim().equalsIgnoreCase(keyOf(candidate))) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * 原成员对应的候选（用于校验时的候选集合）。
     *
     * <p>只从当前名单的执行意图里取：原成员即使本轮中途被停用，也不该因此把整份
     * 合并计划判成非法——校验器关心的是「追加的人是否合法」。
     *
     * @param members 计划成员
     * @param roster  当前名单的执行意图
     * @return 候选；找不到的成员由校验器自己按「不在候选内」报错，不在这里兜底
     */
    private static List<Candidate> candidatesOf(List<MaPlanMember> members, List<RoutedIntent> roster) {
        if (members == null || members.isEmpty() || roster == null || roster.isEmpty()) {
            return List.of();
        }
        Map<String, Candidate> byKey = new LinkedHashMap<>();
        for (RoutedIntent intent : roster) {
            if (intent == null || intent.candidate() == null) {
                continue;
            }
            String key = keyOf(intent.candidate()).toLowerCase(Locale.ROOT);
            if (!key.isEmpty()) {
                byKey.putIfAbsent(key, intent.candidate());
            }
        }
        List<Candidate> out = new ArrayList<>(members.size());
        for (MaPlanMember member : members) {
            Candidate candidate = byKey.get(member.key().toLowerCase(Locale.ROOT));
            if (candidate != null) {
                out.add(candidate);
            }
        }
        return out;
    }

    /**
     * @param pause   停等快照
     * @param trigger 触发类型
     * @return 视为已交卷的成员键：快照 done + 主纠错触发时刚被交回的那位
     */
    private static Set<String> doneKeysOf(MaPauseSnapshot pause, String trigger) {
        Set<String> keys = new LinkedHashSet<>();
        for (MaPauseMember member : pause.getDone()) {
            if (member != null && member.getRouteKey() != null && !member.getRouteKey().isBlank()) {
                keys.add(member.getRouteKey().trim());
            }
        }
        // 主纠错触发时停等的是刚被交回的那位：它已上过场，不能当成「还能继续补课」的人
        if (MaDynamicAddTexts.TRIGGER_MAIN_EXHAUSTED.equals(trigger) && !pause.pausedKey().isEmpty()) {
            keys.add(pause.pausedKey());
        }
        return keys;
    }

    /**
     * 读 JSON：模型偶尔包 Markdown 围栏，先剥掉再读。
     *
     * @param raw 模型正文
     * @return 根节点；不可解析时 null
     */
    private static JsonNode readJson(String raw) {
        String text = raw == null ? "" : raw.trim();
        if (text.startsWith("```")) {
            int firstLine = text.indexOf('\n');
            int lastFence = text.lastIndexOf("```");
            if (firstLine >= 0 && lastFence > firstLine) {
                text = text.substring(firstLine + 1, lastFence).trim();
            }
        }
        if (text.isEmpty()) {
            return null;
        }
        try {
            JsonNode root = JSON.readTree(text);
            return root == null || (!root.isObject() && !root.isArray()) ? null : root;
        } catch (Exception ex) {
            return null;
        }
    }

    /**
     * @param candidate 候选
     * @return 去空白后的 route_key；缺失时为空串
     */
    private static String keyOf(Candidate candidate) {
        if (candidate == null || candidate.route() == null || candidate.route().getRouteKey() == null) {
            return "";
        }
        return candidate.route().getRouteKey().trim();
    }

    /**
     * 只收思考的出口：补人正文是机器 JSON，不能流进对话；工具 / 路由也不该产生。
     *
     * @param thinking 思考收集目标
     * @return 只抄思考的进度出口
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
}
