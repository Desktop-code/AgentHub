package com.agenthub.runtime.application.router;

import com.agenthub.runtime.domain.model.MaPlanMember;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 闸门回修的计划顺序回放。所属域：runtime 的测试（MA 专用）。
 *
 * <p>只算顺序，不调模型、不落库：给定当前生效的那份计划，回放必须
 * 「交付者修复在前、同一道检查复检在后、计划里排在交付者与闸门之间的普通成员按原位带上」。
 * 中间成员即使在这一轮更早的时候已经跑过，也要再按计划上场；交付者之前的步骤不重跑；
 * 正在跑 / 缺结论的成员不在这段重派；询问 / 另一道检查 / 委托目标也按计划原位参与，
 * 已答过的询问由调用方按「已有答案不再问」排除，这里不额外生成落盘 / 写文件步。
 */
class PlanReworkReplayTest {

    /** 开场计划：实现 → 点评 → 检查（检查只依赖实现）。 */
    private static final List<MaPlanMember> OPENING_PLAN = List.of(
            member("game_implement", MaPlanMember.ROLE_WORK, List.of()),
            member("play_review", MaPlanMember.ROLE_WORK, List.of("game_implement")),
            member("game_experience_check", MaPlanMember.ROLE_GATE, List.of("game_implement")),
            member("closing_note", MaPlanMember.ROLE_WORK, List.of("game_experience_check")));

    /**
     * 没补人的一轮：回修带上计划里排在交付者与检查之间的点评。
     */
    @Test
    void keepsMiddleMemberBetweenDelivererAndGate() {
        List<MaPlanMember> replay = PlanReworkReplay.order(OPENING_PLAN, "game_implement",
                "game_experience_check", Set.of());

        assertEquals(List.of("game_implement", "play_review", "game_experience_check"), keys(replay),
                "交付者修复 → 计划里的点评 → 同一道检查复检");
    }

    /**
     * 中间成员在检查第一次不通过之前已经跑过：交付者修好之后仍要按当前计划再上场一次，
     * 不能因为「已经跑过」就跳过。
     */
    @Test
    void replaysMiddleMemberEvenIfAlreadyRan() {
        // 回放不再接收「已完成」名单：跑过的中间成员不是跳过理由
        List<MaPlanMember> replay = PlanReworkReplay.order(OPENING_PLAN, "game_implement",
                "game_experience_check", Set.of());

        assertEquals(List.of("game_implement", "play_review", "game_experience_check"), keys(replay),
                "点评跑过一次也按当前计划再上场，然后才复检");
    }

    /**
     * 正在跑 / 缺结论的成员不在这段回放里重派：它们已经在自己那一路执行或正等停等。
     */
    @Test
    void skipsBusyMembers() {
        List<MaPlanMember> replay = PlanReworkReplay.order(OPENING_PLAN, "game_implement",
                "game_experience_check", Set.of("play_review"));

        assertEquals(List.of("game_implement", "game_experience_check"), keys(replay),
                "正在跑的点评不能被同一轮回放再派一次");
    }

    /**
     * 交付者之前的步骤已经在各自计划位置完成，不在这段回放里重跑。
     */
    @Test
    void neverReplaysStepsBeforeDeliverer() {
        List<MaPlanMember> members = List.of(
                member("ask_scope", MaPlanMember.ROLE_WORK, List.of()),
                member("game_implement", MaPlanMember.ROLE_WORK, List.of("ask_scope")),
                member("play_review", MaPlanMember.ROLE_WORK, List.of("game_implement")),
                member("game_experience_check", MaPlanMember.ROLE_GATE, List.of("game_implement")));

        List<MaPlanMember> replay = PlanReworkReplay.order(members, "game_implement",
                "game_experience_check", Set.of());

        assertEquals(List.of("game_implement", "play_review", "game_experience_check"), keys(replay),
                "排在交付者前面的询问步不在回放里");
    }

    /**
     * 补人后：按模型新给出的那份计划顺序回放，中间成员一并带上。
     */
    @Test
    void followsReplannedOrderAfterDynamicAdd() {
        List<MaPlanMember> replanned = List.of(
                member("game_implement", MaPlanMember.ROLE_WORK, List.of()),
                member("compat_qa", MaPlanMember.ROLE_WORK, List.of("game_implement")),
                member("play_review", MaPlanMember.ROLE_WORK, List.of("compat_qa")),
                member("game_experience_check", MaPlanMember.ROLE_GATE, List.of("game_implement")));

        List<MaPlanMember> replay = PlanReworkReplay.order(replanned, "game_implement",
                "game_experience_check", Set.of());

        assertEquals(List.of("game_implement", "compat_qa", "play_review", "game_experience_check"),
                keys(replay), "回修按新计划顺序继续，不绕开新规划里排在检查前面的成员");
    }

    /**
     * 询问 / 其它检查等屏障也按当前计划原位参与这段回放，不单独拿掉；
     * 已答过的询问由调用方按「已有答案不再问」排除，顺序层不做类型特判。
     */
    @Test
    void keepsBarriersInsideTheReworkRange() {
        List<MaPlanMember> members = List.of(
                member("game_implement", MaPlanMember.ROLE_WORK, List.of()),
                new MaPlanMember("ask_then_confirm", "询问确认", MaPlanMember.ROLE_WORK,
                        "只负责询问，不产出交付物", List.of("game_implement"), true),
                member("inner_check", MaPlanMember.ROLE_GATE, List.of("ask_then_confirm")),
                member("game_experience_check", MaPlanMember.ROLE_GATE, List.of("game_implement")));

        List<MaPlanMember> replay = PlanReworkReplay.order(members, "game_implement",
                "game_experience_check", Set.of());

        assertEquals(List.of("game_implement", "ask_then_confirm", "inner_check", "game_experience_check"),
                keys(replay), "询问与另一道检查都按计划原位再上场，然后才复检失败的那道检查");
    }

    /**
     * 计划里定位不到可信顺序时返回空：调用方退回原来的「修复 + 复检」两步。
     */
    @Test
    void emptyWhenDelivererIsNotBeforeGate() {
        List<MaPlanMember> members = List.of(
                member("game_experience_check", MaPlanMember.ROLE_GATE, List.of()),
                member("game_implement", MaPlanMember.ROLE_WORK, List.of("game_experience_check")));

        assertTrue(PlanReworkReplay.order(members, "game_implement", "game_experience_check",
                Set.of()).isEmpty(), "交付者不在闸门之前时没有可信的计划顺序");
        assertTrue(PlanReworkReplay.order(members, "ghost", "game_experience_check", Set.of()).isEmpty(),
                "交付者不在计划里时同样交给调用方兜底");
    }

    /**
     * 回放里不出现落盘 / 写文件步骤：长度只由计划成员决定。
     */
    @Test
    void neverAppendsExtraSteps() {
        List<MaPlanMember> replay = PlanReworkReplay.order(OPENING_PLAN, "game_implement",
                "game_experience_check", Set.of());

        assertEquals(3, replay.size(), "只有计划里的三位成员，不额外插写文件步");
    }

    /**
     * 造一位计划成员。
     *
     * @param key      候选路由键
     * @param role     WORK / GATE
     * @param dependsOn 前置成员 key
     * @return 计划成员
     */
    private static MaPlanMember member(String key, String role, List<String> dependsOn) {
        return new MaPlanMember(key, key, role, "子任务", dependsOn,
                MaPlanMember.ROLE_GATE.equals(role));
    }

    /**
     * @param members 计划成员
     * @return 路由键列表
     */
    private static List<String> keys(List<MaPlanMember> members) {
        return members.stream().map(MaPlanMember::key).toList();
    }
}
