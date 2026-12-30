package com.agenthub.eval.domain.model;

import com.agenthub.common.error.BizException;
import com.agenthub.common.error.ErrorCode;

import java.util.Locale;

/**
 * 评测被测对象类型。所属域：eval 的 domain。
 * <p>一个套件可以同时放三类用例；一次跑批只执行与本次对象同类的用例。
 * 线程：枚举无状态。
 */
public enum EvalTargetType {

    /** 单 Agent */
    AGENT("Agent"),
    /** 多智能体方案 */
    MA("方案"),
    /** 工作流 */
    WORKFLOW("工作流");

    private final String label;

    EvalTargetType(String label) {
        this.label = label;
    }

    /**
     * @return 页面展示名
     */
    public String getLabel() {
        return label;
    }

    /**
     * 解析类型；空值按 AGENT（新建用例未声明时的列默认）。
     *
     * @param raw 原文，可空
     * @return 枚举
     * @throws BizException 非空但不是合法取值
     */
    public static EvalTargetType parseOrAgent(String raw) {
        if (raw == null || raw.isBlank()) {
            return AGENT;
        }
        try {
            return EvalTargetType.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new BizException(ErrorCode.BAD_REQUEST, "被测对象类型只能是 Agent、方案或工作流");
        }
    }

    /**
     * 两条用例 / 跑批是否同类。
     *
     * @param left  左侧类型，可空（按 AGENT）
     * @param right 右侧类型，可空（按 AGENT）
     * @return true 表示同类
     */
    public static boolean same(String left, String right) {
        return parseOrAgent(left) == parseOrAgent(right);
    }
}
