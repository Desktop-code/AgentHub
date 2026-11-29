package com.agenthub.runtime.domain.model;

import java.util.ArrayList;
import java.util.List;

/**
 * 闸门角色（检查 / 验收 / 评审 / 测试）的结构化结论。所属域：runtime。
 *
 * <p>由内部工具 {@code agenthub_gate_result} 产出，平台直接读取，<b>不再调用模型解析检查正文</b>。
 * 结论只有三种：通过、不通过（带未满足条件）、任务可能理解有误（需要问用户）。
 * 不承载「打回给谁」「怎么走名单」这类路由信息，交回对象由计划层按名单决定。
 *
 * @param verdict 结论；见 {@link #PASS} / {@link #FAIL} / {@link #NEED_USER}
 * @param unmet   未满足条件；仅 {@link #FAIL} 时有意义，按条目原样保留
 * @param reason  给用户看的一句话原因 / 需要用户拍板的问题；可空
 */
public record MaGateResult(String verdict, List<String> unmet, String reason) {

    /** 通过：允许方案主继续往名单下一位或收成完成 */
    public static final String PASS = "PASS";
    /** 不通过：把任务交回本闸门前面最近一位交付者，只补未满足条件 */
    public static final String FAIL = "FAIL";
    /** 任务可能理解有误：不擅自打回或换人，停等问用户 */
    public static final String NEED_USER = "NEED_USER";

    /** 未满足条件条数上限：防止模型一次塞入过长清单 */
    private static final int MAX_UNMET = 12;
    /** 单条未满足条件长度上限 */
    private static final int MAX_ITEM_LENGTH = 300;

    /**
     * 防御性归一：结论统一大写、未满足条件去空去重并截断。
     */
    public MaGateResult {
        verdict = verdict == null ? "" : verdict.trim().toUpperCase();
        reason = reason == null ? "" : reason.trim();
        List<String> normalized = new ArrayList<>();
        if (unmet != null) {
            for (String item : unmet) {
                if (item == null) {
                    continue;
                }
                String text = item.trim();
                if (text.isEmpty() || normalized.contains(text)) {
                    continue;
                }
                if (text.length() > MAX_ITEM_LENGTH) {
                    text = text.substring(0, MAX_ITEM_LENGTH);
                }
                normalized.add(text);
                if (normalized.size() >= MAX_UNMET) {
                    break;
                }
            }
        }
        unmet = List.copyOf(normalized);
    }

    /**
     * @return true 表示这是一个平台能直接执行的结论
     */
    public boolean usable() {
        return PASS.equals(verdict) || FAIL.equals(verdict) || NEED_USER.equals(verdict);
    }

    /**
     * @return true 表示检查判定通过
     */
    public boolean passed() {
        return PASS.equals(verdict);
    }

    /**
     * @return true 表示检查判定不通过，且列出了至少一条未满足条件
     */
    public boolean failedWithUnmet() {
        return FAIL.equals(verdict) && !unmet.isEmpty();
    }

    /**
     * @return true 表示检查认为任务可能被理解错了，需要问用户
     */
    public boolean needsUser() {
        return NEED_USER.equals(verdict);
    }

    /**
     * @return true 表示原因已填写（通过、不通过、需用户都要有）
     */
    public boolean hasReason() {
        return reason != null && !reason.isBlank();
    }

    /**
     * 展示用的一句话：验收结果加原因。不另写散文，也不从正文截。
     *
     * <p>需用户确认不走这一句，问题和选项用既有选项组件。
     *
     * @return 如「通过：规则都满足」；缺原因或不是通过 / 不通过时为空串
     */
    public String displayLine() {
        if (!hasReason()) {
            return "";
        }
        if (passed()) {
            return "通过：" + reason;
        }
        if (FAIL.equals(verdict)) {
            return "不通过：" + reason;
        }
        return "";
    }
}
