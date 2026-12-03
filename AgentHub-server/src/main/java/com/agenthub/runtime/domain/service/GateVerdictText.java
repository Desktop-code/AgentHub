package com.agenthub.runtime.domain.service;

import com.agenthub.runtime.domain.model.MaGateResult;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 从检查正文 / 结论字段里识别「通过：」「不通过：」起头的可执行验收结论。所属域：runtime。
 *
 * <p>为什么需要这条兜底：闸门结论工具是首选来源，但模型有时直接把结论写在正文或
 * 成员结论字段里（正文仍以「通过：」/「不通过：」起头）。只认工具会让这种已经写出
 * 结论的检查被当成「没有给出可执行结论」停等，用户被迫反复重新检查。
 *
 * <p>识别口径刻意收窄，避免把任意长文当成通过：
 * <ol>
 *   <li>只认<b>行首</b>的「通过：」「不通过：」（允许半角冒号、冒号前空白、行首缩进）；</li>
 *   <li>先看结论字段，再看正文最前面的几条非空行；</li>
 *   <li>必须带原因；空原因不认，超长原因截断展示，避免因为一句写长了又被迫停等；</li>
 *   <li>「不通过」把冒号后的原因同时当作唯一未满足条件，交回修复时至少有缺口可补。</li>
 * </ol>
 *
 * <p>线程安全：无状态，全部为静态纯函数。
 */
public final class GateVerdictText {

    /** 结论展示长度上限：超长原因截断，不因此把已写出的结论当缺结论 */
    public static final int MAX_LINE_LENGTH = 300;

    /**
     * 原始行上限：再长就不是一句结论，而是整段正文。
     *
     * <p>只用来挡住异常巨大的单行；300～2000 字的结论仍认，原因按展示上限截断。
     */
    private static final int MAX_RAW_LINE_LENGTH = 2000;

    /** 正文里最多检查前几条非空行：只接受「起头」的结论，不在长文中间捞 */
    private static final int MAX_LEADING_LINES = 3;

    /** 行首可忽略的 Markdown / 空白修饰 */
    private static final Pattern LEADING_NOISE = Pattern.compile("^[\\s>*_#`\\-]+");

    /** 行尾可忽略的强调符 */
    private static final Pattern TRAILING_NOISE = Pattern.compile("[*_`\\s]+$");

    /** 通过 / 不通过前缀；冒号全角 / 半角都认 */
    private static final Pattern VERDICT = Pattern.compile("^(不通过|通过)\\s*[：:]\\s*(.*)$");

    private GateVerdictText() {
    }

    /**
     * 从结论字段和正文里识别可执行验收结论。
     *
     * @param conclusion 成员结论字段；可空
     * @param body       检查正文；可空
     * @return 可执行的闸门结论；没有合格前缀时 null（调用方继续走缺结论停等）
     */
    public static MaGateResult parse(String conclusion, String body) {
        // 结论字段可能是「一句说明 + 换行 + 通过：…」：先按前几行识别，不因换行丢掉结论
        MaGateResult fromConclusion = parseLeadingLines(conclusion);
        if (fromConclusion != null) {
            return fromConclusion;
        }
        return parseLeadingLines(body);
    }

    /**
     * 按行扫描最前面的几条非空行，识别起头结论。
     *
     * <p>结论字段和正文共用同一口径：允许前面有一两句说明，但不允许在长文中段捞结论；
     * 空行不计入行数，避免「标题 + 空行 + 通过：…」被误判成过长正文。
     *
     * @param text 结论字段或正文；可空
     * @return 结论；没有合格前缀时 null
     */
    private static MaGateResult parseLeadingLines(String text) {
        int checked = 0;
        for (String line : splitLines(text)) {
            String trimmed = line == null ? "" : line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            MaGateResult parsed = parseLine(trimmed);
            if (parsed != null) {
                return parsed;
            }
            // 只允许结论出现在最前面几行；后面的章节标题 / 长文不算「起头」
            if (++checked >= MAX_LEADING_LINES) {
                break;
            }
        }
        return null;
    }

    /**
     * 解析单独一行；不是「通过：/不通过：」起头时返回 null。
     *
     * @param raw 原始行；可空
     * @return 结论；不合格时 null
     */
    private static MaGateResult parseLine(String raw) {
        String line = raw == null ? "" : raw.trim();
        if (line.isEmpty()) {
            return null;
        }
        line = LEADING_NOISE.matcher(line).replaceFirst("");
        line = TRAILING_NOISE.matcher(line).replaceFirst("");
        if (line.isEmpty() || line.length() > MAX_RAW_LINE_LENGTH) {
            return null;
        }
        Matcher matched = VERDICT.matcher(line);
        if (!matched.matches()) {
            return null;
        }
        String reason = matched.group(2) == null ? "" : matched.group(2).trim();
        reason = TRAILING_NOISE.matcher(reason).replaceFirst("");
        if (reason.isEmpty()) {
            // 只有「通过：」不构成可执行结论：没有原因就仍然缺结论
            return null;
        }
        if (reason.length() > MAX_LINE_LENGTH - 1) {
            reason = reason.substring(0, MAX_LINE_LENGTH - 1) + "…";
        }
        if ("通过".equals(matched.group(1))) {
            return new MaGateResult(MaGateResult.PASS, List.of(), reason);
        }
        // 正文式「不通过：原因」没有结构化清单：原因本身作为唯一缺口，回修至少有目标
        List<String> unmet = new ArrayList<>();
        unmet.add(reason);
        return new MaGateResult(MaGateResult.FAIL, unmet, reason);
    }

    /**
     * 按换行切行；兼容 \r\n / \r / \n。
     *
     * @param body 正文；可空
     * @return 行列表；空输入返回空表
     */
    private static List<String> splitLines(String body) {
        if (body == null || body.isEmpty()) {
            return List.of();
        }
        return List.of(body.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1));
    }
}
