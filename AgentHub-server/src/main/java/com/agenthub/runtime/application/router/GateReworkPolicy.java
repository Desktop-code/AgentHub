package com.agenthub.runtime.application.router;

import com.agenthub.runtime.domain.model.AgentChoice;
import com.agenthub.runtime.domain.model.MaGateResult;
import com.agenthub.runtime.domain.model.MaPlanGate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 检查不通过后的有界回修策略。所属域：runtime 的 application（MA 专用）。
 *
 * <p>只做三件事：把平台读到的 {@link MaGateResult} 翻成「通过 / 打回 / 停等」；
 * 按闸门声明找到回修对象；生成停等问用户的选项。不做路由判定、不临时选人、
 * 不让方案主读检查正文后再决定。
 *
 * <p>闸门声明来自计划校验（优先交回闸门 {@code dependsOn} 里的交付者）或
 * {@link SchemePlanRoster#gatesOf(List)}（旧方案按闸门前最近一位交付者）。
 * 回修上限用 {@link MaPlanGate#maxRounds()}，不会临时换人。
 *
 * <p>缺结论停等另有「重新检查」次数上限：到顶后不再只剩一条会空转的「重新检查」，
 * 选项改为补充要求或先停住；「先停在这里」与停用意向的自填答复由续跑入口识别后真正收口。
 */
public final class GateReworkPolicy {

    /** 同一处缺结论允许「重新检查」的次数；到顶后不再只靠重检空转。 */
    public static final int DEFAULT_MISSING_RETRIES = 2;

    /** 平台缺结论停等：重新检查 */
    public static final String OPTION_RETRY = "retry";
    /** 平台缺结论 / 到顶停等：先停在这里 */
    public static final String OPTION_HOLD = "hold";
    /** 到顶后让用户补充要求 */
    public static final String OPTION_ADJUST = "adjust";

    private final List<MaPlanGate> gates;
    private final List<RoutedIntent> roster;
    private final Map<String, RoutedIntent> byKey;

    private GateReworkPolicy(List<MaPlanGate> gates, List<RoutedIntent> roster,
                             Map<String, RoutedIntent> byKey) {
        this.gates = gates;
        this.roster = roster;
        this.byKey = byKey;
    }

    /**
     * 按完整名单（含已完成成员）构造策略。顺序必须与计划成员一致。
     *
     * @param roster 完整名单；可空
     * @return 策略；没有闸门时 {@link #hasGates()} 为 false
     */
    public static GateReworkPolicy of(List<RoutedIntent> roster) {
        List<RoutedIntent> safe = roster == null ? List.of() : new ArrayList<>(roster);
        Map<String, RoutedIntent> map = new LinkedHashMap<>();
        for (RoutedIntent intent : safe) {
            String key = keyOf(intent);
            if (!key.isEmpty()) {
                map.putIfAbsent(key, intent);
            }
        }
        return new GateReworkPolicy(SchemePlanRoster.gatesOf(safe), safe, map);
    }

    /**
     * 按停等快照里已锁定的闸门声明构造策略，不再从当前候选重算。
     *
     * <p>与 {@link SchemeRoundPlanTracker} 必须共用同一份声明，避免「计划有闸门、策略空表」
     * 或反过来导致假通过 / 含糊失败。
     *
     * @param gates  已锁定声明；可空
     * @param roster 当前可定位的成员池（已完成 + 待跑）；用于 intentOf
     * @return 策略
     */
    public static GateReworkPolicy ofLocked(List<MaPlanGate> gates, List<RoutedIntent> roster) {
        List<RoutedIntent> safe = roster == null ? List.of() : new ArrayList<>(roster);
        Map<String, RoutedIntent> map = new LinkedHashMap<>();
        for (RoutedIntent intent : safe) {
            String key = keyOf(intent);
            if (!key.isEmpty()) {
                map.putIfAbsent(key, intent);
            }
        }
        List<MaPlanGate> locked = gates == null ? List.of() : List.copyOf(gates);
        return new GateReworkPolicy(locked, safe, map);
    }

    /**
     * @return true 表示本轮至少一个可回修闸门
     */
    public boolean hasGates() {
        return !gates.isEmpty();
    }

    /**
     * @return 闸门声明；没有时为空列表
     */
    public List<MaPlanGate> gates() {
        return gates;
    }

    /**
     * @param key 闸门路由键
     * @return 声明；没有时 null
     */
    public MaPlanGate gateOf(String key) {
        if (key == null || key.isBlank()) {
            return null;
        }
        for (MaPlanGate gate : gates) {
            if (key.trim().equalsIgnoreCase(gate.gateKey())) {
                return gate;
            }
        }
        return null;
    }

    /**
     * @param intent 执行意图
     * @return true 表示这位成员是声明里的闸门
     */
    public boolean isGate(RoutedIntent intent) {
        return gateOf(keyOf(intent)) != null;
    }

    /**
     * @param key 路由键
     * @return 该成员的执行意图；不在名单里时 null
     */
    public RoutedIntent intentOf(String key) {
        return key == null ? null : byKey.get(key.trim());
    }

    /**
     * @return 完整名单（顺序即计划顺序）
     */
    public List<RoutedIntent> roster() {
        return roster;
    }

    /**
     * 把一次闸门结论翻成可执行动作。平台直接读结构化结果，不解析正文。
     *
     * @param gateKey         闸门路由键
     * @param result          本次闸门结论；没有调用工具时为空
     * @param reworkCount     该闸门已经发生的回修轮次
     * @param missingRetries  同一处缺结论已经「重新检查」过的次数
     * @return 动作；闸门不存在时按通过处理（没有闸门就没有回修）
     */
    public Decision decide(String gateKey, MaGateResult result, int reworkCount, int missingRetries) {
        return decide(gateKey, result, reworkCount, missingRetries, false);
    }

    /**
     * 把一次闸门结论翻成可执行动作；额外认「到顶卡是否已经用过」。
     *
     * <p>到顶卡是同一闸门的最后一次选择机会：用户已经在上面点过「让检查再判一次」后，
     * 这次复检仍不通过时不能再弹同一张卡。已用过的到顶卡按当前结论收束；
     * 若本轮计划还漏着已启用的交付候选，调用方会先尝试动态补人（提议仍要确认）。
     *
     * @param gateKey           闸门路由键
     * @param result            本次闸门结论；没有调用工具时为空
     * @param reworkCount       该闸门已经发生的回修轮次
     * @param missingRetries    同一处缺结论已经「重新检查」过的次数
     * @param capRecheckUsed    true 表示这张到顶卡已经用过「再判一次」
     * @return 动作；闸门不存在时按通过处理
     */
    public Decision decide(String gateKey, MaGateResult result, int reworkCount, int missingRetries,
                           boolean capRecheckUsed) {
        MaPlanGate gate = gateOf(gateKey);
        if (gate == null) {
            // 没有声明就没有回修：保持既有「正常跑完」语义，不把普通成员误当闸门
            return Decision.pass();
        }
        if (result == null || !result.usable()) {
            // 只开口、没给结构化结果：不能当成通过，也不能擅自派回；先停等补结果
            return Decision.pause(missingChoice(missingRetries), "检查未给出结构化结论");
        }
        if (!result.hasReason()) {
            // 通过 / 不通过 / 需用户都要有原因；没有就按缺结论停等，不从正文补
            return Decision.pause(missingChoice(missingRetries), "检查结论缺少原因");
        }
        if (result.passed()) {
            return Decision.pass();
        }
        if (result.needsUser()) {
            /*
             * 需用户确认必须另有问题和选项（agenthub_choice）。这里不编造按钮。
             * 执行层看到这个标记：已有合法选项就用那一套，没有就改走缺结论停等。
             */
            return Decision.pause(null, "NEED_USER");
        }
        if (result.failedWithUnmet()) {
            int limit = gate.maxRounds();
            if (reworkCount >= limit) {
                if (capRecheckUsed) {
                    // 到顶卡只能用一次：已经再判过仍不通过，按当前结论收束，不再出选择卡
                    return Decision.conclude(exhaustedChoice(reworkCount, limit),
                            "回修到顶后已再判一次仍未通过，按当前结论收束");
                }
                return Decision.pause(exhaustedChoice(reworkCount, limit),
                        MaDynamicAddTexts.TRIGGER_GATE_EXHAUSTED_NOTE);
            }
            return Decision.rework();
        }
        // FAIL 却没有未满足条件：无缺口可补，先停等让检查补一份可执行结论
        return Decision.pause(missingChoice(missingRetries), "检查结论缺少未满足条件");
    }

    /**
     * 兼容旧调用：缺结论重试次数按 0 处理。
     *
     * @param gateKey     闸门路由键
     * @param result      结论
     * @param reworkCount 回修轮次
     * @return 动作
     */
    public Decision decide(String gateKey, MaGateResult result, int reworkCount) {
        return decide(gateKey, result, reworkCount, 0);
    }

    /**
     * 当前停等是否带「先停在这里」：平台缺结论 / 到顶后的收口选项。
     *
     * @param choice 停等选项；可空
     * @return true 表示用户点 hold 或说停用意向时应真正停住，不能续跑模型
     */
    public static boolean isHoldCapable(AgentChoice choice) {
        return choice != null && choice.find(OPTION_HOLD).isPresent();
    }

    /**
     * 用户这一次是否应真正停住（点「先停在这里」或自填停用意向）。
     *
     * @param choice    当前停等选项
     * @param optionId  点选 id；自填时可为空
     * @param replyText 自填原文；点选时可为空
     * @return true 表示不要再调模型、不要开下一位
     */
    public static boolean shouldStopWait(AgentChoice choice, String optionId, String replyText) {
        if (!isHoldCapable(choice)) {
            return false;
        }
        if (OPTION_HOLD.equalsIgnoreCase(trim(optionId))) {
            return true;
        }
        // 自填「不做了 / 就这样吧」：与点 hold 同口径，避免把收口话当成点评的续跑输入
        return isStopIntent(replyText);
    }

    /**
     * 用户是否点了「让检查重新检查」（或到顶后的再判一次）。
     *
     * @param choice    当前停等选项
     * @param optionId  点选 id
     * @param replyText 展示文案；可空
     * @return true 表示应按缺结论重检续跑，并累加重试次数
     */
    public static boolean isRetryOption(AgentChoice choice, String optionId, String replyText) {
        String id = trim(optionId);
        if (OPTION_RETRY.equalsIgnoreCase(id) || "recheck".equalsIgnoreCase(id)) {
            return true;
        }
        if (choice != null) {
            if (choice.find(OPTION_RETRY).isPresent() && labelOf(choice, OPTION_RETRY).equals(trim(replyText))) {
                return true;
            }
            if (choice.find("recheck").isPresent() && labelOf(choice, "recheck").equals(trim(replyText))) {
                return true;
            }
        }
        String text = trim(replyText);
        return text.contains("重新检查") || text.contains("再判一次") || text.contains("重新判定");
    }

    /**
     * 自填原文是否表达「先停住 / 不做了」。
     *
     * @param text 用户原文；可空
     * @return true 表示停用意向
     */
    public static boolean isStopIntent(String text) {
        String normalized = trim(text).toLowerCase(Locale.ROOT);
        if (normalized.isEmpty()) {
            return false;
        }
        return normalized.contains("不做了")
                || normalized.contains("就这样")
                || normalized.contains("先停")
                || normalized.contains("停在这里")
                || normalized.contains("停止")
                || normalized.contains("别跑了")
                || normalized.contains("取消")
                || normalized.equals("算了")
                || normalized.equals("不弄了");
    }

    /**
     * 停等问用户：检查只开口、没有给出结构化结论。
     *
     * @param missingRetries 已经重新检查过的次数
     * @return 可点选项；到顶后不再只剩会空转的「重新检查」
     */
    static AgentChoice missingChoice(int missingRetries) {
        if (missingRetries >= DEFAULT_MISSING_RETRIES) {
            return AgentChoice.of("检查多次仍未给出可执行的验收结论，请补充要求或先停在这里。", List.of(
                    new AgentChoice.Option(OPTION_ADJUST, "我补充要求后再判"),
                    new AgentChoice.Option(OPTION_HOLD, "先停在这里")));
        }
        return AgentChoice.of("检查没有给出可执行的验收结论，是否让它重新检查？", List.of(
                new AgentChoice.Option(OPTION_RETRY, "让检查重新检查"),
                new AgentChoice.Option(OPTION_HOLD, "先停在这里")));
    }

    /**
     * 停等问用户：回修到顶仍不通过。
     *
     * @param reworkCount 已回修轮次
     * @param limit       上限
     * @return 两个都能继续的选项
     */
    private static AgentChoice exhaustedChoice(int reworkCount, int limit) {
        return AgentChoice.of("已交回 " + Math.max(1, reworkCount) + " 次（上限 " + Math.max(1, limit)
                + " 次）仍未通过，是否让检查再判一次？", List.of(
                new AgentChoice.Option("recheck", "让检查再判一次"),
                new AgentChoice.Option(OPTION_ADJUST, "我补充要求后再判")));
    }

    /**
     * @param intent 执行意图
     * @return 去空白后的路由键；缺失时为空串
     */
    private static String keyOf(RoutedIntent intent) {
        if (intent == null || intent.candidate() == null || intent.candidate().route() == null
                || intent.candidate().route().getRouteKey() == null) {
            return "";
        }
        return intent.candidate().route().getRouteKey().trim();
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    private static String labelOf(AgentChoice choice, String optionId) {
        return choice.find(optionId).map(AgentChoice.Option::label).orElse("").trim();
    }

    /** 闸门后的动作。 */
    public enum Action {
        /** 通过：继续名单下一位，或本轮收成完成 */
        PASS,
        /** 不通过且未到上限：交回交付者修复，再回闸门复检 */
        REWORK,
        /** 停等问用户：缺结论 / 任务可能理解有误 / 回修到顶 */
        PAUSE,
        /** 到顶卡已用过且仍不通过：按当前结论收束，不再出选择卡 */
        CONCLUDE
    }

    /**
     * 一次判定结果。
     *
     * @param action 动作
     * @param choice 停等时的问句与选项；其它动作为空
     * @param note   日志 / 排查用短说明
     */
    public record Decision(Action action, AgentChoice choice, String note) {

        /**
         * @return 通过动作
         */
        static Decision pass() {
            return new Decision(Action.PASS, null, "检查通过");
        }

        /**
         * @return 交回修复动作
         */
        static Decision rework() {
            return new Decision(Action.REWORK, null, "检查不通过，交回交付者修复");
        }

        /**
         * @param choice 停等选项
         * @param note   短说明
         * @return 停等动作
         */
        static Decision pause(AgentChoice choice, String note) {
            return new Decision(Action.PAUSE, choice, note);
        }

        /**
         * @param choice 原始到顶选项（只作动态补人提议的挂起来源，不再推给用户）
         * @param note   收束说明
         * @return 按当前结论收束动作
         */
        static Decision conclude(AgentChoice choice, String note) {
            return new Decision(Action.CONCLUDE, choice, note);
        }
    }
}
