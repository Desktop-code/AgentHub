package com.agenthub.runtime.application.router;

import com.agenthub.runtime.domain.model.MaPlanGate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 业务方案第一版本轮计划的名单生成。所属域：runtime（路由后串行，MA 专用）。
 *
 * <p>为什么不再照抄判路由：判路由提示词要求「同一件事的先后步骤只派一位最合适的」，
 * 模型看到「做一局井字棋」时常只点「询问实现语言」或只点「游戏实现」。计划若照抄命中，
 * 就会出现第 1/1 步且只有询问（选完没有下一位可派），或第 1/1 步且只有实现（询问根本
 * 不上场）。本类改为<b>先由方案候选写出本轮该上场的交付段</b>，判路由命中只作参考。
 *
 * <p>名单口径（唯一来源）：
 * <ol>
 *   <li>按 {@code sort_order}（空排最后，同序按 {@code route_key}）排列本层可用候选；</li>
 *   <li>第一位「交付者」结束交付段；交付段从它之前最近的一位「只负责询问 / 先确认」
 *       开始，到交付者为止。询问因此恒在交付之前，中间的设计 / 检查按方案顺序保留；</li>
 *   <li>只有判路由命中落在交付段内时，才用交付段替换命中名单：任务没有分给这段流水线时
 *       不硬塞询问步，也不把方案里全部候选人拉进计划；</li>
 *   <li>交付者之后的<b>闸门</b>（显式标记 {@code ma_candidate.is_gate=1}，或未打标时名称 / 简介
 *       命中检查 / 验收 / 评审 / 测试等关键词）即使没被路由命中，也按方案顺序接到交付者后面；
 *       交付者之后原本命中的非闸门成员（如点评）同样保留；</li>
 *   <li>受 {@code maxRouteChildren} 约束：询问者、交付者与全部闸门优先保留，先舍非闸门的
 *       中间成员；上限连三者都装不下时宁可略超上限，也不裁掉闸门；</li>
 *   <li>没有可识别交付段时退回命中；若命中里已有交付者，仍把它后面的配置闸门补上；
 *       没有闸门的方案行为与改前一致。</li>
 * </ol>
 *
 * <p>「询问 / 交付 / 闸门」判断只在本类维护一份：计划生成与停等续跑（{@link #isAskOnly}）
 * 复用同一口径，不再出现「计划一套、{@code resumeSerial} 又认另一套字面标记」。
 * 匹配文本只取候选展示名 + 职责简介（{@code agent_def.description}，即
 * {@code ma_candidate.intent_desc} 的单一真源），不读旧候选行上的过期快照，也不新造
 * 「按命中前后补人」的第二套规则。角色标记同时读名称与简介：现网短名
 * 「询问实现语言 / 游戏实现」本身就是可靠信号，不要求简介里恰好写「只负责询问 / 写代码」。
 *
 * <p>闸门是「必须进名单」的角色，不是「按命中前后补人」：设计 / 说明 / 点评不属于闸门，
 * 不能因为名称里带「设计」或简介里带「说明」就强行拉进本轮。配置页上显式打了闸门标记的
 * 成员（例如「质量守门人」「QA_Bot」）不受关键词限制，交付之后照常按序上场；未打标的旧方案
 * 仍走关键词兜底，不需要先迁移标记。
 */
public final class SchemePlanRoster {

    private static final Logger log = LoggerFactory.getLogger(SchemePlanRoster.class);

    /** 顺序口径与拓扑一致：sort_order 升序，缺省排最后，同序按 route_key 稳定。 */
    private static final Comparator<Candidate> ORDER = Comparator
            .comparingInt((Candidate item) -> {
                Integer order = item.route().getSortOrder();
                return order == null ? Integer.MAX_VALUE : order;
            })
            .thenComparing(item -> item.route().getRouteKey(), Comparator.nullsLast(String::compareTo));

    /** 「只确认、不交付」的成员标记：命中说明该成员跑完还需要后面的人接手。 */
    private static final List<String> ASK_ONLY_MARKERS = List.of(
            "只负责询问", "只负责确认", "只负责问", "先问清", "问清之前", "问清后再", "先确认");

    /**
     * 名称里的「先确认」标记。
     *
     * <p>为什么还要读名称：现网委员常只写「询问实现语言」这种短名，职责简介里不一定会写
     * 「只负责询问」；旧尾部补齐只读简介，于是把询问者当成普通成员，命中只点询问时
     * 计划永远补不出实现。名称是候选已有字段，读它不新增配置。
     */
    private static final List<String> ASK_NAME_MARKERS = List.of("询问", "确认", "澄清");

    /**
     * 名称里的「真正交付」标记：命中即视为交付段终点，询问段补到这里为止。
     *
     * <p>与简介标记互补：现网「游戏实现」这类短名足以识别交付者，不必要求简介里
     * 恰好出现「写代码」。判定前会先排除「询问型」成员，避免「询问实现语言」
     * 因带「实现」二字被误判成交付者。
     */
    private static final List<String> DELIVER_NAME_MARKERS = List.of(
            "实现", "开发", "编码", "编写", "搭建", "生成");

    /**
     * 名称里的「非交付」标记：设计 / 评审 / 检查等角色即使名称带「实现」二字，
     * 也不能当成交付段终点，否则会把真正的实现者截在段外。
     */
    private static final List<String> NON_DELIVER_NAME_MARKERS = List.of(
            "设计", "评审", "点评", "检查", "验收", "测试", "说明");

    /**
     * 必须进名单的闸门角色标记。
     *
     * <p>与询问 / 交付标记共用同一份匹配文本（展示名 + 职责简介），不另造第二套规则。
     * 只收「验完才放行」的角色：检查、验收、评审、测试；设计 / 说明 / 点评是普通成员，
     * 不能被强行当成闸门。
     */
    private static final List<String> GATE_MARKERS = List.of(
            "检查", "验收", "评审", "测试", "审查", "复核", "质检", "走查");

    /**
     * 名称里的「非闸门」标记：点评 / 设计 / 说明即使简介里写了「走查 / 检查 / 评审」，
     * 也不能当成强制闸门，否则会装上结论工具、缺结论停等挂错人，续跑还从错的人继续。
     */
    private static final List<String> NON_GATE_NAME_MARKERS = List.of(
            "点评", "设计", "说明");

    /**
     * 「真正交付」的成员标记：命中即视为交付段终点，询问段补到这里为止。
     *
     * <p>只收「动手写」的说法，不收单字「源码」：检查 / 点评的简介里常有
     * 「读源码 / 不要整段重复源码」，拿它当交付标记会把检查者误判成终点。
     */
    private static final List<String> DELIVER_MARKERS = List.of(
            "写代码", "写完整", "可运行程序", "可运行代码", "完整源码", "附源码");

    /** 否定说法先剔除再匹配，避免「不写代码」「不改出完整代码」被误判成交付。 */
    private static final List<String> NEGATIONS = List.of(
            "不写代码", "不要写代码", "不写完整", "不改出", "不重写", "不代替实现");

    private SchemePlanRoster() {
    }

    /** 同一闸门对同一交付者的默认回修上限：没有可复用的配置时用这个小值。 */
    public static final int DEFAULT_GATE_REWORK_ROUNDS = 2;

    /**
     * 按最终名单生成闸门声明：每个闸门交回它前面最近一位真正的交付者。
     *
     * <p>「真正的交付者」= 非闸门、非「只负责询问 / 先确认」的成员。询问者与设计 / 说明
     * 不被当成补课对象；同一交付段有多位交付者时取离闸门最近的那位，不让方案主临时选人。
     * 没有可交回的交付者时不生成声明，执行行为与没有闸门时一致。
     *
     * @param intents 最终派工名单（顺序即执行顺序）
     * @return 闸门声明；没有闸门时为空列表
     */
    public static List<MaPlanGate> gatesOf(List<RoutedIntent> intents) {
        List<MaPlanGate> gates = new ArrayList<>();
        if (intents == null || intents.isEmpty()) {
            return gates;
        }
        for (int i = 0; i < intents.size(); i++) {
            RoutedIntent intent = intents.get(i);
            if (intent == null || !isGate(intent.candidate())) {
                continue;
            }
            int reworkAt = nearestDelivererBefore(intents, i);
            if (reworkAt < 0) {
                log.info("闸门 {} 前没有可交回的交付者，本轮不启用回修", keyOf(intent.candidate()));
                continue;
            }
            gates.add(new MaPlanGate(keyOf(intent.candidate()), keyOf(intents.get(reworkAt).candidate()),
                    DEFAULT_GATE_REWORK_ROUNDS, MaPlanGate.ON_EXHAUST_STOP));
        }
        return gates;
    }

    /**
     * @param intents 名单
     * @param gateAt  闸门下标
     * @return 闸门前面最近一位非闸门、非询问型成员的下标；没有时 -1
     */
    private static int nearestDelivererBefore(List<RoutedIntent> intents, int gateAt) {
        for (int i = gateAt - 1; i >= 0; i--) {
            RoutedIntent prior = intents.get(i);
            if (prior == null) {
                continue;
            }
            if (!isGate(prior.candidate()) && !isAskOnly(prior.candidate())) {
                return i;
            }
        }
        return -1;
    }

    /**
     * 生成第一版本轮计划名单。
     *
     * <p>返回的列表<b>顺序即派工顺序</b>：调用方必须直接用它派工，不能再回到判路由命中。
     * 不满足交付段条件（没有交付者 / 没有询问者 / 命中不在段内）时原样返回入参；
     * 但若原命中里已经有交付者，会把它后面的配置闸门补上。
     * 关闭开关或非业务方案的行为与改前完全一致。
     *
     * @param routed     判路由命中（已按执行顺序排好、已受串行上限截断）；只作参考
     * @param candidates 本层可用候选（按装载顺序，这里再按同一口径显式排序）
     * @param userText   用户原文；补入成员的子问题用它，保证它看得到完整交付要求
     * @param cap        串行上限（{@code maxRouteChildren}）
     * @return 本轮计划成员（顺序即执行顺序）；不满足条件时原样返回 {@code routed}
     */
    static List<RoutedIntent> compose(List<RoutedIntent> routed, List<Candidate> candidates,
                                      String userText, int cap) {
        if (routed == null || routed.isEmpty() || candidates == null
                || candidates.size() < 2 || cap < 1) {
            return routed;
        }
        List<Candidate> ordered = new ArrayList<>(candidates);
        ordered.sort(ORDER);
        int deliverAt = firstDeliverer(ordered);
        if (deliverAt < 0) {
            // 没有交付者：没有「交付之后」的位置，行为与改前一致
            return routed;
        }
        int askAt = lastAskerBefore(ordered, deliverAt);
        if (askAt < 0 || askAt >= deliverAt) {
            // 没有可识别的询问段：不硬塞询问步；命中里已有交付者时仍补上它后面的闸门
            return withConfiguredGates(routed, ordered, deliverAt, userText);
        }
        List<Candidate> block = new ArrayList<>(ordered.subList(askAt, deliverAt + 1));
        if (!containsAnyHit(block, routed)) {
            // 判路由没有把任务分给这段流水线（例如寒暄 / 点评）：不硬塞询问步
            return withConfiguredGates(routed, ordered, deliverAt, userText);
        }
        List<Candidate> selected = new ArrayList<>(block);
        // 交付者之后：配置闸门无条件带人，非闸门命中仍按方案顺序保留
        selected.addAll(tailAfter(ordered, deliverAt, routed));
        if (cap < 2 && !containsGate(selected)) {
            // 上限小于 2 且方案没有闸门：单步链本来也无法交接，保持改前兜底
            return routed;
        }
        if (selected.size() > cap) {
            selected = capSelected(selected, block, cap);
        }
        List<RoutedIntent> planned = new ArrayList<>(selected.size());
        for (Candidate member : selected) {
            planned.add(intentOf(member, routed, userText));
        }
        log.info("本轮计划按方案候选生成交付段与闸门 routed={} planned={}", keysOf(routed), keysOf(planned));
        return planned;
    }

    /**
     * 该候选是否「只负责询问 / 先确认」。
     *
     * <p>计划生成与停等续跑共用这一口径：只有询问型成员才「答复后交接给下一位」，
     * 普通成员中途提问仍由它自己接着干。
     *
     * @param candidate 候选
     * @return true 表示它跑完还需要后面的人接手
     */
    public static boolean isAskOnly(Candidate candidate) {
        return containsAny(nameOf(candidate), ASK_NAME_MARKERS)
                || containsAny(textOf(candidate), ASK_ONLY_MARKERS);
    }

    /**
     * 继续往下走时是否必须交出一句话结论。
     *
     * <p>口径：除询问与闸门之外，名单上的每一位都要交。设计与实现要说明做了什么；
     * 点评 / 说明这类普通成员要交一句总评，否则收口汇总里只剩交付与检查，最后一位的结论会缺席。
     * 询问只确认不交付，不写这个字段；检查 / 验收 / 评审 / 测试的结论由验收结果生成展示句，
     * 也不再让模型另写一句。
     *
     * <p>缺结论属于「停在这位成员」的停等，不是闸门打回：这里只决定要不要装结论工具、
     * 缺了要不要停，回修次数与闸门声明一概不碰。
     *
     * @param candidate 候选
     * @return true 表示缺了结论就要停在这位成员，不能先交给下一位
     */
    public static boolean requiresMemberConclusion(Candidate candidate) {
        if (candidate == null) {
            return false;
        }
        // 询问不交结论；闸门的结构化结论由 agenthub_gate_result 生成，不装第二个工具
        return !isAskOnly(candidate) && !isGate(candidate);
    }

    /**
     * 该候选是否是必须进名单的闸门角色（检查 / 验收 / 评审 / 测试等）。
     *
     * <p><b>判定顺序</b>：
     * <ol>
     *   <li>询问型、交付者一律不是闸门（不能既交付又验收）；</li>
     *   <li>候选显式打了闸门标记（{@code ma_candidate.is_gate=1}）→ 是闸门，名称 / 简介
     *       里不含关键词（如「质量守门人」「QA_Bot」）也照样进名单；</li>
     *   <li>名称已标明「点评 / 设计 / 说明」→ 不是闸门（简介常写「走查成品」）；</li>
     *   <li>其余未打标成员按名称 + 职责简介的 {@link #GATE_MARKERS} 兜底，老方案不需要
     *       先迁移标记就能把「检查 / 验收」认成闸门。</li>
     * </ol>
     *
     * <p>匹配文本仍是展示名 + 职责简介，与询问 / 交付共用一份口径；不另造只看关键词、
     * 只往命中前后补人的第二套规则。
     *
     * @param candidate 候选
     * @return true 表示该角色必须在本轮上场验收
     */
    public static boolean isGate(Candidate candidate) {
        if (candidate == null || isAskOnly(candidate) || delivers(candidate)) {
            return false;
        }
        // 显式标记优先：打标即闸门，不再看名称 / 简介里有没有关键词
        if (Boolean.TRUE.equals(candidate.gate())) {
            return true;
        }
        // 点评 / 设计 / 说明按名称排除：简介常写「走查成品」，不能因此装上强制闸门
        if (containsAny(nameOf(candidate), NON_GATE_NAME_MARKERS)) {
            return false;
        }
        return containsAny(textOf(candidate), GATE_MARKERS);
    }

    /**
     * 该候选是否产出交付物（写代码 / 完整源码等）。
     *
     * <p>先排除询问型：名称「询问实现语言」也带「实现」二字，不能让询问者抢成交付者。
     *
     * @param candidate 候选
     * @return true 表示这段流水线到它为止
     */
    private static boolean delivers(Candidate candidate) {
        if (isAskOnly(candidate)) {
            return false;
        }
        String name = nameOf(candidate);
        // 设计 / 评审 / 检查等角色名称里也可能出现「实现」，不能当成交付段终点
        if (containsAny(name, NON_DELIVER_NAME_MARKERS)) {
            return false;
        }
        String text = textOf(candidate);
        for (String negation : NEGATIONS) {
            text = text.replace(negation, "");
        }
        return containsAny(name, DELIVER_NAME_MARKERS)
                || containsAny(text, DELIVER_MARKERS);
    }

    /**
     * 第一位交付者的下标。
     *
     * @param ordered 按方案顺序排好的候选
     * @return 下标；没有交付者时 -1
     */
    private static int firstDeliverer(List<Candidate> ordered) {
        for (int i = 0; i < ordered.size(); i++) {
            if (delivers(ordered.get(i))) {
                return i;
            }
        }
        return -1;
    }

    /**
     * 交付者之前最近的一位询问者。
     *
     * @param ordered    按方案顺序排好的候选
     * @param deliverAt  交付者下标
     * @return 询问者下标；没有时 -1
     */
    private static int lastAskerBefore(List<Candidate> ordered, int deliverAt) {
        for (int i = deliverAt - 1; i >= 0; i--) {
            if (isAskOnly(ordered.get(i))) {
                return i;
            }
        }
        return -1;
    }

    /**
     * 命中是否落在交付段内。
     *
     * @param block  交付段
     * @param routed 判路由命中
     * @return true 表示任务分给了这段流水线
     */
    private static boolean containsAnyHit(List<Candidate> block, List<RoutedIntent> routed) {
        for (RoutedIntent hit : routed) {
            for (Candidate member : block) {
                if (sameKey(member, hit == null ? null : hit.candidate())) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 交付者之后需要接进名单的成员：配置闸门无条件带人，非闸门只在判路由命中时保留。
     *
     * <p>顺序始终按方案 {@code sort_order}，不按命中数组顺序；同一路由键只留一次。
     *
     * @param ordered   按方案顺序排好的候选
     * @param deliverAt 交付者下标
     * @param routed    判路由命中
     * @return 交付者之后的成员；没有时为空列表
     */
    private static List<Candidate> tailAfter(List<Candidate> ordered, int deliverAt,
                                             List<RoutedIntent> routed) {
        List<Candidate> after = new ArrayList<>();
        for (int i = deliverAt + 1; i < ordered.size(); i++) {
            Candidate member = ordered.get(i);
            // 闸门是方案配置的必须角色，不受这次路由是否命中影响
            if (isGate(member) || containsHit(routed, member)) {
                addDistinct(after, member);
            }
        }
        return after;
    }

    /**
     * 退回命中名单时仍补上交付者之后的配置闸门。
     *
     * <p>只在原命中里已经有交付者时才补：否则这张名单没有「交付之后」的位置，
     * 硬塞闸门会把任务伪装成已经走过交付段。没有闸门时原样返回入参，保持改前行为。
     *
     * @param routed     判路由命中
     * @param ordered    按方案顺序排好的候选
     * @param deliverAt  交付者下标
     * @param userText   用户原文
     * @return 原命中或补入闸门后的名单
     */
    private static List<RoutedIntent> withConfiguredGates(List<RoutedIntent> routed,
                                                          List<Candidate> ordered, int deliverAt,
                                                          String userText) {
        Candidate deliverer = ordered.get(deliverAt);
        if (!containsHit(routed, deliverer)) {
            // 交付者本身没被命中：这张名单里没有可承接的交付段，保持原命中
            return routed;
        }
        List<Candidate> tail = tailAfter(ordered, deliverAt, routed);
        if (tail.isEmpty()) {
            return routed;
        }
        List<Candidate> merged = new ArrayList<>();
        for (RoutedIntent hit : routed) {
            // 交付者之后的人由 tailAfter 按方案顺序统一补，避免命中数组打乱方案顺序
            if (hit == null || hit.candidate() == null || afterDeliverer(ordered, deliverAt, hit.candidate())) {
                continue;
            }
            addDistinct(merged, hit.candidate());
        }
        for (Candidate member : tail) {
            addDistinct(merged, member);
        }
        List<RoutedIntent> planned = new ArrayList<>(merged.size());
        for (Candidate member : merged) {
            planned.add(intentOf(member, routed, userText));
        }
        log.info("本轮计划退回命中并补入配置闸门 routed={} planned={}", keysOf(routed), keysOf(planned));
        return planned;
    }

    /**
     * 受串行上限约束收敛名单。
     *
     * <p>优先级：询问者、交付者、全部闸门必须保留；有剩余名额才补非闸门的中间成员 /
     * 交付后命中。上限连必保项都装不下时返回必保项（略超上限），不为了压人数裁掉闸门。
     *
     * @param selected 计划候选（交付段 + 交付后成员，保持方案顺序）
     * @param block    交付段
     * @param cap      串行上限
     * @return 收敛后的候选
     */
    private static List<Candidate> capSelected(List<Candidate> selected, List<Candidate> block, int cap) {
        Candidate ask = block.get(0);
        Candidate deliverer = block.get(block.size() - 1);
        boolean[] keep = new boolean[selected.size()];
        int must = 0;
        for (int i = 0; i < selected.size(); i++) {
            Candidate member = selected.get(i);
            // 闸门与询问 / 交付者同等优先，先舍的是非闸门的中间成员和交付后普通命中
            keep[i] = isGate(member) || sameKey(member, ask) || sameKey(member, deliverer);
            if (keep[i]) {
                must++;
            }
        }
        int room = Math.max(0, cap - must);
        List<Candidate> capped = new ArrayList<>(Math.max(must, Math.min(selected.size(), cap)));
        for (int i = 0; i < selected.size(); i++) {
            if (keep[i]) {
                capped.add(selected.get(i));
            } else if (room > 0) {
                capped.add(selected.get(i));
                room--;
            }
        }
        if (capped.size() > cap) {
            log.info("本轮计划上限 {} 装不下询问、交付者与闸门，保留 {} 位（闸门优先）",
                    cap, capped.size());
        }
        return capped;
    }

    /**
     * 把候选还原成执行意图：命中过的沿用它的子问 / 判定依据，补入的用用户原文。
     *
     * @param member   计划成员
     * @param routed   判路由命中
     * @param userText 用户原文
     * @return 可执行意图（routeLine 留空，由拓扑按最终顺序统一编号）
     */
    private static RoutedIntent intentOf(Candidate member, List<RoutedIntent> routed, String userText) {
        for (RoutedIntent hit : routed) {
            if (hit != null && sameKey(member, hit.candidate())) {
                String subQuery = hit.subQuery() == null || hit.subQuery().isBlank()
                        ? userText : hit.subQuery();
                return new RoutedIntent(member, subQuery, hit.reason(), null);
            }
        }
        return new RoutedIntent(member, userText, "按方案执行顺序排入本轮计划", null);
    }

    /**
     * 某成员是否位于交付者之后。
     *
     * @param ordered   按方案顺序排好的候选
     * @param deliverAt 交付者下标
     * @param member    待判断成员
     * @return true 表示在交付者之后
     */
    private static boolean afterDeliverer(List<Candidate> ordered, int deliverAt, Candidate member) {
        for (int i = deliverAt + 1; i < ordered.size(); i++) {
            if (sameKey(ordered.get(i), member)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 命中里是否包含该成员。
     *
     * @param routed 判路由命中
     * @param member 候选
     * @return true 表示命中过
     */
    private static boolean containsHit(List<RoutedIntent> routed, Candidate member) {
        for (RoutedIntent hit : routed) {
            if (hit != null && sameKey(member, hit.candidate())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 名单里是否已有闸门。
     *
     * @param members 候选列表
     * @return true 表示至少一位闸门
     */
    private static boolean containsGate(List<Candidate> members) {
        for (Candidate member : members) {
            if (isGate(member)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 去重追加：同一路由键只留第一次出现。
     *
     * @param members 目标列表
     * @param member  待追加候选
     */
    private static void addDistinct(List<Candidate> members, Candidate member) {
        if (member == null) {
            return;
        }
        for (Candidate existing : members) {
            if (sameKey(existing, member)) {
                return;
            }
        }
        members.add(member);
    }

    /**
     * 候选的匹配文本：展示名 + 职责简介。简介为空的旧数据按「没有标记」处理，不猜。
     *
     * @param candidate 候选
     * @return 非空文本
     */
    private static String textOf(Candidate candidate) {
        String description = candidate == null || candidate.agent() == null
                || candidate.agent().getDescription() == null ? "" : candidate.agent().getDescription();
        return nameOf(candidate) + "\n" + description;
    }

    /**
     * 候选的展示名；缺失时为空串。
     *
     * @param candidate 候选
     * @return 非空名称
     */
    private static String nameOf(Candidate candidate) {
        return candidate == null || candidate.agent() == null || candidate.agent().getName() == null
                ? "" : candidate.agent().getName();
    }

    /**
     * 两个候选是否同一路由键（大小写与首尾空格不敏感，与候选装载的口径一致）。
     *
     * @param left  候选
     * @param right 候选
     * @return true 表示同一个键
     */
    private static boolean sameKey(Candidate left, Candidate right) {
        return keyOf(left).equalsIgnoreCase(keyOf(right));
    }

    /**
     * @param candidate 候选
     * @return 去空白后的路由键；缺失时为空串
     */
    private static String keyOf(Candidate candidate) {
        if (candidate == null || candidate.route() == null || candidate.route().getRouteKey() == null) {
            return "";
        }
        return candidate.route().getRouteKey().trim();
    }

    /**
     * 意图列表的路由键，仅用于日志。
     *
     * @param intents 意图列表
     * @return 路由键列表
     */
    private static List<String> keysOf(List<RoutedIntent> intents) {
        List<String> keys = new ArrayList<>(intents == null ? 0 : intents.size());
        if (intents == null) {
            return keys;
        }
        for (RoutedIntent intent : intents) {
            keys.add(keyOf(intent == null ? null : intent.candidate()));
        }
        return keys;
    }

    /**
     * @param text    待匹配文本
     * @param markers 标记集
     * @return true 表示至少命中一个标记
     */
    private static boolean containsAny(String text, List<String> markers) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        for (String marker : markers) {
            if (text.contains(marker)) {
                return true;
            }
        }
        return false;
    }
}
