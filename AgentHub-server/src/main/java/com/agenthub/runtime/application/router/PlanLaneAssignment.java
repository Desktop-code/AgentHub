package com.agenthub.runtime.application.router;

import com.agenthub.runtime.domain.model.MaPlanMember;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * 计划成员的线路目录分配（后端一处实现）。所属域：runtime（application 层，纯计算）。
 *
 * <p><b>为什么要单独算</b>：线路号直接变成沙箱目录名 {@code lane-N}。若拿「计划步骤下标」
 * 当线路号，出现屏障或断号时会建出 {@code lane-1/lane-2/lane-4/lane-5}，且同一条线上
 * 先后上场的成员（起草 → 审校）会各建一条线，互相看不见、上交重复。
 *
 * <p><b>口径（与「并行无依赖才拆线」一致）</b>：
 * <ol>
 *   <li>没有依赖的普通执行成员各起一条线，编号按本运行内的并行轨道从 1 连续递增；</li>
 *   <li>有依赖的成员并入第一个已落线前置的线；同一条线的起草 / 审校 / 汇总共用同一目录；</li>
 *   <li>屏障（询问 / 闸门 / 委托）不新开线：有前置就共用前置线，没有前置仍用运行根，
 *       绝不为审校、闸门、方案主各建一条 {@code lane}。</li>
 * </ol>
 *
 * <p>线路号 0 表示「不拆线路」，调用方据此继续使用当前运行根。
 * 纯函数，不改文件系统、不读库；成员顺序只决定线路先后，不代表执行先后。
 */
public final class PlanLaneAssignment {

    private PlanLaneAssignment() {
    }

    /**
     * 一条目录线路。
     *
     * @param index     线路号；0 表示不拆线，1..N 对应 {@code lane-N}
     * @param memberKey 线路署名（第一个开线成员的键），只进清单，不进目录
     */
    public record Lane(int index, String memberKey) {

        /** 防御性归一：线路号不为负，署名不为 null。 */
        public Lane {
            index = Math.max(0, index);
            memberKey = memberKey == null ? "" : memberKey;
        }

        /** @return true 表示该成员落在独立线路目录里 */
        public boolean isolated() {
            return index > 0;
        }
    }

    /**
     * 按依赖关系给每个计划成员分配线路。
     *
     * @param members    本轮计划成员；按计划名单顺序
     * @param barrier    是否为屏障成员（询问 / 闸门 / 委托目标）；屏障不新开线
     * @param memberKeyOf 成员 → 线路署名（通常取该成员意图的草稿归属）；只进清单
     * @return 成员键 → 线路；成员为空时返回空表
     */
    public static Map<String, Lane> of(List<MaPlanMember> members,
                                       Predicate<MaPlanMember> barrier,
                                       Function<MaPlanMember, String> memberKeyOf) {
        Map<String, Lane> lanes = new LinkedHashMap<>();
        if (members == null || members.isEmpty()) {
            return lanes;
        }
        int next = 0;
        for (MaPlanMember member : members) {
            if (member == null || member.key() == null || member.key().isBlank()) {
                continue;
            }
            // 只认「已经落线的前置」：前置排在本成员之后时按脏计划处理，不让它把线路号带歪
            Lane inherited = null;
            for (String dependency : member.dependsOn()) {
                Lane found = lanes.get(dependency);
                if (found != null && found.isolated()) {
                    inherited = found;
                    break;
                }
            }
            Lane lane;
            if (inherited != null) {
                lane = inherited;
            } else if (barrier != null && barrier.test(member)) {
                // 屏障不新开线：没有前置就仍用运行根，避免为闸门凭空多建一个 lane
                lane = new Lane(0, "");
            } else {
                // 并行无依赖：每个起点一条线，编号从 1 连续起
                lane = new Lane(++next, memberKeyOf == null ? member.key() : memberKeyOf.apply(member));
            }
            lanes.put(member.key(), lane);
        }
        return lanes;
    }
}
