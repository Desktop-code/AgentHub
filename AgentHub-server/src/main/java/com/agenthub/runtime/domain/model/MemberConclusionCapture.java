package com.agenthub.runtime.domain.model;

/**
 * 一次设计 / 实现交卷的结论采集槽。所属域：runtime。
 *
 * <p>线程封闭：由 {@code MemberConclusionCaptureHolder} 在该成员同一线程上开槽，
 * 内部工具写入后，串行链在收口时读走。只保留第一条合法结论，重复调用不覆盖。
 */
public final class MemberConclusionCapture {

    private MemberConclusion conclusion;

    /**
     * 接收一句话结论。
     *
     * @param candidate 工具整理出的结论；空白或已有结论时忽略
     * @return true 表示本次写入生效
     */
    public synchronized boolean accept(MemberConclusion candidate) {
        if (conclusion != null || candidate == null || !candidate.present()) {
            return false;
        }
        conclusion = candidate;
        return true;
    }

    /**
     * 只读，不清空。终态帧在 {@link #take()} 之前就要带上这一句。
     *
     * @return 已收下的一句话；还没有时为空串
     */
    public synchronized String peek() {
        return conclusion == null ? "" : conclusion.text();
    }

    /**
     * 读取并清空。一次交卷只消费一次。
     *
     * @return 本次结论；没有时 null
     */
    public synchronized MemberConclusion take() {
        MemberConclusion current = conclusion;
        conclusion = null;
        return current;
    }
}
