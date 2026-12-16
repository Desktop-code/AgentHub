package com.agenthub.runtime.application.router;

/**
 * 一次子执行意图。所属域：runtime。
 *
 * <p>六套模板最终都归一到「一组 intents」再派发，因此这一类型是模板与子执行之间的契约。
 *
 * @param candidate          命中的候选（路由行 + 子 Agent）
 * @param subQuery           给该子的子问题（固定模板即用户原问全文）
 * @param reason             判定依据（固定模板写「固定并行 / 固定串行」）
 * @param routeLine          思考/泳道用的本子标题；null 时按判路由语义生成「路由到…」
 * @param continuesPrevious  智能网关结构化意图结论：本次是否接着上一轮已有结果继续做；
 *                           只有网关模型明确输出 true 才为 true，其余路径（固定模板、规则命中、
 *                           兜底、未经过网关意图识别）一律 false，表示不沿用上一轮结果
 */
public record RoutedIntent(Candidate candidate, String subQuery, String reason, String routeLine,
                           boolean continuesPrevious) {

    /**
     * 不带自定义标题的意图：标题由上层按判路由语义补；未携带网关结论时按不沿用处理。
     *
     * @param candidate 命中的候选
     * @param subQuery  子问题
     * @param reason    判定依据
     */
    public RoutedIntent(Candidate candidate, String subQuery, String reason) {
        this(candidate, subQuery, reason, null, false);
    }

    /**
     * 带自定义标题但不带网关沿用结论的意图；固定模板 / 规则命中等路径使用。
     *
     * @param candidate 命中的候选
     * @param subQuery  子问题
     * @param reason    判定依据
     * @param routeLine 自定义标题
     */
    public RoutedIntent(Candidate candidate, String subQuery, String reason, String routeLine) {
        this(candidate, subQuery, reason, routeLine, false);
    }
}
