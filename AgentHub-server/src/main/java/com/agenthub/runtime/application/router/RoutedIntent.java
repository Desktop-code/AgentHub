package com.agenthub.runtime.application.router;

import com.agenthub.agent.domain.model.AgentDef;

/**
 * 一次子执行意图。所属域：runtime。
 *
 * <p>六套模板最终都归一到「一组 intents」再派发，因此这一类型是模板与子执行之间的契约。
 * 意图键、展示名、问题基座、短标题和草稿归属也在这里，各执行块共用这一份。
 * {@code intentKey} 与 {@code routeKeyOf} 空值口径不同，保持两个方法。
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

    /**
     * @param intent 子意图
     * @return route_key；缺失为空串
     */
    static String routeKeyOf(RoutedIntent intent) {
        String key = intent.candidate().route().getRouteKey();
        return key == null ? "" : key.trim();
    }

    /**
     * 共享草稿区的写入归属：route_key 优先，评审环等无 key 场景退子 Agent 名。
     *
     * <p>只用于「冲突时告诉模型是谁先写的」与 obs，不参与键名拼接——
     * 用户 key 就是全局的本轮键，不做按 route 的命名空间前缀。
     *
     * @param intent 子意图
     * @return 非空归属标签；极端情况下退空串
     */
    static String scratchOwner(RoutedIntent intent) {
        String key = routeKeyOf(intent);
        if (!key.isBlank()) {
            return key;
        }
        AgentDef agent = intent.candidate().agent();
        return agent == null || agent.getName() == null ? "" : agent.getName();
    }

    /**
     * @param intent 成员意图
     * @return 展示名；缺失时为空串
     */
    static String labelOf(RoutedIntent intent) {
        if (intent == null || intent.candidate() == null || intent.candidate().agent() == null) {
            return "";
        }
        return RouterTexts.childLabel(intent.candidate().agent());
    }

    /**
     * @param intent   成员意图
     * @param userText 用户原文
     * @return 本步问题基座
     */
    static String questionOf(RoutedIntent intent, String userText) {
        return intent == null || intent.subQuery() == null || intent.subQuery().isBlank()
                ? userText : intent.subQuery();
    }

    /**
     * 给补课 / 复检换一条机械短标题：直播与回放都靠它切出同一位成员的第二次上场，
     * 文案本身不渲染成「路由 / 派发」。
     *
     * @param intent 原意图
     * @param line   短标题
     * @return 新意图
     */
    static RoutedIntent withRouteLine(RoutedIntent intent, String line) {
        return new RoutedIntent(intent.candidate(), intent.subQuery(), intent.reason(), line,
                intent.continuesPrevious());
    }

    /**
     * @param intent 候选意图
     * @return 候选 route_key；缺失时为空串
     */
    static String intentKey(RoutedIntent intent) {
        return intent == null || intent.candidate() == null || intent.candidate().route() == null
                ? "" : intent.candidate().route().getRouteKey();
    }
}
