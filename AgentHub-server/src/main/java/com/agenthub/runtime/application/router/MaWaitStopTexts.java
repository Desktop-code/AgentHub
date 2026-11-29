package com.agenthub.runtime.application.router;

import java.util.List;
import java.util.Locale;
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

    /** 模型输出里的 decision 字段。 */
    private static final Pattern DECISION = Pattern.compile(
            "\"decision\"\\s*:\\s*\"([A-Za-z]+)\"", Pattern.CASE_INSENSITIVE);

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
