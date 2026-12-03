package com.agenthub.runtime.application.router;

import com.agenthub.runtime.domain.model.MaPlanGate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

/**
 * 业务方案成员的角色口径（询问 / 交付 / 闸门）。所属域：runtime（路由后串行，MA 专用）。
 *
 * <p>本类<b>不再生成名单</b>：本轮计划由方案主根据任务、候选、历史与结构化事实自己规划。
 * 这里只保留执行期仍需复用的角色判断——停等续跑认谁是「只负责询问」、谁必须交结论、
 * 谁是必须上场验收的闸门，以及按已锁定计划生成闸门回修声明。
 *
 * <p>判断文本只取候选展示名 + 职责简介（{@code agent_def.description}，即
 * {@code ma_candidate.intent_desc} 的单一真源），不读旧候选行上的过期快照。
 * 显式闸门标记（{@code ma_candidate.is_gate=1}）优先于关键词兜底。
 */
public final class SchemePlanRoster {

    private static final Logger log = LoggerFactory.getLogger(SchemePlanRoster.class);

    /** 「只确认、不交付」的成员标记：命中说明该成员跑完还需要后面的人接手。 */
    private static final List<String> ASK_ONLY_MARKERS = List.of(
            "只负责询问", "只负责确认", "只负责问", "先问清", "问清之前", "问清后再", "先确认");

    /**
     * 名称里的「先确认」标记。
     *
     * <p>现网委员常只写「询问实现语言」这种短名，职责简介里不一定会写「只负责询问」；
     * 名称是候选已有字段，读它不新增配置。
     */
    private static final List<String> ASK_NAME_MARKERS = List.of("询问", "确认", "澄清");

    /**
     * 名称里的「真正交付」标记。
     *
     * <p>判定前会先排除「询问型」成员，避免「询问实现语言」因带「实现」二字被误判成交付者。
     */
    private static final List<String> DELIVER_NAME_MARKERS = List.of(
            "实现", "开发", "编码", "编写", "搭建", "生成");

    /**
     * 名称里的「非交付」标记：设计 / 评审 / 检查等角色即使名称带「实现」二字，
     * 也不能当成交付者。
     */
    private static final List<String> NON_DELIVER_NAME_MARKERS = List.of(
            "设计", "评审", "点评", "检查", "验收", "测试", "说明");

    /**
     * 必须上场验收的闸门角色标记。
     *
     * <p>只收「验完才放行」的角色：检查、验收、评审、测试；设计 / 说明 / 点评是普通成员。
     */
    private static final List<String> GATE_MARKERS = List.of(
            "检查", "验收", "评审", "测试", "审查", "复核", "质检", "走查");

    /**
     * 名称里的「非闸门」标记：点评 / 设计 / 说明即使简介里写了「走查 / 检查 / 评审」，
     * 也不能当成强制闸门，否则会装上结论工具、缺结论停等挂错人。
     */
    private static final List<String> NON_GATE_NAME_MARKERS = List.of(
            "点评", "设计", "说明");

    /**
     * 「真正交付」的成员标记。
     *
     * <p>只收「动手写」的说法，不收单字「源码」：检查 / 点评的简介里常有
     * 「读源码 / 不要整段重复源码」，拿它当交付标记会把检查者误判成交付者。
     */
    private static final List<String> DELIVER_MARKERS = List.of(
            "写代码", "写完整", "可运行程序", "可运行代码", "完整源码", "附源码");

    /** 否定说法先剔除再匹配，避免「不写代码」「不改出完整代码」被误判成交付。 */
    private static final List<String> NEGATIONS = List.of(
            "不写代码", "不要写代码", "不写完整", "不改出", "不重写", "不代替实现");

    /** 同一闸门对同一交付者的默认回修上限：没有可复用的配置时用这个小值。 */
    public static final int DEFAULT_GATE_REWORK_ROUNDS = 2;

    private SchemePlanRoster() {
    }

    /**
     * 按已锁定计划生成闸门声明：每个闸门交回它前面最近一位真正的交付者。
     *
     * <p>「真正的交付者」= 非闸门、非「只负责询问 / 先确认」的成员。询问者与设计 / 说明
     * 不被当成补课对象；同一交付段有多位交付者时取离闸门最近的那位，不让方案主临时选人。
     * 没有可交回的交付者时不生成声明，执行行为与没有闸门时一致。
     *
     * @param intents 已锁定的计划成员（顺序即计划顺序）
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
     * @param intents 计划成员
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
     * 该候选是否「只负责询问 / 先确认」。
     *
     * <p>停等续跑共用这一口径：只有询问型成员才「答复后交接给下一位」，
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
     * <p>口径：除询问与闸门之外，计划上的每一位都要交。设计与实现要说明做了什么；
     * 点评 / 说明这类普通成员要交一句总评，否则收口汇总里最后一位会缺席。
     * 询问只确认不交付，不写这个字段；检查 / 验收 / 评审 / 测试的结论由验收结果生成展示句。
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
     * 该候选是否是必须上场验收的闸门角色（检查 / 验收 / 评审 / 测试等）。
     *
     * <p><b>判定顺序</b>：
     * <ol>
     *   <li>询问型、交付者一律不是闸门（不能既交付又验收）；</li>
     *   <li>候选显式打了闸门标记（{@code ma_candidate.is_gate=1}）→ 是闸门，名称 / 简介
     *       里不含关键词（如「质量守门人」「QA_Bot」）也照样算；</li>
     *   <li>名称已标明「点评 / 设计 / 说明」→ 不是闸门（简介常写「走查成品」）；</li>
     *   <li>其余未打标成员按名称 + 职责简介的 {@link #GATE_MARKERS} 兜底，老方案不需要
     *       先迁移标记就能把「检查 / 验收」认成闸门。</li>
     * </ol>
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
     * @return true 表示该角色是交付者
     */
    private static boolean delivers(Candidate candidate) {
        if (isAskOnly(candidate)) {
            return false;
        }
        String name = nameOf(candidate);
        // 设计 / 评审 / 检查等角色名称里也可能出现「实现」，不能当成交付者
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
