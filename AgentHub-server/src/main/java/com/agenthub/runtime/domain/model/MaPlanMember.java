package com.agenthub.runtime.domain.model;

/**
 * 本轮方案计划里的一位成员。所属域：runtime。
 *
 * <p>成员不是「随便写个 Agent 名字」：{@link #key} 必须是本方案启用候选的
 * {@code route_key}，执行器只会按它派工。{@link #role} 按方案配置的现有角色标记写入，
 * 闸门回修仍留后续刀；本刀不会把普通成员伪装成已通过的闸门。
 *
 * @param key   候选路由键（本方案启用候选的 route_key）
 * @param title 展示名（Agent 名称，不含 route_key）
 * @param role  WORK（执行）/ GATE（检查）；按方案标记写入
 */
public record MaPlanMember(String key, String title, String role) {

    /** 执行成员：产出结论，可被后续成员读取。 */
    public static final String ROLE_WORK = "WORK";

    /** 检查成员：本刀只标记并正常派工；闸门判定与有界回修留给后续刀。 */
    public static final String ROLE_GATE = "GATE";

    /** 防御性归一：空键保留为空串，方便执行器明确失败而不是静默换人。 */
    public MaPlanMember {
        key = key == null ? "" : key.trim();
        title = title == null ? "" : title.trim();
        role = role == null || role.isBlank() ? ROLE_WORK : role.trim();
    }

    /**
     * @return 时间线 / 计划卡展示用的一行文案
     */
    public String displayLine() {
        String roleText = ROLE_GATE.equals(role) ? "检查" : "执行";
        return (title.isEmpty() ? key : title) + "（" + roleText + "）";
    }
}
