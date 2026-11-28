package com.agenthub.runtime.domain.model;

/**
 * 本轮计划的执行光标。所属域：runtime。
 *
 * <p>刷新后前端只认这份光标：第几步、当前谁、第几轮、是否还在执行。
 * 方案计划从 {@link #STATE_EXECUTING} 起，收口为 {@link #STATE_DONE} /
 * {@link #STATE_FAILED}，<b>不会</b>出现 {@code PENDING}（待批准只属于单 Agent 计划）。
 *
 * @param stepIndex  当前步序号，从 1 开始；已收口时指向最后一步
 * @param currentKey 当前成员的路由键；计划刚生成时是第一位
 * @param round      当前轮次，从 1 开始；回修 / 重派时递增，同一步换轮不换卡
 * @param state      执行中 / 已完成 / 执行失败
 */
public record MaPlanCursor(int stepIndex, String currentKey, int round, String state) {

    /** 计划正在按步执行。 */
    public static final String STATE_EXECUTING = "EXECUTING";

    /** 计划全部成员已收口。 */
    public static final String STATE_DONE = "DONE";

    /** 计划有成员失败或整轮失败。 */
    public static final String STATE_FAILED = "FAILED";

    /** 用户中断，计划停在当前步不再推进。 */
    public static final String STATE_CANCELLED = "CANCELLED";

    /** 防御性归一：序号 / 轮次至少 1，未知状态按失败处理而不是伪装完成。 */
    public MaPlanCursor {
        stepIndex = Math.max(1, stepIndex);
        currentKey = currentKey == null ? "" : currentKey.trim();
        round = Math.max(1, round);
        state = STATE_DONE.equals(state) || STATE_EXECUTING.equals(state)
                || STATE_CANCELLED.equals(state) ? state : STATE_FAILED;
    }

    /**
     * @return 光标状态的中文说明
     */
    public String stateText() {
        return switch (state) {
            case STATE_EXECUTING -> "执行中";
            case STATE_DONE -> "已完成";
            case STATE_CANCELLED -> "已结束";
            default -> "执行失败";
        };
    }

    /**
     * @param newState 新状态
     * @return 同坐标换状态的光标
     */
    public MaPlanCursor withState(String newState) {
        return new MaPlanCursor(stepIndex, currentKey, round, newState);
    }
}
