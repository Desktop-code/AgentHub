package com.agenthub.runtime.domain.model;

/**
 * 方案主「主及时纠错」的一次判断结论。所属域：runtime。
 *
 * <p>平台直接读结构化结论，不再解析方案主正文；三个值互斥：
 * <ul>
 *   <li>{@link Kind#ALIGNED}：没有严重偏离，交给名单下一位（通常是检查），短交接即可；</li>
 *   <li>{@link Kind#DEVIATED}：明显做了另一件事，交回刚刚交卷的已上场成员只补偏离；</li>
 *   <li>{@link Kind#NEED_USER}：偏离大到任务可能被理解错，停等问用户，不擅自打回或换人。</li>
 * </ul>
 *
 * <p>结论不替代检查角色的细验收：ALIGNED 不等于验收通过，闸门仍要上场。
 *
 * @param kind      结论
 * @param reason    偏离说明（打回 / 问用户时的具体点）；对齐时为空
 * @param thinking  判定模型的思考原文；没有时为空
 */
public record MaMainVerdict(Kind kind, String reason, String thinking) {

    /** 平台可读的三种结论；未知值不落进本枚举，由解析器降级。 */
    public enum Kind {
        /** 没有严重偏离，交给名单下一位 */
        ALIGNED,
        /** 严重偏离，交回刚刚交卷的已上场成员 */
        DEVIATED,
        /** 任务可能被理解错，停等问用户 */
        NEED_USER
    }

    /** 防御性归一：结论缺失按「对齐」处理，原因 / 思考空白置空。 */
    public MaMainVerdict {
        kind = kind == null ? Kind.ALIGNED : kind;
        reason = reason == null || reason.isBlank() ? null : reason.trim();
        thinking = thinking == null || thinking.isBlank() ? null : thinking;
    }

    /**
     * @return true 表示需要交回刚交卷的成员
     */
    public boolean deviated() {
        return kind == Kind.DEVIATED;
    }

    /**
     * @return true 表示需要停等问用户
     */
    public boolean needUser() {
        return kind == Kind.NEED_USER;
    }

    /**
     * 没有严重偏离；思考照常带出，供短交接下的思考框使用。
     *
     * @param thinking 判定模型思考；可空
     * @return 对齐结论
     */
    public static MaMainVerdict aligned(String thinking) {
        return new MaMainVerdict(Kind.ALIGNED, null, thinking);
    }

    /**
     * 严重偏离。
     *
     * @param reason   具体偏离点（随打回输入交给同一成员）
     * @param thinking 判定模型思考；可空
     * @return 偏离结论
     */
    public static MaMainVerdict deviated(String reason, String thinking) {
        return new MaMainVerdict(Kind.DEVIATED, reason, thinking);
    }

    /**
     * 任务可能理解有误。
     *
     * @param reason   为什么怀疑理解有误（随停等问题展示）
     * @param thinking 判定模型思考；可空
     * @return 问用户结论
     */
    public static MaMainVerdict needUser(String reason, String thinking) {
        return new MaMainVerdict(Kind.NEED_USER, reason, thinking);
    }
}
