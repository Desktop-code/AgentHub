package com.agenthub.runtime.application.router;

import com.agenthub.runtime.domain.model.MaPlanMember;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 线路目录分配：并行轨道连续编号、同线成员共用目录、屏障不新开线。所属域：runtime（application 层，纯计算）。
 *
 * <p>这些断言直接对应手点时暴露的三个现象：跳号（lane-1/2/4/5）、
 * 起草与审校各建一条 lane、闸门落到运行根把兄弟 lane 当普通子目录读。
 */
class PlanLaneAssignmentTest {

    /** 两路并行：无依赖起点各一条线，后续成员按依赖并入，编号从 1 连续。 */
    @Test
    void parallelTracksAreNumberedFromOneWithoutGaps() {
        List<MaPlanMember> members = List.of(
                work("game_design", "玩法设计"),
                work("copy_draft", "文稿起草"),
                work("game_implement", "游戏实现", "game_design"),
                gate("copy_review", "文案审核", "copy_draft"),
                gate("game_check", "游戏体验检查", "game_implement"));

        Map<String, PlanLaneAssignment.Lane> lanes = assign(members);

        assertEquals(1, lanes.get("game_design").index());
        assertEquals(2, lanes.get("copy_draft").index());
        // 同一条线上的后续 / 审校共用开线成员的线路，不另建 lane
        assertEquals(1, lanes.get("game_implement").index());
        assertEquals(2, lanes.get("copy_review").index());
        assertEquals(1, lanes.get("game_check").index());
        assertEquals("game_design", lanes.get("game_implement").memberKey());
        assertEquals("copy_draft", lanes.get("copy_review").memberKey());
        // 只有两条并行轨道，不再出现 lane-4 / lane-5
        assertFalse(lanes.values().stream().anyMatch(lane -> lane.index() > 2));
    }

    /** 屏障没有前置时不新开线：留在运行根，不把 lane-* 变成它的普通子目录。 */
    @Test
    void barrierWithoutDependencyStaysOnRunRoot() {
        List<MaPlanMember> members = List.of(
                gate("preflight", "开工前确认"),
                work("copy_draft", "文稿起草"));

        Map<String, PlanLaneAssignment.Lane> lanes = assign(members);

        assertEquals(0, lanes.get("preflight").index());
        assertFalse(lanes.get("preflight").isolated());
        assertEquals(1, lanes.get("copy_draft").index());
    }

    /** 单线计划（每个成员都依赖前一位）仍从 1 起一条线，不按步骤号跳号。 */
    @Test
    void singleChainKeepsOneLane() {
        List<MaPlanMember> members = List.of(
                work("step_one", "第一步"),
                work("step_two", "第二步", "step_one"),
                work("step_three", "第三步", "step_two"));

        Map<String, PlanLaneAssignment.Lane> lanes = assign(members);

        assertTrue(lanes.values().stream().allMatch(lane -> lane.index() == 1));
    }

    /** 前置排在成员之后的脏计划：不抛异常、不丢人，按新起点兜底成独立线路。 */
    @Test
    void dependencyPointingForwardStillGetsALane() {
        List<MaPlanMember> members = List.of(
                work("late_dep", "后置成员", "early_member"),
                work("early_member", "前置成员"));

        Map<String, PlanLaneAssignment.Lane> lanes = assign(members);

        assertEquals(1, lanes.get("late_dep").index());
        assertEquals(2, lanes.get("early_member").index());
        assertEquals(2, lanes.size());
    }

    private static Map<String, PlanLaneAssignment.Lane> assign(List<MaPlanMember> members) {
        return PlanLaneAssignment.of(members,
                member -> MaPlanMember.ROLE_GATE.equals(member.role()),
                MaPlanMember::key);
    }

    private static MaPlanMember work(String key, String title, String... dependsOn) {
        return new MaPlanMember(key, title, MaPlanMember.ROLE_WORK, "", List.of(dependsOn), false);
    }

    private static MaPlanMember gate(String key, String title, String... dependsOn) {
        return new MaPlanMember(key, title, MaPlanMember.ROLE_GATE, "", List.of(dependsOn), false);
    }
}
