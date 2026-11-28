package com.agenthub.runtime.domain.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 等待卡用户自填回复的「停 / 答」规则判定。所属域：runtime 的 domain service。
 *
 * <p>只做纯文本规则，不调模型、不读写会话。调用方（{@code MaReplyResumer}）先用它分流：
 * <ul>
 *   <li>{@link Verdict#STOP}：整句就是「不做了 / 停止 / 取消 / 结束 / 算了 / 退出」这类停用意图；</li>
 *   <li>{@link Verdict#ANSWER}：明显是在回答当前问题，或带具体改动 / 要求；</li>
 *   <li>{@link Verdict#UNSURE}：短语气词、含糊回复，规则吃不准，交由模型兜底。</li>
 * </ul>
 *
 * <p>硬边界：
 * <ul>
 *   <li>只认「整句都是停用句」；「先不做音效，加悔棋」这种带具体改动的句子必须判为答复，
 *       不能因为出现「不做」就误杀；</li>
 *   <li>不解析选项 id、不写事件；点选已列选项由调用方先拦掉，不进本类；</li>
 *   <li>无状态、纯函数，可在请求线程内直接调用。</li>
 * </ul>
 */
public final class MaWaitStopIntent {

    /** 规则判定结果。 */
    public enum Verdict {
        /** 整句表达停止 / 结束，本轮应直接收口 */
        STOP,
        /** 明显是在回答当前问题，按答复继续 */
        ANSWER,
        /** 规则吃不准，需要模型兜底 */
        UNSURE
    }

    /** 语句切分：按中英文标点与空白拆成短句，任一句不是停用句就不算「整句停止」。 */
    private static final Pattern CLAUSE_SEPARATOR = Pattern.compile("[\\s，,。.！!？?；;、~]+");

    /**
     * 停用短句。只匹配「这一句本身就是停用意图」，不匹配句子中间的否定词。
     *
     * <p>刻意不写裸「不」：避免把「不接受红色」「不要音效」误判成停止。
     */
    private static final Pattern STOP_CLAUSE = Pattern.compile(
            "^(?:那|就|先)?(?:不做了|不干了|不弄了|不搞了|不玩了|算了|不用了|不要了|别做了|别弄了|别跑了"
                    + "|停(?:止|下|一停|吧|了)?"
                    + "|取消(?:掉|本轮|这一轮|这个任务|任务)?"
                    + "|结束(?:本轮|这一轮|这个任务|任务|吧|了)?"
                    + "|退出(?:本轮|这一轮|这个任务|任务)?"
                    + "|放弃(?:吧|了)?|中止|终止|就此结束|到此为止|就到这里|先到这里|先这样吧"
                    + "|不要再继续了|不继续了|收工|拉倒|散了吧"
                    + "|就(?:这样|这么)吧)"
                    + "(?:了|吧|啊|呀|哦|呢|啦|嘛|哈|呗|的)*$");

    /** 附在停用句后面的礼貌 / 应声，不应把整句从「停止」拉成「答复」。 */
    private static final Pattern COURTESY_CLAUSE = Pattern.compile(
            "^(?:谢谢|谢了|多谢|辛苦了|好的|好|行|可以|嗯|嗯嗯|知道了|明白了)(?:了|啊|呀|哦|呢|啦|嘛|哈|呗)*$");

    /** 明确肯定答复：不交给模型，省一次出站。 */
    private static final Set<String> AFFIRMATIVE = Set.of(
            "好", "好的", "行", "可以", "没问题", "同意", "确认", "是", "对", "嗯嗯", "ok");

    private MaWaitStopIntent() {
    }

    /**
     * 规则判定用户自填回复。
     *
     * @param text         用户原文；可空
     * @param optionLabels 当前等待卡已列选项文案；点选这些文案应视为答复而不是停止
     * @return 规则结论；{@link Verdict#UNSURE} 才需要调用模型
     */
    public static Verdict rule(String text, List<String> optionLabels) {
        String raw = normalize(text);
        if (raw.isEmpty()) {
            return Verdict.ANSWER;
        }
        // 点选已列选项：一律按现有逻辑继续，不进入停用判定
        if (optionLabels != null && optionLabels.stream()
                .map(MaWaitStopIntent::normalize)
                .anyMatch(raw::equals)) {
            return Verdict.ANSWER;
        }
        List<String> clauses = clausesOf(raw);
        if (clauses.isEmpty()) {
            return Verdict.ANSWER;
        }
        boolean anyStop = clauses.stream().anyMatch(MaWaitStopIntent::isStopClause);
        if (anyStop && clauses.stream().allMatch(MaWaitStopIntent::isStopOrCourtesy)) {
            // 整句都是停用句（可带「谢谢」这类礼貌语）：直接停
            return Verdict.STOP;
        }
        if (anyStop) {
            /*
             * 有停用句、但还有别的内容（例如「先不做音效，加悔棋」）：
             * 这是带具体改动的答复，不是整句停止。规则直接判答复，避免模型误杀。
             */
            return Verdict.ANSWER;
        }
        // 没有停用词：短语气词 / 含糊回复交给模型，其余按明显答复继续
        return isAmbiguous(raw) ? Verdict.UNSURE : Verdict.ANSWER;
    }

    /**
     * @param text 用户原文；可空
     * @return 去首尾空白 + 小写化后的文本
     */
    private static String normalize(String text) {
        return text == null ? "" : text.trim().toLowerCase(Locale.ROOT);
    }

    /**
     * 按标点与空白拆句；空片段丢弃。
     *
     * @param raw 已归一文本
     * @return 非空短句列表
     */
    private static List<String> clausesOf(String raw) {
        List<String> clauses = new ArrayList<>();
        for (String part : CLAUSE_SEPARATOR.split(raw)) {
            if (part != null && !part.isBlank()) {
                clauses.add(part.trim());
            }
        }
        return clauses;
    }

    /**
     * @param clause 单个短句
     * @return true 表示这一句本身表达停止
     */
    private static boolean isStopClause(String clause) {
        return STOP_CLAUSE.matcher(clause).matches();
    }

    /**
     * @param clause 单个短句
     * @return true 表示停用句，或只是「谢谢 / 好的」这类不改变语义的附言
     */
    private static boolean isStopOrCourtesy(String clause) {
        return isStopClause(clause) || COURTESY_CLAUSE.matcher(clause).matches();
    }

    /**
     * 规则吃不准的短回复：去掉标点后不超过 2 个码点，且不是明确肯定答复。
     *
     * <p>例如「嗯」「随便」「不」交给模型；「可以」「好的」这类明确肯定直接当答复。
     *
     * @param raw 已归一文本
     * @return true 表示建议调用模型兜底
     */
    private static boolean isAmbiguous(String raw) {
        String compact = CLAUSE_SEPARATOR.matcher(raw).replaceAll("");
        if (AFFIRMATIVE.contains(compact)) {
            return false;
        }
        return compact.codePointCount(0, compact.length()) <= 2;
    }
}
