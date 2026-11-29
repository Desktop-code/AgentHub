package com.agenthub.runtime.domain.model;

/**
 * 计划里的闸门声明。所属域：runtime。
 *
 * <p>本刀只把字段留好，不执行闸门判定与回修；因此生成计划时 {@code gates} 为空。
 * 后续刀接入执行器后，{@link #gateKey} 必须指向 {@link MaPlanMember#ROLE_GATE} 成员，
 * {@link #reworkToKey} 必须是本方案候选里的执行成员。
 *
 * @param gateKey    闸门成员的路由键
 * @param reworkToKey 未通过时回到哪位成员再改
 * @param maxRounds  最多回修轮次（含首轮判定后的回修）
 * @param onExhaust  轮次到顶后的收口方式，见 {@link #ON_EXHAUST_ACCEPT_CURRENT} / {@link #ON_EXHAUST_STOP}
 */
public record MaPlanGate(String gateKey, String reworkToKey, int maxRounds, String onExhaust) {

    /** 轮次 / 预算到顶：带缺陷说明接受当前稿，不假装通过。 */
    public static final String ON_EXHAUST_ACCEPT_CURRENT = "ACCEPT_CURRENT";

    /** 轮次 / 预算到顶：停在当前稿，交给用户拍板。 */
    public static final String ON_EXHAUST_STOP = "STOP";

    /** 防御性归一：轮次至少 1，未知收口方式回落「接受当前稿」。 */
    public MaPlanGate {
        gateKey = gateKey == null ? "" : gateKey.trim();
        reworkToKey = reworkToKey == null ? "" : reworkToKey.trim();
        maxRounds = Math.max(1, maxRounds);
        onExhaust = ON_EXHAUST_STOP.equals(onExhaust) ? ON_EXHAUST_STOP : ON_EXHAUST_ACCEPT_CURRENT;
    }
}
