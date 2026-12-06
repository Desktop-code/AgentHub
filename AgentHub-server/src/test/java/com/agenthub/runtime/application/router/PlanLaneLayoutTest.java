package com.agenthub.runtime.application.router;

import com.agenthub.runtime.domain.model.MaPlanMember;
import com.agenthub.runtime.domain.model.MaRoundPlan;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 后端分路与前端中栏门槛对齐。所属域：runtime（application 层，纯计算）。
 *
 * <p>只验证「画几条线路」与「谁在哪条线」：真两路才拆，单线 / 旧计划 / 保守扇出
 * 一律收成一条按名单顺序的平铺。档位写死为「至少两条线路、且每条至少 2 个步骤」，
 * 与前端 {@code planLanesOf} 同一口径；两侧若只改一边，这里会先红。
 */
class PlanLaneLayoutTest {

    /** 旧计划没有依赖派工标记：即使成员带了 dependsOn，也不补分路。 */
    @Test
    void legacyPlanStaysOneFlatLane() {
        List<MaPlanMember> members = List.of(
                work("game_design", "玩法设计"),
                work("copy_draft", "文稿起草"),
                work("game_implement", "游戏实现", "game_design"),
                work("copy_review", "文案审核", "copy_draft"));

        List<PlanLaneLayout.Lane> lanes = PlanLaneLayout.of(plan(false, members));

        assertEquals(1, lanes.size());
        assertEquals(List.of("game_design", "copy_draft", "game_implement", "copy_review"), keysOf(lanes.get(0)));
        assertEquals(0, lanes.get(0).index());
    }

    /** 真两路：各条线路依次是「起点 → 自己的后续」，同路成员连续。 */
    @Test
    void realTwoLanesGroupEachDependencyChain() {
        List<MaPlanMember> members = List.of(
                work("game_design", "玩法设计"),
                work("copy_draft", "文稿起草"),
                work("game_implement", "游戏实现", "game_design"),
                gate("copy_review", "文案审核", "copy_draft"),
                gate("game_check", "游戏体验检查", "game_implement"));

        List<PlanLaneLayout.Lane> lanes = PlanLaneLayout.of(plan(true, members));

        assertEquals(2, lanes.size());
        assertEquals(List.of("game_design", "game_implement", "game_check"), keysOf(lanes.get(0)));
        assertEquals(List.of("copy_draft", "copy_review"), keysOf(lanes.get(1)));
        assertEquals(0, lanes.get(0).index());
        assertEquals(1, lanes.get(1).index());
    }

    /** 保守扇出「A 单干 + B→C」只有一条线带后续，不足中栏门槛，仍按名单顺序平铺。 */
    @Test
    void conservativeFanOutStaysOneFlatLane() {
        List<MaPlanMember> members = List.of(
                work("side_note", "资料整理"),
                work("copy_draft", "文稿起草"),
                gate("copy_review", "文案审核", "copy_draft"));

        List<PlanLaneLayout.Lane> lanes = PlanLaneLayout.of(plan(true, members));

        assertEquals(1, lanes.size());
        assertEquals(List.of("side_note", "copy_draft", "copy_review"), keysOf(lanes.get(0)));
    }

    /** @return 计划；门 / 汇合 / 光标走默认，只关心派工标记与成员依赖 */
    private static MaRoundPlan plan(boolean dependencyDispatch, List<MaPlanMember> members) {
        return new MaRoundPlan("ma-plan-lane-test", 1, members, null, null, null, dependencyDispatch);
    }

    /** @return 普通执行成员，带直接前置 */
    private static MaPlanMember work(String key, String title, String... dependsOn) {
        return new MaPlanMember(key, title, MaPlanMember.ROLE_WORK, "", List.of(dependsOn), false);
    }

    /** @return 检查成员，带直接前置 */
    private static MaPlanMember gate(String key, String title, String... dependsOn) {
        return new MaPlanMember(key, title, MaPlanMember.ROLE_GATE, "", List.of(dependsOn), false);
    }

    /** @return 该线路成员的 key，按展示顺序 */
    private static List<String> keysOf(PlanLaneLayout.Lane lane) {
        return lane.members().stream().map(MaPlanMember::key).toList();
    }
}
