package com.agenthub.runtime.domain.service;

/**
 * 对话一轮到达终态后的线上打分挂钩。所属域：runtime 只负责通知，打分落在 eval。
 * <p>实现必须立刻返回：禁止在调用线程里读追踪、跑检查或写库。
 * 打分失败不得抛回对话主路径。
 * 线程：由 runtime 在请求收尾或取消收口时调用。
 */
public interface OnlineTurnScoreHook {

    /**
     * 本轮请求已经收尾。trace 可能仍在停等，由实现自行判断是否真正终态。
     *
     * @param traceId 本轮调用追踪；空则忽略
     */
    void onTurnFinished(String traceId);

    /**
     * 会话被取消后，把该会话里已取消且尚未打分的追踪补打一次。
     *
     * @param sessionId 试跑会话
     */
    void onSessionCancelled(long sessionId);
}
