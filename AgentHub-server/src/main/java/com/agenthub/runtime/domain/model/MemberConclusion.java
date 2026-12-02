package com.agenthub.runtime.domain.model;

/**
 * 方案成员（设计 / 实现 / 点评 / 说明）同一次交卷交出的一句话结论。所属域：runtime。
 *
 * <p>这是独立字段，不是正文摘要。平台只认工具写入的这一句；正文里的第一句不算。
 * 超长或带换行的入参整段拒绝，不截取前半段放行，避免把「实现要点」裁成一句凑过校验。
 *
 * @param text 给用户看的一句话；空白视为没有结论
 */
public record MemberConclusion(String text) {

    /** 一句话的上限：再长就不是收口后默认露出的那一句 */
    public static final int MAX_LENGTH = 180;

    /**
     * 去空白。超长文本仍截断只为防御直接构造；放行入口是 {@link #of}，超长在那里直接拒绝。
     */
    public MemberConclusion {
        text = text == null ? "" : text.trim();
        if (text.length() > MAX_LENGTH) {
            text = text.substring(0, MAX_LENGTH);
        }
    }

    /**
     * 是不是可以当「一句话结论」收下。
     *
     * <p>空白、超过 {@link #MAX_LENGTH}、或含换行都不算。含换行通常是把正文整段粘进了字段，
     * 截掉后半段仍会像「实现要点」的开头，不能当成已经交卷。
     *
     * @param raw 工具入参；可空
     * @return true 表示可以写入采集槽
     */
    public static boolean acceptable(String raw) {
        String text = raw == null ? "" : raw.trim();
        return !text.isEmpty()
                && text.length() <= MAX_LENGTH
                && text.indexOf('\n') < 0
                && text.indexOf('\r') < 0;
    }

    /**
     * @param raw 工具入参；可空
     * @return 有内容且是一句时为结论；空白、超长或含换行时 null（调用方按缺结论处理，不截取）
     */
    public static MemberConclusion of(String raw) {
        if (!acceptable(raw)) {
            return null;
        }
        MemberConclusion value = new MemberConclusion(raw);
        return value.present() ? value : null;
    }

    /**
     * @return true 表示平台能直接展示这一句
     */
    public boolean present() {
        return !text.isEmpty();
    }
}
