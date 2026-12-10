package com.agenthub.runtime.domain.service;

import com.agenthub.runtime.domain.model.AgentChoice;

import java.util.Objects;

/**
 * 点选收口的卡片判定。所属域：runtime（方案停等）。
 *
 * <p>同一轮可能先后出现多张选项卡：旧卡不会因为新卡出现而被删掉，但只有「当前等待行」
 * 对应的那一条 CHOICE 才允许续跑。本类只做纯判定，不查库、不抛业务异常，
 * 便于把「点的是哪一张」的边界固定下来：
 * <ul>
 *   <li>{@link Kind#CURRENT}：被点事件就是当前等待，可以续跑；</li>
 *   <li>{@link Kind#ALREADY_REPLIED}：库里已有答复，只回显「您的选择」，不再续跑；</li>
 *   <li>{@link Kind#EXPIRED}：曾经等待但已不是当前等待，也没有答复——不能假装选上；</li>
 *   <li>{@link Kind#NOT_WAITING}：不是停等产生的 CHOICE（单专家 / 工作流），交给既有路径。</li>
 * </ul>
 *
 * <p>线程安全：纯静态方法，无状态。
 */
public final class MaChoiceAnchor {

    private MaChoiceAnchor() {
    }

    /** 被点选项卡与当前等待的关系。 */
    public enum Kind {
        /** 就是当前等待的那一张，可以续跑 */
        CURRENT,
        /** 已经答复过，只回显「您的选择」 */
        ALREADY_REPLIED,
        /** 已失效：曾经等待，但已不是当前等待且没有答复 */
        EXPIRED,
        /** 不是方案停等选项卡，交给单专家 / 工作流既有路径 */
        NOT_WAITING
    }

    /**
     * 判定被点选项卡的归属。
     *
     * @param clicked            被点事件里的选项结构；为空时按 NOT_WAITING（不是停等卡）
     * @param waitingRunPresent  当前是否有等待中的方案运行
     * @param currentChoiceId    当前等待对应的 CHOICE 事件主键；没有等待 / 取不到时为空
     * @param clickedChoiceId    被点事件主键；调用方已保证非空
     * @return 判定结果
     */
    public static Kind decide(AgentChoice clicked, boolean waitingRunPresent,
                              Long currentChoiceId, Long clickedChoiceId) {
        if (clicked == null) {
            return Kind.NOT_WAITING;
        }
        // 已答复优先：落库的回复态 waiting=false，但页面必须按「您的选择」回执，不能再续跑
        if (clicked.hasReply()) {
            return Kind.ALREADY_REPLIED;
        }
        if (!clicked.waiting()) {
            return Kind.NOT_WAITING;
        }
        // 只有「等待行还在 + 最新 waiting CHOICE 就是被点这条」才算当前等待
        boolean current = waitingRunPresent && currentChoiceId != null
                && Objects.equals(currentChoiceId, clickedChoiceId);
        if (current) {
            return Kind.CURRENT;
        }
        return Kind.EXPIRED;
    }
}
