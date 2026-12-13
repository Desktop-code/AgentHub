package com.agenthub.runtime.application.router;

import com.agenthub.runtime.domain.model.AgentChoice;
import com.agenthub.runtime.domain.model.MaPlanMember;
import com.agenthub.runtime.domain.model.MaRunSpec;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 方案级「动态加人」的固定文案、触发标记与硬上限。所属域：runtime（方案主补人）。
 *
 * <p>为什么要集中一份：触发类型要同时出现在停等快照、补人提示词、准备名单与确认卡里，
 * 几处各写一份字面量迟早对不上。这里只放常量与纯函数装配，不做模型调用、不读配置。
 *
 * <p>边界：
 * <ul>
 *   <li>只在开跑时开关打开、且落在「闸门回修到顶 / 主纠错到顶」的停等上才用；</li>
 *   <li>补人上限是硬顶：同一落定点最多 1 位、整轮最多 {@value #MAX_ADDITIONS_PER_PLAN} 位；
 *       到顶后**先给用户一张确认卡**，确认前不改名单、不升版、不让新人上场；</li>
 *   <li>确认卡只问「要不要补这位」；同一位成员「再补一次」、闸门到顶「是否再判一次」
 *       仍走各自原卡片，不能借用本卡文案；</li>
 *   <li>模型输出的是加人后的整份执行计划；平台只校验，不把新人接到原顺序末尾，也不自己重排。</li>
 * </ul>
 */
final class MaDynamicAddTexts {

    /** 确认卡：补上并继续。id 与已有「重检 / 补一次 / 先停」选项区分开。 */
    static final String OPTION_CONFIRM_ADD = "dynamic_add";

    /** 确认卡：不补。用户拒绝后回到原来的到顶路径，不偷偷加人。 */
    static final String OPTION_REJECT_ADD = "dynamic_skip";

    /** 准备名单总长上限：名单再长也不把确认卡撑成一份长文。 */
    static final int MAX_PROPOSAL_CHARS = 1600;

    /** 触发：闸门回修轮次到顶，仍缺能补齐验收缺口的成员。 */
    static final String TRIGGER_GATE_EXHAUSTED = "GATE_REWORK_EXHAUSTED";

    /** 触发：主及时纠错把同一位交回到上限，仍走不下去。 */
    static final String TRIGGER_MAIN_EXHAUSTED = "MAIN_CORRECTION_EXHAUSTED";

    /**
     * {@link GateReworkPolicy} 的「回修轮次到顶」说明。
     *
     * <p>执行侧与策略侧共用这一份字面量：改一处即两边同时生效，不会出现
     * 「策略已经到顶、执行侧没打触发标记」的漏判。
     */
    static final String TRIGGER_GATE_EXHAUSTED_NOTE = "回修轮次到顶";

    /** 同一落定点最多补几位：多于一位就属于扩大范围，本刀直接不补。 */
    static final int MAX_ADDITIONS_PER_POINT = 1;

    /** 整轮计划最多补几次：补人是兜底，不是每交一卷就加人的常规路径。 */
    static final int MAX_ADDITIONS_PER_PLAN = 2;

    /** 输出不合法时允许模型重写几次（与首次计划同一口径：总尝试 = 1 + 本值）。 */
    static final int MAX_REVISIONS = 1;

    /** 补人是一次轻量判定，最多占用的墙钟上限；不拖住整轮。 */
    static final long ADD_TIMEOUT_CAP_MS = 30_000L;

    /** 原因摘要上限：只进提示词与短句，不把整段交付正文搬进来。 */
    static final int MAX_REASON_CHARS = 200;

    private MaDynamicAddTexts() {
    }

    /**
     * 拼补人系统提示：在首次计划系统提示之后，要求模型重新给出加人后的整份执行计划。
     *
     * <p>要不要加人、加谁、加在哪一步都由模型思考后写进这份计划。平台只校验，
     * 不把新人接到原顺序末尾，也不自己改 dependsOn。校验不通过时把原因交回模型重写。
     *
     * @param baseSystemPrompt 首次计划的系统提示（含候选目录与 Skill）
     * @param remaining        本次最多还能补几位
     * @return 补人系统提示
     */
    static String systemPrompt(String baseSystemPrompt, int remaining) {
        StringBuilder prompt = new StringBuilder(baseSystemPrompt == null ? "" : baseSystemPrompt.trim());
        prompt.append("\n\n【本步是动态补人：重新给出加人后的整份执行计划】\n");
        prompt.append("本轮计划已经执行到瓶颈。请思考要不要加人、加谁、加在哪一步，")
                .append("并输出加人之后的整份计划，不要只输出新人。\n");
        prompt.append("执行顺序只看 dependsOn。要把某人排在某一步之前，就让后面的人依赖他；")
                .append("不要把数组末尾当成「等所有人做完再上场」。\n");
        prompt.append("已有成员必须全部保留，而且彼此的相对顺序不要打乱；只能把新人插进依赖链。")
                .append("不要删人，不要对调已有成员。\n");
        prompt.append("新人只能从【尚未上场的候选】里选；不要新补检查 / 询问 / 委托目标，")
                .append("这些必须在开跑计划里就排好。\n");
        prompt.append("方案里已配置的检查、验收、评审等闸门必须仍在计划里，")
                .append("dependsOn 指向它所检查的那份交付，而且该交付必须出现在闸门前面。\n");
        prompt.append("本次最多新增 ").append(Math.max(0, remaining))
                .append(" 位。没有合适的人就原样输出当前计划，不要硬凑。\n");
        prompt.append("只输出一个 JSON 对象，不要解释：\n");
        prompt.append("{\"members\":[{\"key\":\"候选 route_key\",\"task\":\"这一位本轮要做的一句话\",")
                .append("\"dependsOn\":[\"前置成员 key\"]}]}\n");
        return prompt.toString();
    }

    /**
     * 拼补人用户输入：任务、瓶颈原因、当前名单状态、尚未上场的候选。
     *
     * @param spec      方案执行来源；可空
     * @param userText  本轮用户原文
     * @param members   当前计划成员（原顺序）
     * @param doneKeys  已交卷成员键
     * @param available 尚未上场的候选描述行
     * @param trigger   触发类型
     * @param reason    瓶颈原因摘要
     * @param version   当前计划版本
     * @return 补人调用的用户输入
     */
    static String payload(MaRunSpec spec, String userText, List<MaPlanMember> members, List<String> doneKeys,
                          List<String> available, String trigger, String reason, int version) {
        StringBuilder payload = new StringBuilder();
        payload.append("本轮任务：\n").append(clip(userText, 1200)).append("\n\n");
        payload.append("方案：").append(spec == null || spec.name() == null ? "" : spec.name().trim())
                .append("｜当前计划版本：v").append(Math.max(1, version)).append("\n\n");
        payload.append("【瓶颈】").append(triggerLabel(trigger));
        String why = clip(reason, MAX_REASON_CHARS);
        if (!why.isEmpty()) {
            payload.append("：").append(why);
        }
        payload.append("\n\n【当前计划（已有成员必须保留；可改 dependsOn，把新人插到他该在的依赖位置）】\n");
        if (members == null || members.isEmpty()) {
            payload.append("（暂无成员）\n");
        } else {
            for (int i = 0; i < members.size(); i++) {
                MaPlanMember member = members.get(i);
                boolean done = doneKeys != null && doneKeys.contains(member.key());
                payload.append(i + 1).append(". ").append(member.title().isBlank() ? member.key() : member.title())
                        .append("（").append(member.key()).append("）｜")
                        .append(MaPlanMember.ROLE_GATE.equals(member.role()) ? "检查" : "执行")
                        .append("｜").append(done ? "已交卷" : "未交卷")
                        .append(member.task().isBlank() ? "" : "｜" + clip(member.task(), 120))
                        .append('\n');
            }
        }
        payload.append("\n【尚未上场的候选】（route_key｜展示名｜职责简介）\n");
        if (available == null || available.isEmpty()) {
            payload.append("（没有可追加的候选）\n");
        } else {
            for (String line : available) {
                payload.append(line).append('\n');
            }
        }
        payload.append("\n请输出加人后的整份计划。没有合适的人就原样输出当前计划。");
        return payload.toString();
    }

    /**
     * 触发类型的中文短名。
     *
     * @param trigger 触发类型
     * @return 中文短名
     */
    static String triggerLabel(String trigger) {
        if (TRIGGER_GATE_EXHAUSTED.equals(trigger)) {
            return "检查连续打回已到上限，现有名单补不上验收缺口";
        }
        if (TRIGGER_MAIN_EXHAUSTED.equals(trigger)) {
            return "方案主连续交回同一位成员，仍没有纠回正轨";
        }
        return "本轮计划缺人";
    }

    /**
     * 补人提议的短交接句（方案主署名）：只说准备补谁、确认后升到第几版。
     *
     * <p>提交给用户确认时**不能**写成「已经补上」「已经升版」：确认前名单与版本都还没动。
     *
     * @param addedTitles 追加成员展示名
     * @param version     确认后应升到的版本号
     * @return 一句话
     */
    static String noteLine(List<String> addedTitles, int version) {
        String who = addedTitles == null || addedTitles.isEmpty() ? "一位成员" : String.join("、", addedTitles);
        return clip("现有名单补不上缺口，准备补上「" + who + "」。确认后计划升到第 " + Math.max(2, version)
                + " 版。", 200);
    }

    /**
     * 这一版准备采用的名单（加人环节展示）：标出已完成、检查角色与准备补上的人。
     *
     * <p>它不是新人已经上场的成员卡：只随方案主的提议短句一起出现，确认后名单才真正升版；
     * 顶部规划条仍停在开跑那一版，不因为这次提议提前加上新人。
     *
     * <p>名单顺序就是模型这次给出的执行计划。路线为空或与成员对不上时退回计划原顺序，
     * 不在这里按文件能力或成员名字改顺序。
     *
     * @param noteLine       方案主提议短句
     * @param members        这一版完整成员（原名单 + 追加成员，计划原顺序）
     * @param replannedRoute 重排后的路线（展示顺序）；可空
     * @param addedKeys      本次准备追加的成员键
     * @param doneKeys       已交卷成员键（小写无关）
     * @param version        这一版版本号
     * @return 可交给 Markdown 渲染的多行文本
     */
    static String proposalText(String noteLine, List<MaPlanMember> members, List<MaPlanMember> replannedRoute,
                               List<String> addedKeys, Set<String> doneKeys, int version) {
        StringBuilder text = new StringBuilder(noteLine == null ? "" : noteLine.trim());
        text.append("\n\n**这一版准备采用的名单（第 ").append(Math.max(2, version)).append(" 版）**\n");
        List<MaPlanMember> shown = new ArrayList<>();
        if (members != null) {
            for (MaPlanMember member : members) {
                if (member != null) {
                    shown.add(member);
                }
            }
        }
        /*
         * 同一处名单与那一小行规划条同序：路线非空时按路线键重排；
         * 路线缺人 / 多人 / 键重复时 orderByKeys 会整份退回计划原顺序，不漏人也不重复。
         */
        if (replannedRoute != null && !replannedRoute.isEmpty()) {
            List<String> routeKeys = new ArrayList<>(replannedRoute.size());
            for (MaPlanMember member : replannedRoute) {
                if (member != null) {
                    routeKeys.add(member.key());
                }
            }
            shown = orderByKeys(shown, routeKeys);
        }
        Set<String> added = new LinkedHashSet<>();
        if (addedKeys != null) {
            for (String key : addedKeys) {
                if (key != null && !key.isBlank()) {
                    added.add(key.trim().toLowerCase(Locale.ROOT));
                }
            }
        }
        for (int i = 0; i < shown.size(); i++) {
            MaPlanMember member = shown.get(i);
            String key = member.key() == null ? "" : member.key().trim();
            boolean isAdded = added.contains(key.toLowerCase(Locale.ROOT));
            boolean done = doneKeys != null && doneKeys.contains(key.toLowerCase(Locale.ROOT));
            text.append(i + 1).append(". ");
            // 准备补上的人加粗，一眼看出这一版与当前名单的差别
            if (isAdded) {
                text.append("**");
            }
            text.append(titleOf(member));
            if (MaPlanMember.ROLE_GATE.equals(member.role())) {
                text.append("（检查）");
            }
            if (isAdded) {
                text.append("（准备补上）**");
            } else if (done) {
                text.append("（已完成）");
            }
            if (i < shown.size() - 1) {
                text.append('\n');
            }
        }
        String value = text.toString().trim();
        return value.length() <= MAX_PROPOSAL_CHARS ? value
                : value.substring(0, MAX_PROPOSAL_CHARS - 1) + "…";
    }

    /**
     * 兼容入口：没有重排路线时按计划原顺序列名单。
     *
     * @param noteLine  方案主提议短句
     * @param members   这一版完整成员
     * @param addedKeys 本次准备追加的成员键
     * @param doneKeys  已交卷成员键
     * @param version   这一版版本号
     * @return 可交给 Markdown 渲染的多行文本
     */
    static String proposalText(String noteLine, List<MaPlanMember> members, List<String> addedKeys,
                               Set<String> doneKeys, int version) {
        return proposalText(noteLine, members, List.of(), addedKeys, doneKeys, version);
    }

    /**
     * 平台确认卡：要不要把提议的人补进本轮名单。
     *
     * <p>只问补不补，不复用「再补一次」「是否再判一次」的问法；两个选项都写成可直接续跑的动作。
     *
     * @param addedTitles 准备补上的成员展示名
     * @return 确认卡选项；没有名字时用「一位成员」兜底
     */
    static AgentChoice confirmChoice(List<String> addedTitles) {
        String who = addedTitles == null || addedTitles.isEmpty() ? "一位成员" : String.join("、", addedTitles);
        return AgentChoice.of("是否补上「" + who + "」并继续？", List.of(
                new AgentChoice.Option(OPTION_CONFIRM_ADD, "补上「" + who + "」并继续"),
                new AgentChoice.Option(OPTION_REJECT_ADD, "不补")));
    }

    /**
     * 用户这次回复是不是「确认补上」。
     *
     * <p>点选项按服务端权威文案判定；自填回复只在明确表达「补上 / 加上 / 继续」时才算确认，
     * 含糊回复一律按不补处理——确认前不补人是硬边界，宁可回到到顶询问，也不偷偷加人。
     *
     * @param choice 当前确认卡；可空
     * @param reply  用户回复文案
     * @return true 表示可以补人
     */
    static boolean confirmedAdd(AgentChoice choice, String reply) {
        String text = reply == null ? "" : reply.trim();
        if (text.isEmpty()) {
            return false;
        }
        if (choice != null) {
            Optional<AgentChoice.Option> reject = choice.find(OPTION_REJECT_ADD);
            if (reject.isPresent() && reject.get().label().equals(text)) {
                return false;
            }
            Optional<AgentChoice.Option> confirm = choice.find(OPTION_CONFIRM_ADD);
            if (confirm.isPresent() && confirm.get().label().equals(text)) {
                return true;
            }
        }
        // 自填明确的拒绝表达优先：不能因为句子里同时出现「继续」就当成确认
        if (text.contains("不补") || text.contains("不用补") || text.contains("先不")
                || text.contains("别补") || text.contains("不加") || text.contains("不用加")) {
            return false;
        }
        return text.contains("补上") || text.contains("补进") || text.contains("加上") || text.contains("继续");
    }

    /**
     * 截断长文本并压成单行，保证提示词与短句可读。
     *
     * @param text  原文；可空
     * @param limit 上限
     * @return 不超过上限的单行文本
     */
    static String clip(String text, int limit) {
        if (text == null) {
            return "";
        }
        String value = text.trim().replaceAll("\\s+", " ");
        if (value.length() <= limit) {
            return value;
        }
        return value.substring(0, Math.max(0, limit - 1)) + "…";
    }

    /**
     * 按路线键顺序重排名单。
     *
     * <p>路线与成员对不上（缺人 / 多人 / 键重复）时退回计划原顺序：展示宁可少一行路线，
     * 也不能因为一份脏路线把哪位成员漏掉或画重。
     *
     * @param members 完整成员（计划原顺序）
     * @param keys    路线键；可空
     * @return 展示用成员顺序
     */
    private static List<MaPlanMember> orderByKeys(List<MaPlanMember> members, List<String> keys) {
        List<MaPlanMember> original = new ArrayList<>();
        if (members != null) {
            for (MaPlanMember member : members) {
                if (member != null) {
                    original.add(member);
                }
            }
        }
        if (keys == null || keys.isEmpty() || keys.size() != original.size()) {
            return original;
        }
        Map<String, MaPlanMember> byKey = new LinkedHashMap<>();
        for (MaPlanMember member : original) {
            String key = lower(member.key());
            if (key.isEmpty() || byKey.containsKey(key)) {
                // 空键 / 重复键无法唯一还原，整份退回原顺序
                return original;
            }
            byKey.put(key, member);
        }
        List<MaPlanMember> reordered = new ArrayList<>(original.size());
        for (String raw : keys) {
            MaPlanMember member = byKey.remove(lower(raw));
            if (member == null) {
                return original;
            }
            reordered.add(member);
        }
        return byKey.isEmpty() ? reordered : original;
    }

    /**
     * @param member 成员
     * @return 展示名；缺失时用路由键
     */
    private static String titleOf(MaPlanMember member) {
        if (member == null) {
            return "";
        }
        return member.title().isBlank() ? member.key() : member.title();
    }

    /**
     * @param text 原文本
     * @return 去空白后的小写文本
     */
    private static String lower(String text) {
        return text == null ? "" : text.trim().toLowerCase(Locale.ROOT);
    }
}
