package com.agenthub.runtime.application.router;

import java.util.List;

/**
 * 判路由结果。所属域：runtime 的 application（router）。
 *
 * <p>产出方 {@link RouterJudge}、消费方各拓扑都在本包。字段、组件顺序与兼容构造与拆出前一致。
 *
 * @param intents     命中的意图（至少 1 项）
 * @param manual      true 表示本轮由用户手动换线直接命中，跳过了判路由
 * @param forceMissed true 表示手动换线的目标已失效，本轮回落正常判路由
 * @param multiQuestion true 表示本轮按多个问题拆开派发
 */
public record RoutedChoice(List<RoutedIntent> intents, boolean manual, boolean forceMissed,
                           boolean multiQuestion) {

    /**
     * 兼容构造：单问选择（点名 / 关键字 / 覆盖 / 模型 / 兜底）都不带「多问拆分」标记。
     *
     * @param intents     命中意图
     * @param manual      是否手动换线
     * @param forceMissed 强制目标是否失效
     */
    private RoutedChoice(List<RoutedIntent> intents, boolean manual, boolean forceMissed) {
        this(intents, manual, forceMissed, false);
    }
}
