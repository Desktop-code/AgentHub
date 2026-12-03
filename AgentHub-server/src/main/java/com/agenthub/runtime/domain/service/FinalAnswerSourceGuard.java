package com.agenthub.runtime.domain.service;

/**
 * 终答里的「源码回显」守卫。所属域：runtime。
 *
 * <p>为什么需要：写文件类工具成功后，模型仍常在终答末尾再贴一遍整份源码
 * （「源码：」+ 一大段 ```html … ```）。工具已经落盘，正文再贴一份既让卡片变长，
 * 也让用户在长代码里找交付说明。思考里起草源码是允许的，这里只处理终答。
 *
 * <p>判定刻意保守，宁可少删不可误删：
 * <ul>
 *   <li>本轮必须真的写出过文件（{@code writtenFiles > 0}）；</li>
 *   <li>只处理**末尾**的完整代码围栏块（闭合围栏之后没有其它正文）；</li>
 *   <li>代码体长度必须够大（{@link #MIN_ECHO_CHARS}），短片段 / 示例不动。</li>
 * </ul>
 *
 * <p>线程安全：无状态静态方法。
 */
public final class FinalAnswerSourceGuard {

    /** 判定为「整份源码回显」的最小代码体长度：交付说明里的小片段远达不到这个量 */
    public static final int MIN_ECHO_CHARS = 400;

    /** 回显块被替换后的说明：用户仍知道源码在哪 */
    public static final String NOTE = "（完整源码已写入工作区产物，正文不再重复；可在上方文件卡片下载）";

    /** 回显块前常见的引导行：只在长度很短时按引导行处理，避免误删正常交付说明 */
    private static final String[] ECHO_LEADS = {
            "源码", "代码如下", "代码：", "实现代码", "完整代码", "源文件", "文件内容"
    };

    /** 引导行最大长度：超过这个长度就是正常正文，不能整行删 */
    private static final int MAX_LEAD_LINE = 30;

    private FinalAnswerSourceGuard() {
    }

    /**
     * 守卫结果。
     *
     * @param text    清理后的终答
     * @param removed 被摘掉的原文后缀（已推给前端时用于精确撤回；未改动为空串）
     * @param changed 是否真的改动
     */
    public record Result(String text, String removed, boolean changed) {

        /**
         * @return 未改动结果
         */
        static Result unchanged(String answer) {
            return new Result(answer == null ? "" : answer, "", false);
        }
    }

    /**
     * 摘掉终答末尾整份源码回显。
     *
     * @param answer       模型终答；可空
     * @param writtenFiles 本轮写出的文件数；0 表示没写文件，一律不动
     * @return 清理结果；{@link Result#removed()} 是被摘掉的原文后缀
     */
    public static Result guard(String answer, int writtenFiles) {
        if (answer == null || answer.isBlank() || writtenFiles <= 0) {
            return Result.unchanged(answer);
        }
        int[] last = lastFencePair(answer);
        if (last == null) {
            return Result.unchanged(answer);
        }
        int open = last[0];
        int close = last[1];
        // 只处理末尾块：代码围栏之后还有正文时不动，避免把正常说明从中截断
        if (!answer.substring(close + 3).isBlank()) {
            return Result.unchanged(answer);
        }
        int bodyStart = firstCharAfterLine(answer, open + 3);
        if (close - bodyStart < MIN_ECHO_CHARS) {
            return Result.unchanged(answer);
        }
        int cut = open;
        // 退到块前的空行，再尝试摘掉一行很短的引导语（「源码：」「完整代码如下」）
        cut = skipBackWhitespace(answer, cut);
        cut = skipEchoLead(answer, cut);
        String head = answer.substring(0, cut).stripTrailing();
        String removed = answer.substring(cut);
        if (head.isBlank()) {
            return new Result(NOTE, removed, true);
        }
        return new Result(head + "\n\n" + NOTE, removed, true);
    }

    /**
     * 找最后一组配对的代码围栏。
     *
     * @param text 原文
     * @return {开启下标, 闭合下标}；没有完整配对时 null
     */
    private static int[] lastFencePair(String text) {
        int[] found = null;
        int cursor = 0;
        int open = -1;
        while (true) {
            int at = text.indexOf("```", cursor);
            if (at < 0) {
                break;
            }
            if (open < 0) {
                open = at;
            } else {
                found = new int[]{open, at};
                open = -1;
            }
            cursor = at + 3;
        }
        return found;
    }

    /**
     * 围栏开启行之后正文的起点（跳过语言标识那一行）。
     *
     * @param text 原文
     * @param from 开启围栏之后的下标
     * @return 正文起点；没有换行时返回 from
     */
    private static int firstCharAfterLine(String text, int from) {
        int newline = text.indexOf('\n', from);
        return newline < 0 ? from : newline + 1;
    }

    /**
     * 从 cut 往前跳过空白，让被摘掉的片段包含块前空行（前端按「原文后缀」精确匹配撤回）。
     *
     * @param text 原文
     * @param from 起始下标
     * @return 跳空白后的下标
     */
    private static int skipBackWhitespace(String text, int from) {
        int cut = from;
        while (cut > 0 && Character.isWhitespace(text.charAt(cut - 1))) {
            cut--;
        }
        return cut;
    }

    /**
     * 摘掉一行短的源码引导语。只在整行都很短且命中固定词时生效。
     *
     * @param text 原文
     * @param cut  当前切点（已跳过空行）
     * @return 新的切点；不像引导语时原样返回
     */
    private static int skipEchoLead(String text, int cut) {
        if (cut <= 0) {
            return cut;
        }
        int lineStart = text.lastIndexOf('\n', cut - 1) + 1;
        String line = text.substring(lineStart, cut).trim();
        if (line.isEmpty() || line.length() > MAX_LEAD_LINE) {
            return cut;
        }
        for (String lead : ECHO_LEADS) {
            if (line.contains(lead)) {
                return lineStart;
            }
        }
        return cut;
    }
}
