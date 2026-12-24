package com.agenthub.runtime.application.router;

import java.util.List;

/**
 * 计划校验失败、动态加人判定失败后的重写输入拼装。所属域：runtime（方案主规划）。
 *
 * <p>第一次生成仍只用原来的完整输入。只有重写才在完整输入后面追加：
 * 上一次模型输出（有则带上）和错误原因。要求模型在原稿上修正，平台不改名单、不补人、不重排。
 *
 * <p>上一次输出按方案规划用户输入里的前文上限截断，不另造一套上限。
 * 上一次没有拿到输出时，仍按原来的方式只带错误原因，不报错。
 */
final class SchemePlanRewriteTexts {

    /**
     * 上一次计划原文的截断上限。
     *
     * <p>与 {@link SchemePlanPromptFactory#MAX_HISTORY_CHARS} 同一口径：
     * 规划用户输入已经用这个上限约束前文，重写时带回去的原稿也不另开一套。
     */
    static final int PREVIOUS_OUTPUT_LIMIT = SchemePlanPromptFactory.MAX_HISTORY_CHARS;

    private SchemePlanRewriteTexts() {
    }

    /**
     * 拼重写用的用户输入：原来的完整输入 +（若有）上一次输出 + 错误原因。
     *
     * @param basePayload 第一次生成时的完整用户输入；可空
     * @param previousRaw 最近一次模型原文；空或空白时只带错误原因
     * @param errors      校验失败原因；可空
     * @return 交给模型的重写输入
     */
    static String rewritePayload(String basePayload, String previousRaw, List<String> errors) {
        String base = basePayload == null ? "" : basePayload;
        String previous = clip(previousRaw);
        String errorLines = errors == null || errors.isEmpty() ? "" : String.join("\n- ", errors);
        StringBuilder payload = new StringBuilder(base);
        // 完整输入保持在最前；重写说明、原稿、错误原因都接在后面，不改系统提示前缀顺序
        if (previous.isEmpty()) {
            // 没拿到上一次输出：沿用原来的「只带错误原因」口径，重写仍能继续
            payload.append("\n\n【上一次计划不合法，请整份重写】\n- ")
                    .append(errorLines)
                    .append("\n只输出完整 JSON，不要解释。");
            return payload.toString();
        }
        payload.append("\n\n【上一次计划不合法，请在上一次计划的基础上修正】\n");
        payload.append("【上一次的计划】\n").append(previous).append("\n\n");
        payload.append("【错误原因】\n- ").append(errorLines).append('\n');
        payload.append("请在上一次计划的基础上修正上述错误，不要抛开原稿重新生成。");
        payload.append("只输出完整 JSON，不要解释。");
        return payload.toString();
    }

    /**
     * 截断上一次输出：保留开头，超限加省略号。计划 JSON 的成员名单在前部，裁尾巴比裁开头更不容易丢原稿结构。
     *
     * @param raw 模型原文；可空
     * @return 去首尾空白后的文本；超限则截断
     */
    private static String clip(String raw) {
        if (raw == null) {
            return "";
        }
        String value = raw.trim();
        if (value.length() <= PREVIOUS_OUTPUT_LIMIT) {
            return value;
        }
        return value.substring(0, Math.max(0, PREVIOUS_OUTPUT_LIMIT - 1)) + "…";
    }
}
