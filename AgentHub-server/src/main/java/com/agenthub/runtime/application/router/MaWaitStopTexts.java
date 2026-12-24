package com.agenthub.runtime.application.router;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 等待卡回复判定的提示词与结果解析。所属域：runtime 的 application（MA 专用）。
 *
 * <p>模型只回答一件事：用户这句是「结束本轮」还是「当作答复继续」。提示词明确禁止
 * 写交接短句、规划下一步、改名单；正文是机器 JSON，平台直接读，不流进对话。
 */
public final class MaWaitStopTexts {

    /** 单次判定输入上限：用户原话通常很短，超长截断避免拖慢判定。 */
    private static final int INPUT_MAX_CHARS = 600;

    /** 模型输出里的 decision 字段。契约值可以带下划线。 */
    private static final Pattern DECISION = Pattern.compile(
            "\"decision\"\\s*:\\s*\"([A-Za-z_]+)\"", Pattern.CASE_INSENSITIVE);

    /** 回答内容判定：用户明确承诺自己在下一条消息里提供材料。 */
    private static final String NEXT_MESSAGE = "NEXT_MESSAGE";
    /** 回答内容判定：只选定交付方式，材料不在这次选择里，也不是下一条自己来贴。 */
    private static final String ROUND = "ROUND";
    /** 回答内容判定：这次选择本身就是材料或可执行的决定。 */
    private static final String CONTENT = "CONTENT";

    private MaWaitStopTexts() {
    }

    /**
     * @return 判定系统提示；只输出 JSON 契约，不写任何交接文案
     */
    public static String systemPrompt() {
        return """
                你是平台内部的「等待卡回复判定器」。只做一件事：判断用户这句话是「结束本轮」还是「当作答复继续」。
                输出且只输出 JSON：{"decision":"STOP"} 或 {"decision":"ANSWER"}。
                判定口径：
                - STOP：整句表达不做了、停止、取消、结束、算了、不用了、不要了、停吧、退出。
                - ANSWER：用户在回答当前问题，或给出一种实现、一个具体改动、一条补充要求。
                - 即使句子里出现「不做…」，只要同时还给出了具体改动或要求，也算 ANSWER。
                不要解释，不要写交接句，不要规划下一步，不要改成员名单。
                """;
    }

    /**
     * 拼一次判定输入。
     *
     * @param question 当前等待的问句；可空
     * @param options  当前可点选项文案；可空
     * @param reply    用户自填原文
     * @return 送给模型的用户侧文本
     */
    public static String judgeInput(String question, List<String> options, String reply) {
        StringBuilder text = new StringBuilder();
        text.append("【当前问题】\n").append(clip(question)).append('\n');
        if (options != null && !options.isEmpty()) {
            text.append("\n【当前可点选项】\n").append(String.join(" / ", options)).append('\n');
        }
        text.append("\n【用户这句话】\n").append(clip(reply));
        return text.toString();
    }

    /**
     * 解析模型输出：优先读 decision 字段，缺失时退回原文里的 STOP 标记。
     *
     * @param reply 模型原文；可空
     * @return true 表示结束本轮
     */
    public static boolean isStop(String reply) {
        String text = reply == null ? "" : reply.trim();
        if (text.isEmpty()) {
            return false;
        }
        Matcher matcher = DECISION.matcher(text);
        if (matcher.find()) {
            return "STOP".equalsIgnoreCase(matcher.group(1).trim());
        }
        String upper = text.toUpperCase(Locale.ROOT);
        if (upper.contains("ANSWER") || upper.contains("CONTINUE")) {
            return false;
        }
        return upper.contains("STOP")
                || text.contains("结束本轮")
                || text.contains("停止")
                || text.contains("取消");
    }

    /**
     * 回答内容判定的三种结论。所属域：runtime。
     *
     * <p>平台只读这个枚举，不按选项文案做词语匹配。
     */
    public enum AnswerArrival {
        /** 这次选择本身就是材料，或已经是可执行的决定 */
        CONTENT,
        /** 用户明确承诺自己在下一条消息里把材料交上来 */
        NEXT_MESSAGE,
        /** 只选定交付方式：材料不在这次选择里，也不是承诺下一条自己来贴 */
        ROUND,
        /** 没有给出契约结论（空输出、失败、被拦下） */
        UNDECIDED
    }

    /**
     * 回答内容判定的系统提示。
     *
     * <p>只回答一件事：这次选择是材料本身、用户承诺下一条自己提供，还是只选定了交付方式。
     * 不能按「稍后 / 下一条」这类字样机械判定，也不能把真正的选择（方案、通过、数量等）
     * 误判成「还没给」。只选定交付方式不是用户承诺自己下一条来贴。
     * 正文是机器 JSON，平台直接读，不流进对话。
     *
     * @return 判定系统提示；只输出 JSON 契约
     */
    public static String answerReadySystemPrompt() {
        return """
                你是平台内部的「回答内容判定器」。只做一件事：判断用户这次选择属于下面哪一种。
                输出且只输出 JSON：{"decision":"CONTENT"} 或 {"decision":"NEXT_MESSAGE"} 或 {"decision":"ROUND"}。
                判定口径：
                - NEXT_MESSAGE：用户明确承诺材料由自己在下一条消息里提供。只说明稍后提供、下一条消息再发、先准备一下再交给你，都算 NEXT_MESSAGE。
                - ROUND：这次选择只选定了交付渠道、方式或时机。所要的材料不在这次选择里，而且用户没有承诺自己下一条把材料交上来。
                - CONTENT：这次选择本身就是对当前问题的回答：已经包含所要的材料，或已经作出可直接执行的决定（选定方案、确认通过或否决、给出数量 / 范围 / 风格 / 改动）。
                - 只选定怎么交付、何时交付，不是 CONTENT，也不是 NEXT_MESSAGE。
                - 用户明确说下一条自己提供材料，不是 ROUND。
                - 不要因为选项里出现「稍后 / 下一条 / 还没」等字样就机械判成 NEXT_MESSAGE；要看用户是不是在承诺自己接下来交材料。
                - 不要因为选项很短就判成 NEXT_MESSAGE 或 ROUND；短选项也可能是完整决定。
                不要解释，不要写交接句，不要规划下一步，不要改成员名单。
                """;
    }

    /**
     * 拼一次回答内容判定输入。
     *
     * @param question 当前等待的问句；可空
     * @param options  当前可点选项文案；可空
     * @param reply    用户这次选择 / 答复原文
     * @return 送给模型的用户侧文本
     */
    public static String answerReadyInput(String question, List<String> options, String reply) {
        return judgeInput(question, options, reply);
    }

    /**
     * 模型原文里有没有给出契约里的两种结论之一。
     *
     * <p>没给出时不能当成 {@code CONTENT} 或 {@code ROUND}。调用方对空输出按未判定处理，
     * 不能因为输出是空的、被拦下或不成 JSON 就立刻续跑，也不能当成只选定了交付方式。
     *
     * @param reply 模型原文；可空
     * @return true 表示能读出 CONTENT、NEXT_MESSAGE 或 ROUND
     */
    public static boolean hasAnswerReadyDecision(String reply) {
        return arrivalOf(reply) != AnswerArrival.UNDECIDED;
    }

    /**
     * 读出回答内容判定的契约结论。
     *
     * <p>只认 decision 字段里的三个标记。读不出契约时是 {@link AnswerArrival#UNDECIDED}，
     * 不能理解成内容已经到了，也不能理解成只选定了交付方式。
     *
     * @param reply 模型原文；可空
     * @return 三种结论之一；没有契约时为未判定
     */
    public static AnswerArrival arrivalOf(String reply) {
        String text = reply == null ? "" : reply.trim();
        if (text.isEmpty()) {
            return AnswerArrival.UNDECIDED;
        }
        Matcher matcher = DECISION.matcher(text);
        if (matcher.find()) {
            return arrivalToken(matcher.group(1));
        }
        String upper = text.toUpperCase(Locale.ROOT);
        if (upper.contains(NEXT_MESSAGE)) {
            return AnswerArrival.NEXT_MESSAGE;
        }
        if (upper.contains(ROUND)) {
            return AnswerArrival.ROUND;
        }
        if (upper.contains(CONTENT)) {
            return AnswerArrival.CONTENT;
        }
        return AnswerArrival.UNDECIDED;
    }

    /**
     * 解析回答内容判定结果。
     *
     * <p>只有明确判成 {@code NEXT_MESSAGE} 才返回 true。{@code ROUND} 不是等待用户下一条，
     * 读不出契约时也返回 false；调用方必须先用 {@link #hasAnswerReadyDecision}
     * 排除空输出，不能把 false 理解成内容已经到了。
     *
     * @param reply 模型原文；可空
     * @return true 表示用户明确承诺自己在下一条消息里提供材料
     */
    public static boolean awaitsNextMessage(String reply) {
        return arrivalOf(reply) == AnswerArrival.NEXT_MESSAGE;
    }

    /**
     * 读选项上的结构化到达标记。
     *
     * <p>只认 {@code CONTENT} / {@code NEXT_MESSAGE} / {@code ROUND}。
     * 空值或认不出时返回空，调用方应改走模型判定，不能把「没有标记」当成未判定去停等。
     *
     * @param mark 选项上的 arrival 字段；可空
     * @return 三种结论之一；没有可用标记时为空
     */
    public static Optional<AnswerArrival> markedArrival(String mark) {
        AnswerArrival arrival = arrivalToken(mark);
        if (arrival == AnswerArrival.UNDECIDED) {
            return Optional.empty();
        }
        return Optional.of(arrival);
    }

    /**
     * @param token decision 字段的原文
     * @return 对应结论；认不出时为未判定
     */
    private static AnswerArrival arrivalToken(String token) {
        if (token == null) {
            return AnswerArrival.UNDECIDED;
        }
        if (NEXT_MESSAGE.equalsIgnoreCase(token.trim())) {
            return AnswerArrival.NEXT_MESSAGE;
        }
        if (ROUND.equalsIgnoreCase(token.trim())) {
            return AnswerArrival.ROUND;
        }
        if (CONTENT.equalsIgnoreCase(token.trim())) {
            return AnswerArrival.CONTENT;
        }
        return AnswerArrival.UNDECIDED;
    }

    /**
     * @param value 原文；可空
     * @return 去空白并截断后的文本
     */
    private static String clip(String value) {
        String text = value == null ? "" : value.trim();
        if (text.length() <= INPUT_MAX_CHARS) {
            return text;
        }
        return text.substring(0, INPUT_MAX_CHARS) + "…";
    }
}
