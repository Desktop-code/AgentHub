package com.agenthub.runtime.domain.model;

import java.util.ArrayList;
import java.util.List;

/**
 * 动态加人「已提议、等用户确认」的待执行数据。所属域：runtime。
 *
 * <p>为什么单独一份：方案主在落定点给出的补人结果必须先给用户看（准备补谁、这一版名单），
 * 用户点「补上并继续」之后才允许改名单。确认前计划版本、顶部名单、成员卡都不能动，
 * 所以这份结果不能直接写进计划跟踪器，只能随停等快照挂起；确认后再由续跑入口一次性应用。
 *
 * <p>持久化：等待表没有专门列，随 {@code decision_block} 的 JSON 信封一起落库
 * （见 {@code MaPauseJson#writeDecisionBlock}），刷新 / 回放仍能读到同一份提议；
 * 旧等待行没有该信封时按普通停等处理，不启动报错。
 *
 * <p>边界：
 * <ul>
 *   <li>{@code members} / {@code gates} 是**整份新版本**，成员前缀必须仍是原名单；</li>
 *   <li>{@code addedKeys} 只含本次追加成员，确认后据此定位候选与子任务；</li>
 *   <li>{@code originalChoice} 是提议前的到顶询问：用户选「不补」时原样交回，
 *       不能悄悄补人，也不能把到顶询问改写成补人确认；</li>
 *   <li>字段全部可 JSON 序列化，不放模型 Key、不放大段交付正文。</li>
 * </ul>
 *
 * @param trigger        触发类型（闸门回修到顶 / 主及时纠错到顶）
 * @param version        确认后应升到的计划版本（当前版本 + 1）
 * @param members        新版本完整成员（原成员前缀 + 追加成员）
 * @param gates          新版本闸门声明（与旧版相同）
 * @param addedKeys      追加成员路由键（按追加顺序）
 * @param replannedRoute 重排后的路线（完整成员，展示顺序）；空表示确认后按计划原顺序展示
 * @param originalChoice 提议前的到顶询问；用户选「不补」时交回
 */
public record MaDynamicAddPending(
        String trigger,
        int version,
        List<MaPlanMember> members,
        List<MaPlanGate> gates,
        List<String> addedKeys,
        List<MaPlanMember> replannedRoute,
        AgentChoice originalChoice
) {

    /**
     * 兼容旧落库信封的构造：没有重排路线时按计划原顺序展示。
     *
     * @param trigger        触发类型
     * @param version        确认后应升到的版本
     * @param members        新版本完整成员
     * @param gates          新版本闸门声明
     * @param addedKeys      追加成员路由键
     * @param originalChoice 提议前的到顶询问
     */
    public MaDynamicAddPending(String trigger, int version, List<MaPlanMember> members,
                               List<MaPlanGate> gates, List<String> addedKeys, AgentChoice originalChoice) {
        this(trigger, version, members, gates, addedKeys, List.of(), originalChoice);
    }

    /** 防御性归一：null 列表 → 空表，字符串去空白；不允许出现 null 元素。 */
    public MaDynamicAddPending {
        trigger = trigger == null ? "" : trigger.trim();
        members = members == null ? List.of() : List.copyOf(members);
        gates = gates == null ? List.of() : List.copyOf(gates);
        replannedRoute = replannedRoute == null ? List.of() : List.copyOf(replannedRoute);
        List<String> keys = new ArrayList<>();
        if (addedKeys != null) {
            for (String key : addedKeys) {
                if (key != null && !key.isBlank()) {
                    keys.add(key.trim());
                }
            }
        }
        addedKeys = List.copyOf(keys);
    }

    /**
     * @return 是否确实有待追加成员；空表示这份提议不可执行
     */
    public boolean usable() {
        return !members.isEmpty() && !addedKeys.isEmpty();
    }

    /**
     * @return 本次追加成员的展示名（按追加顺序）；确认卡、提议短句共用这一份
     */
    public List<String> addedTitles() {
        List<String> titles = new ArrayList<>();
        for (String key : addedKeys) {
            String title = titleOf(key);
            if (!title.isBlank()) {
                titles.add(title);
            }
        }
        return titles;
    }

    /**
     * 按路由键找追加成员的展示名（确认卡与提示文案用）。
     *
     * @param key 路由键
     * @return 展示名；找不到时回落 key 本身，再找不到返回空串
     */
    public String titleOf(String key) {
        if (key == null || key.isBlank()) {
            return "";
        }
        String wanted = key.trim();
        for (MaPlanMember member : members) {
            if (member != null && wanted.equalsIgnoreCase(member.key())) {
                return member.title().isBlank() ? member.key() : member.title();
            }
        }
        return wanted;
    }

    /**
     * 按路由键取追加成员的一句话子任务（确认后派工用）。
     *
     * <p>提议里的子任务就是方案主当时写给这位成员的那句；空表示没有单独任务，
     * 由续跑入口回落到本轮用户原文，不能在这里凭空编一句。
     *
     * @param key 路由键
     * @return 子任务；没写或找不到时为空串
     */
    public String taskOf(String key) {
        if (key == null || key.isBlank()) {
            return "";
        }
        String wanted = key.trim();
        for (MaPlanMember member : members) {
            if (member != null && wanted.equalsIgnoreCase(member.key())) {
                return member.task();
            }
        }
        return "";
    }
}
