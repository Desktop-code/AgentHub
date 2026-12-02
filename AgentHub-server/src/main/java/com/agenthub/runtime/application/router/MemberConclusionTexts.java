package com.agenthub.runtime.application.router;

import com.agenthub.runtime.domain.model.AgentChoice;

import java.util.List;

/**
 * 名单成员缺结论时的停等文案。所属域：runtime 的 application（MA 专用）。
 *
 * <p>设计 / 实现 / 点评 / 说明都走这一张卡：缺的是成员自己的一句话结论，不是闸门的验收结果。
 *
 * <p>和检查缺结论分开写：不能套用「检查没有给出可执行的验收结论」。
 * 选项是「再补一次 / 先停在这里」；「先停」与用户说「不做了」仍走现有停等收口。
 * 「再补一次」的 id 与检查的「重新检查」不同，续跑才不会把设计拉去当检查。
 */
public final class MemberConclusionTexts {

    /** 再补一次：拉回当前这位成员，不重新路由 */
    public static final String OPTION_REFILL = "refill";

    private MemberConclusionTexts() {
    }

    /**
     * 这位成员没有给出结论时的问句和选项。
     *
     * @param memberLabel    成员展示名
     * @param missingRetries 同一处已经「再补一次」过的次数
     * @return 可点选项；到顶后不再只剩会空转的「再补一次」
     */
    public static AgentChoice missingChoice(String memberLabel, int missingRetries) {
        String name = memberLabel == null || memberLabel.isBlank() ? "这位成员" : memberLabel.trim();
        if (missingRetries >= GateReworkPolicy.DEFAULT_MISSING_RETRIES) {
            return AgentChoice.of(name + "多次仍没有给出结论，请补充要求或先停在这里。", List.of(
                    new AgentChoice.Option(GateReworkPolicy.OPTION_ADJUST, "我补充要求后再补"),
                    new AgentChoice.Option(GateReworkPolicy.OPTION_HOLD, "先停在这里")));
        }
        return AgentChoice.of(name + "没有给出结论，是否让这位成员再补一次？", List.of(
                new AgentChoice.Option(OPTION_REFILL, "再补一次"),
                new AgentChoice.Option(GateReworkPolicy.OPTION_HOLD, "先停在这里")));
    }

    /**
     * 用户是否点了「再补一次」。
     *
     * <p>不认「重新检查」：那是检查缺结论的续跑，目标是检查而不是这位成员。
     *
     * @param choice    当前停等选项
     * @param optionId  点选 id
     * @param replyText 展示文案；可空
     * @return true 表示应按缺结论把当前成员再拉回来，并累加重试次数
     */
    public static boolean isRefillOption(AgentChoice choice, String optionId, String replyText) {
        String id = optionId == null ? "" : optionId.trim();
        if (OPTION_REFILL.equalsIgnoreCase(id)) {
            return true;
        }
        if (choice == null || choice.find(OPTION_REFILL).isEmpty()) {
            return false;
        }
        String label = choice.find(OPTION_REFILL).map(AgentChoice.Option::label).orElse("").trim();
        String text = replyText == null ? "" : replyText.trim();
        // 只认这张卡上的「再补一次」。普通答复里碰巧出现这几个字，不能当成再补
        return !label.isEmpty() && label.equals(text);
    }
}
