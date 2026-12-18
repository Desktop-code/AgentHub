package com.agenthub.runtime.application.router;

import com.agenthub.runtime.domain.service.FixedSequenceContext;

import java.util.List;

/**
 * 交回修复 / 复检的模型输入文案。所属域：runtime 的 application（MA 专用）。
 *
 * <p>纯字符串拼装，不调模型、不改写检查或交付者已经写出的结论。
 * 「只修复未满足条件」靠三件事落地：
 * <ol>
 *   <li>把检查列出的未满足条件逐条原样给交付者；</li>
 *   <li>同时给出它上一轮自己的成文结论与产物路径，明确「已通过的部分不要重写」；</li>
 *   <li>复检时把交付者本轮的修复产出原样交给检查，要求只按原条件复核。</li>
 * </ol>
 *
 * <p>用户可见口径统一为「修复」：喂给模型的输入也不能出现「补课」，
 * 否则模型会把这个词照抄进交付物正文。
 *
 * <p>所有长正文沿用 {@link FixedSequenceContext} 的单步上限，避免一次次打回把上下文撑爆。
 */
public final class GateReworkTexts {

    /** 单条未满足条件的展示上限；结构化结论侧已截断，这里再兜一次 */
    private static final int UNMET_DISPLAY_LIMIT = 300;
    /** 复检时交付者产出的展示上限 */
    private static final int DELIVERABLE_LIMIT = FixedSequenceContext.SINGLE_STEP_LIMIT;

    private GateReworkTexts() {
    }

    /**
     * 交付者修复输入：任务 + 上一轮产出 + 检查列出的缺口。
     *
     * @param task               原始任务 / 本步子问
     * @param previousDeliverable 交付者上一轮的成文结论
     * @param gateLabel          检查角色展示名
     * @param unmet              未满足条件
     * @param artifacts          交付者上一轮写出的产物文件名
     * @return 非空输入文本
     */
    public static String reworkInput(String task, String previousDeliverable, String gateLabel,
                                     List<String> unmet, List<String> artifacts) {
        StringBuilder text = new StringBuilder();
        text.append("本轮问题：\n").append(safe(task)).append("\n\n");
        text.append("【本轮是检查未通过后的修复】\n");
        text.append("检查角色「").append(safeLabel(gateLabel)).append("」只放行满足全部条件的交付。\n");
        text.append("你上一轮已经写出的内容如下；已经满足的部分不要整份重写，只修复下面的缺口。\n\n");
        text.append("【你上一轮的成文结论】\n").append(clip(safe(previousDeliverable), DELIVERABLE_LIMIT)).append("\n\n");
        if (artifacts != null && !artifacts.isEmpty()) {
            text.append("【你上一轮的产物】\n").append(String.join("、", artifacts)).append("\n\n");
        }
        text.append("【检查列出的未满足条件】\n").append(unmetBlock(unmet)).append("\n\n");
        text.append("请只针对上述未满足条件修改 / 修复，保留已通过的部分；");
        text.append("不要向用户提问，也不要重新开头写一份完全不同的实现。直接交卷。");
        return text.toString();
    }

    /**
     * 检查复检输入：上一轮判定 + 未满足条件 + 交付者本轮修复产出。
     *
     * @param task              原始任务 / 本步子问
     * @param previousGateText  检查上一轮的成文结论
     * @param unmet             上一轮列出的未满足条件
     * @param deliverable       交付者本轮修复后的成文结论
     * @param delivererLabel    交付者展示名
     * @param artifacts         交付者本轮写出的产物文件名
     * @return 非空输入文本
     */
    public static String recheckInput(String task, String previousGateText, List<String> unmet,
                                      String deliverable, String delivererLabel, List<String> artifacts) {
        StringBuilder text = new StringBuilder();
        text.append("本轮问题：\n").append(safe(task)).append("\n\n");
        text.append("【复检】\n");
        text.append("你上一轮判定不通过。现在「").append(safeLabel(delivererLabel))
                .append("」已按缺口修复，请只按下面这份条件复核，不要另立新标准。\n\n");
        text.append("【你上一轮的结论】\n").append(clip(safe(previousGateText), DELIVERABLE_LIMIT)).append("\n\n");
        text.append("【上一轮列出的未满足条件】\n").append(unmetBlock(unmet)).append("\n\n");
        text.append("【").append(safeLabel(delivererLabel)).append("本轮的修复产出】\n")
                .append(clip(safe(deliverable), DELIVERABLE_LIMIT)).append("\n\n");
        if (artifacts != null && !artifacts.isEmpty()) {
            text.append("【本轮产物】\n").append(String.join("、", artifacts)).append("\n\n");
        }
        text.append("逐条核对：全部满足则 verdict=PASS；仍有缺口则 verdict=FAIL，并在 unmet 里只列仍未满足的条件；"
                + "若任务本身可能被理解错了，verdict=NEED_USER 并在 reason 里写清要向用户确认什么。");
        return text.toString();
    }

    /**
     * 只选定交付方式之后，让检查按本轮已经交付的内容继续。
     *
     * <p>输入里不放用户刚选的那句选项，也不重复刚才的问句：那两样拼回去，
     * 同一位会把「怎么交付」再问一遍。没有可核对正文时要求给出结构化不通过，
     * 随后仍由闸门策略决定是否交回，这里不另写派工。
     *
     * @param task           原始任务 / 本步子问
     * @param deliverable    本轮交付者已经写出的正文；可空
     * @param delivererLabel 交付者展示名
     * @param artifacts      本轮产物文件名；可空
     * @return 非空输入文本
     */
    public static String continueWithDelivered(String task, String deliverable, String delivererLabel,
                                               List<String> artifacts) {
        String body = safe(deliverable);
        StringBuilder text = new StringBuilder();
        text.append("本轮问题：\n").append(safe(task)).append("\n\n");
        text.append("【继续原来的检查】\n");
        text.append("用户只选定了交付方式，没有在这次选择里提供新材料，也没有承诺下一条自己贴上。\n");
        text.append("不要再询问材料如何提供，不要等用户再贴一份。请只根据下面这份本轮已经交付的内容继续原来的检查。\n\n");
        text.append("【").append(labelOr(delivererLabel, "交付者")).append("本轮已交付的内容】\n");
        if (body.isEmpty()) {
            text.append("（本轮交付里没有可核对正文）\n\n");
        } else {
            text.append(clip(body, DELIVERABLE_LIMIT)).append("\n\n");
        }
        if (artifacts != null && !artifacts.isEmpty()) {
            text.append("【本轮产物】\n").append(String.join("、", artifacts)).append("\n\n");
        }
        text.append("给出结构化结论：有可核对内容则按原标准 verdict=PASS 或 FAIL；");
        text.append("没有可核对正文则 verdict=FAIL，并在 unmet 里列出缺了什么。不要向用户提问。");
        return text.toString();
    }

    /**
     * 交回修复的机械短交接：方案主对这一句负责，不调模型、不改写检查结论。
     *
     * @param delivererLabel 被交回的交付者展示名
     * @return 如「未通过检查，交回游戏实现」
     */
    public static String reworkLine(String delivererLabel) {
        return "未通过检查，交回" + labelOr(delivererLabel, "交付者");
    }

    /**
     * 修复后回闸门复检的机械短交接。
     *
     * @param gateLabel 闸门角色展示名
     * @return 如「修复完成，交给游戏体验检查复检」
     */
    public static String recheckLine(String gateLabel) {
        return "修复完成，交给" + labelOr(gateLabel, "检查") + "复检";
    }

    /**
     * 缺结论停等后用户选「让检查重新检查」的机械短交接。
     *
     * <p>不写「修复完成」：这一轮没有交付者修复，只是检查自己再跑一次。
     * 前端按「重新检查」认新访次，把上一张停等卡和这次结论卡分开。
     *
     * @param gateLabel 闸门角色展示名
     * @return 如「重新检查 · 游戏体验检查」
     */
    public static String retryCheckLine(String gateLabel) {
        return "重新检查 · " + labelOr(gateLabel, "检查");
    }

    /**
     * @param unmet 未满足条件
     * @return 带序号的逐条清单；空时给一句明确占位
     */
    private static String unmetBlock(List<String> unmet) {
        if (unmet == null || unmet.isEmpty()) {
            return "（检查没有列出具体条件）";
        }
        StringBuilder block = new StringBuilder();
        int index = 0;
        for (String item : unmet) {
            String text = safe(item);
            if (text.isEmpty()) {
                continue;
            }
            index++;
            block.append(index).append(". ").append(clip(text, UNMET_DISPLAY_LIMIT)).append('\n');
        }
        return index == 0 ? "（检查没有列出具体条件）" : block.toString().trim();
    }

    private static String safe(String text) {
        return text == null ? "" : text.trim();
    }

    private static String safeLabel(String label) {
        return label == null || label.isBlank() ? "检查" : label.trim();
    }

    /**
     * 展示名兜底：闸门默认叫「检查」，交付者默认叫「交付者」，都不拼空串。
     *
     * @param label    展示名
     * @param fallback 缺省名
     * @return 非空展示名
     */
    private static String labelOr(String label, String fallback) {
        return label == null || label.isBlank() ? fallback : label.trim();
    }

    private static String clip(String text, int limit) {
        if (text.length() <= limit) {
            return text;
        }
        return text.substring(0, limit) + "…";
    }
}
