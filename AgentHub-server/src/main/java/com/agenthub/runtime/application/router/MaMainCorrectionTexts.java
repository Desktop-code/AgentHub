package com.agenthub.runtime.application.router;

import com.agenthub.runtime.domain.model.AgentChoice;

import java.util.List;

/**
 * 「主及时纠错」的提示词、短交接文案与停等选项。所属域：runtime 的 application（MA 专用）。
 *
 * <p>本类只放文案与结构化契约，不调用模型、不读库。硬约束：
 * <ul>
 *   <li>提示词要求模型只回一个 JSON：结论 + 原因；平台直接解析，不从正文猜；</li>
 *   <li>判严重偏离的门槛写清：只有明显做了另一件事、或关键目标完全没对上才算；
 *       质量瑕疵、缺一两项细验收交给后面的检查角色，不在这里打回；</li>
 *   <li>对话里只出短交接或停等问句，不出长审稿；不改写子 Agent 的结论。</li>
 * </ul>
 */
public final class MaMainCorrectionTexts {

    /** 「任务可能理解有误」：只纠正这次指出的偏离。 */
    public static final String OPTION_PATCH = "patch";

    /** 「任务可能理解有误」：整份重做。 */
    public static final String OPTION_REDO = "redo";

    /** 主纠错到顶：再交回一次。 */
    public static final String OPTION_AGAIN = "again";

    /** 主纠错到顶 / 缺结论到顶：先停下，用户补充要求后再继续。 */
    public static final String OPTION_ADJUST = "adjust";

    /** 判定输入里交卷正文的最大字符数：只取开头足够判断的篇幅，避免把整份代码灌进判定调用。 */
    private static final int DELIVERABLE_LIMIT = 6000;

    private MaMainCorrectionTexts() {
    }

    /**
     * 判定模型的系统提示：角色、门槛与唯一输出契约。
     *
     * @return 系统提示词
     */
    public static String systemPrompt() {
        return """
                你是本轮多智能体协作的方案主。你只做一件事：看完一位成员刚交的卷，判断它是否「严重偏离」本轮任务。
                你不是实现者，也不是验收者；不要改写、评价或重写对方的产出，不要替检查角色做细验收。

                只输出一个 JSON 对象，不要代码块、不要前后解释：
                {"verdict":"NO_DEVIATION|SEVERE_DEVIATION|TASK_MISUNDERSTOOD","reason":"一句话说明"}

                判定口径：
                - NO_DEVIATION：交付物针对的就是本轮任务；有质量瑕疵、缺一两项细验收、写法不同，都算这一档。reason 可留空。
                - SEVERE_DEVIATION：交付物明显在做另一件事，或关键目标完全没对上（例如要求做井字棋，却交了一份无关页面 / 另一款游戏）。
                - TASK_MISUNDERSTOOD：偏离大到很可能是任务本身被理解错了（需求歧义、目标对象搞错），这时不应擅自打回。
                - 只有在「严重偏离」或「理解有误」时才写具体偏离点；reason 不超过 80 字，不要写审稿长文。
                """;
    }

    /**
     * 判定模型的用户侧输入：任务 + 刚交卷的成员 + 交卷正文。
     *
     * @param task        本轮用户原任务
     * @param label       刚交卷成员的展示名
     * @param deliverable 该成员刚交出的正文
     * @return 用户侧输入
     */
    public static String judgeInput(String task, String label, String deliverable) {
        String body = clip(deliverable, DELIVERABLE_LIMIT);
        return "本轮任务：\n" + safe(task) + "\n\n刚交卷的成员：" + safe(label)
                + "\n\n交卷内容：\n" + body;
    }

    /**
     * 没有严重偏离时的短交接：把名单下一位带上场。
     *
     * @param nextLabel 下一位成员展示名
     * @return 一句话交接
     */
    public static String alignedLine(String nextLabel) {
        return "无严重偏离，交给" + safe(nextLabel);
    }

    /**
     * 严重偏离时的短交接：交回刚刚交卷的已上场成员。
     *
     * @param label 被交回成员展示名
     * @return 一句话交接
     */
    public static String deviationLine(String label) {
        return "存在严重偏离，交回" + safe(label);
    }

    /**
     * 修复一轮后仍严重偏离：再署一句短交接，不换人。
     *
     * @param label 被交回成员展示名
     * @return 一句话交接
     */
    public static String deviationAgainLine(String label) {
        return "仍有严重偏离，请" + safe(label) + "再修复一轮";
    }

    /**
     * 交回修复时的模型输入：只给任务、上一版交卷与偏离点，要求只修复偏离。
     *
     * @param task           本轮任务
     * @param previousAnswer 该成员上一版交卷
     * @param reasons        方案主指出的偏离点
     * @return 交给同一成员的输入
     */
    public static String fixInput(String task, String previousAnswer, List<String> reasons) {
        String points = reasons == null || reasons.isEmpty()
                ? "（未给出具体偏离点）"
                : String.join("；", reasons.stream().filter(item -> item != null && !item.isBlank()).toList());
        return "本轮任务：\n" + safe(task)
                + "\n\n你上一版交卷的内容：\n" + clip(previousAnswer, DELIVERABLE_LIMIT)
                + "\n\n方案主指出的严重偏离：" + points
                + "\n\n请只针对上述偏离修复一版交卷：保留已经正确的部分，不要整份重写，也不要扩大范围。";
    }

    /**
     * 「任务可能理解有误」的停等选项：走现有 MA 选项卡，点选后从同一计划继续。
     *
     * @param label  刚交卷成员展示名
     * @param reason 为什么怀疑理解有误
     * @return 等待态选项
     */
    public static AgentChoice misunderstoodChoice(String label, String reason) {
        String question = "「" + safe(label) + "」的交付可能没有对上任务："
                + (reason == null || reason.isBlank() ? "目标或范围存在歧义" : reason)
                + "。接下来怎么处理？";
        return AgentChoice.of(question, List.of(
                new AgentChoice.Option(OPTION_PATCH, "请只纠正这次指出的偏离，其余部分保持不动继续交卷"),
                new AgentChoice.Option(OPTION_REDO, "请整份重做一次，仍然围绕本轮任务")));
    }

    /**
     * 主纠错到顶仍严重偏离时的停等选项：不自动换人，也不无限循环。
     *
     * <p>选项文案就是续跑时交给该成员的输入，所以写成可直接执行的短要求；
     * 用户点「再交回一次」后该成员会按这句话补一版，若仍严重偏离就再次停下问用户。
     *
     * @param label  被反复交回的成员展示名
     * @param rounds 已用的主纠错次数
     * @param reason 最后一轮的偏离说明
     * @return 等待态选项
     */
    public static AgentChoice exhaustedChoice(String label, int rounds, String reason) {
        String question = "「" + safe(label) + "」已连续被主纠错 " + Math.max(1, rounds)
                + " 次，仍判断存在严重偏离："
                + (reason == null || reason.isBlank() ? "交付物仍不是本轮任务" : reason)
                + "。要继续交回，还是先停下调整？";
        return AgentChoice.of(question, List.of(
                new AgentChoice.Option(OPTION_AGAIN, "请再交一版，只针对上面指出的偏离修复到位"),
                new AgentChoice.Option(OPTION_ADJUST, "先停下，我补充要求后再继续")));
    }

    private static String safe(String raw) {
        return raw == null ? "" : raw.trim();
    }

    private static String clip(String raw, int limit) {
        String text = raw == null ? "" : raw.trim();
        if (text.length() <= limit) {
            return text;
        }
        return text.substring(0, limit) + "\n…（已截断）";
    }
}
