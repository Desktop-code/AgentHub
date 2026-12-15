package com.agenthub.common.text;

import com.agenthub.common.error.BizException;
import com.agenthub.common.error.ErrorCode;

/**
 * 入参文本的必填与可选收口。所属域：common（无业务）。
 * <p>
 * 各域的枚举、关键词、价格、JSON 仍留在自己的校验里。这里只处理「去首尾空白 + 按 Java char 计长度」。
 * 长度用 {@link String#length()}，按 UTF-16 码元计，不按 Unicode 码点。
 * 失败一律 {@link ErrorCode#BAD_REQUEST}。
 */
public final class FieldText {

    private FieldText() {
    }

    /**
     * 必填文本：null 或空白拒绝，去掉首尾空白后超长拒绝。
     *
     * @param raw   原文
     * @param max   最大长度（Java char）
     * @param label 字段名，拼进错误文案
     * @return 去掉首尾空白的文本
     * @throws BizException 为空时「{字段}不能为空」，超长时「{字段}最长 {n}」
     */
    public static String requiredText(String raw, int max, String label) {
        if (raw == null || raw.isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, label + "不能为空");
        }
        return bounded(raw.trim(), max, label);
    }

    /**
     * 可选文本：空白收成 null，有内容时超长同样拒绝。
     *
     * @param raw   原文，可空
     * @param max   最大长度（Java char）
     * @param label 字段名，拼进错误文案
     * @return 去掉首尾空白的文本；空白为 null
     * @throws BizException 超长时「{字段}最长 {n}」
     */
    public static String optionalText(String raw, int max, String label) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return bounded(raw.trim(), max, label);
    }

    private static String bounded(String text, int max, String label) {
        if (text.length() > max) {
            throw new BizException(ErrorCode.BAD_REQUEST, label + "最长 " + max);
        }
        return text;
    }
}
