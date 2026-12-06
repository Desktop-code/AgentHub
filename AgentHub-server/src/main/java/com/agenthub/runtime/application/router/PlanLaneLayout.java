package com.agenthub.runtime.application.router;

import com.agenthub.runtime.domain.model.MaPlanMember;
import com.agenthub.runtime.domain.model.MaRoundPlan;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 本轮计划的展示分路（后端一处实现）。所属域：runtime（application 层，纯计算）。
 *
 * <p>职责：把方案主锁定的计划成员按 {@code dependsOn} 拆成「并排线路」，
 * 供收口汇总按线路分组。前端中栏 / 计划卡的 {@code planLanesOf} 用的是同一套规则，
 * 两边门槛与线路序号必须一致，因此这里只做同一算法的后端实现，不另发明第二套分路。
 *
 * <p>门槛写死，与前端完全一致：
 * <ol>
 *   <li>只有 {@code dependencyDispatch === true} 的新计划才可能多路；旧计划 / 旧快照恒为一条；</li>
 *   <li>拆出的线路里至少两条各自带 2 个以上成员，才算「真有并行支路」；
 *       一条先后链、{@code dependsOn} 没写全的假多路、以及「A 单干 + B→C」的保守扇出
 *       都收成一条按名单顺序的平铺，不标线路名。</li>
 * </ol>
 *
 * <p>纯函数、不写库、不发事件；返回的线路与成员顺序只影响展示。
 */
public final class PlanLaneLayout {

    /** 单条线路至少要有这么多成员，才可能被算作「带后续的支路」 */
    private static final int MULTI_MEMBER_LANE = 2;

    /** 真正并行的线路至少要有这么多条 */
    private static final int PARALLEL_LANE_COUNT = 2;

    private PlanLaneLayout() {
    }

    /**
     * 一条展示线路。
     *
     * @param index   线路下标，从 0 开始；平铺时恒为 0
     * @param members 本线路成员，按计划名单顺序（即该路依赖顺序）
     */
    public record Lane(int index, List<MaPlanMember> members) {

        /** 空成员归一成不可变空表，避免下游拿到 null。 */
        public Lane {
            members = members == null ? List.of() : List.copyOf(members);
        }
    }

    /**
     * 算出计划应展示的线路。
     *
     * <p>返回值就是「该画几条」：真正两路时是两条以上带成员线路；其余情况只返回一条
     * （成员按计划名单顺序平铺），调用方据此决定要不要写「线路 N」标题。
     *
     * @param plan 本轮计划；可空
     * @return 线路列表；永远不为空（计划为空时是一条空线路）
     */
    public static List<Lane> of(MaRoundPlan plan) {
        List<MaPlanMember> members = plan == null || plan.members() == null ? List.of() : plan.members();
        // 旧计划 / 旧快照没有按依赖派工：历史记录就是一条队，回放不能改画成多路
        if (plan == null || !plan.dependencyDispatch() || members.isEmpty()) {
            return List.of(new Lane(0, members));
        }
        // 成员 key 在计划里的下标，既用于排序也用于认「本计划内」的前置。
        // 重复 key 只认第一次出现，与前端 findIndex 的排序口径一致
        Map<String, Integer> seqOf = new HashMap<>();
        for (int i = 0; i < members.size(); i++) {
            seqOf.putIfAbsent(members.get(i).key(), i);
        }
        // 无依赖的成员各起一条线：数组顺序只决定线路先后，不代表执行先后
        Map<String, Integer> laneOf = new LinkedHashMap<>();
        List<List<MaPlanMember>> buckets = new ArrayList<>();
        for (MaPlanMember member : members) {
            if (member.dependsOn().isEmpty()) {
                openLane(member, laneOf, buckets);
            }
        }
        // 有依赖的成员并到「第一个已落线的前置」所在线；反复扫描兼容前置排在其后的非法计划
        List<MaPlanMember> pending = new ArrayList<>();
        for (MaPlanMember member : members) {
            if (!member.dependsOn().isEmpty()) {
                pending.add(member);
            }
        }
        int guard = 0;
        while (!pending.isEmpty() && guard <= members.size()) {
            guard += 1;
            List<MaPlanMember> next = new ArrayList<>();
            for (MaPlanMember member : pending) {
                Integer laneIndex = null;
                for (String dependency : member.dependsOn()) {
                    Integer found = laneOf.get(dependency);
                    if (found != null) {
                        laneIndex = found;
                        break;
                    }
                }
                if (laneIndex == null) {
                    next.add(member);
                    continue;
                }
                laneOf.put(member.key(), laneIndex);
                buckets.get(laneIndex).add(member);
            }
            pending = next;
        }
        // 前置不在本计划里的成员（脏数据）各自兜底一条线，保证不丢人
        for (MaPlanMember member : pending) {
            openLane(member, laneOf, buckets);
        }
        // 同一路内按名单顺序排；不用这个顺序推断执行先后
        for (List<MaPlanMember> bucket : buckets) {
            bucket.sort((left, right) -> Integer.compare(
                    seqOf.getOrDefault(left.key(), Integer.MAX_VALUE),
                    seqOf.getOrDefault(right.key(), Integer.MAX_VALUE)));
        }
        if (!hasRealParallelBranches(buckets)) {
            // 门槛不满足：整份名单收成一条平铺，不套线路名、也不留空线路
            return List.of(new Lane(0, members));
        }
        List<Lane> lanes = new ArrayList<>(buckets.size());
        for (int i = 0; i < buckets.size(); i++) {
            lanes.add(new Lane(i, buckets.get(i)));
        }
        return List.copyOf(lanes);
    }

    /**
     * 门槛：至少两条线路各自还带着自己的后续成员。
     *
     * <p>只看「起点数 ≥ 2」不够：名单上几个人、依赖没写全时会被拆成一串单成员线，
     * 那是一位接一位上场，不是并行，一律收成一段。
     *
     * @param buckets 按依赖拆出的全部线路（成员已按名单顺序）
     * @return true 表示可以按线路展示
     */
    private static boolean hasRealParallelBranches(List<List<MaPlanMember>> buckets) {
        int carried = 0;
        for (List<MaPlanMember> bucket : buckets) {
            if (bucket.size() >= MULTI_MEMBER_LANE) {
                carried += 1;
            }
        }
        return carried >= PARALLEL_LANE_COUNT;
    }

    /**
     * 新建一条线路并把成员挂上去。
     *
     * @param member  该线第一个成员
     * @param laneOf  成员 key → 线路下标
     * @param buckets 线路成员表
     */
    private static void openLane(MaPlanMember member, Map<String, Integer> laneOf,
                                 List<List<MaPlanMember>> buckets) {
        int index = buckets.size();
        List<MaPlanMember> bucket = new ArrayList<>();
        bucket.add(member);
        buckets.add(bucket);
        laneOf.put(member.key(), index);
    }
}
