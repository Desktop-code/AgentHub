package com.agenthub.runtime.domain.model;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * 本轮方案计划里的一位成员。所属域：runtime。
 *
 * <p>成员不是「随便写个 Agent 名字」：{@link #key} 必须是本方案启用候选的
 * {@code route_key}，执行器只会按它派工。{@link #task} 是方案主写给这位成员的
 * 一句话子任务；{@link #dependsOn} 是本计划内的前置成员 key，空表示可以立即开跑。
 *
 * <p>依赖只允许指向计划中<b>更早出现</b>的成员：这样计划顺序本身就是合法的拓扑序，
 * 并行只发生在同一批「前置都已满足」的成员之间，停等续跑也能按原序恢复。
 *
 * @param key       候选路由键（本方案启用候选的 route_key）
 * @param title     展示名（Agent 名称，不含 route_key）
 * @param role      WORK（执行）/ GATE（检查）；按方案标记写入
 * @param task      方案主写给该成员的一句话子任务；可为空
 * @param dependsOn 前置成员 key；空表示无依赖
 */
public record MaPlanMember(String key, String title, String role, String task, List<String> dependsOn) {

    /** 执行成员：产出结论，可被后续成员读取。 */
    public static final String ROLE_WORK = "WORK";

    /** 检查成员：按方案显式闸门候选标记，执行时走闸门结论与打回。 */
    public static final String ROLE_GATE = "GATE";

    /** 兼容旧构造：没有任务与依赖。 */
    public MaPlanMember(String key, String title, String role) {
        this(key, title, role, "", List.of());
    }

    /** 防御性归一：空键保留为空串，依赖去空、去重并保持顺序。 */
    public MaPlanMember {
        key = key == null ? "" : key.trim();
        title = title == null ? "" : title.trim();
        role = role == null || role.isBlank() ? ROLE_WORK : role.trim();
        task = task == null ? "" : task.trim();
        List<String> normalized = new ArrayList<>();
        if (dependsOn != null) {
            LinkedHashSet<String> seen = new LinkedHashSet<>();
            for (String dep : dependsOn) {
                if (dep == null || dep.isBlank()) {
                    continue;
                }
                String text = dep.trim();
                if (!text.equalsIgnoreCase(key) && seen.add(text)) {
                    normalized.add(text);
                }
            }
        }
        dependsOn = List.copyOf(normalized);
    }

    /**
     * @return 时间线 / 计划卡展示用的一行文案
     */
    public String displayLine() {
        String roleText = ROLE_GATE.equals(role) ? "检查" : "执行";
        return (title.isEmpty() ? key : title) + "（" + roleText + "）";
    }
}
