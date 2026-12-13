package com.agenthub.runtime.application.router;

import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.agent.domain.model.AgentRoute;
import com.agenthub.runtime.domain.model.MaPlanGate;
import com.agenthub.runtime.domain.model.MaPlanMember;
import com.agenthub.runtime.domain.model.PlanView;
import com.agenthub.runtime.domain.model.StepView;
import com.agenthub.runtime.domain.model.TrialTurn;
import com.agenthub.runtime.domain.service.TrialProgress;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 闸门回修的计划光标与轮次。所属域：runtime 的测试（MA 专用）。
 *
 * <p>不连库、不打模型。钉住「交回不新开计划」这件事：
 * 同一 planId 原位把光标退回已上场的交付者、补课与复检共用回修轮次、
 * 回修计数可随停等快照恢复，续跑不会把到顶计数清零。
 */
class GateReworkPlanTrackerTest {

    /**
     * 检查不通过：光标回到「实现」，计划 id / 版本 / 成员数都不变。
     */
    @Test
    void reworkMovesCursorBackOnSamePlan() {
        List<RoutedIntent> intents = roster();
        Capture progress = new Capture();
        SchemeRoundPlanTracker tracker = SchemeRoundPlanTracker.start(7L, 0, "", "turn-1", intents,
                SchemePlanRoster.gatesOf(intents), progress);
        assertNotNull(tracker);
        tracker.start();
        String planId = tracker.planId();
        int memberCount = tracker.plan().size();

        tracker.beforeStep(0, intents.get(0));
        tracker.afterStep(0, outcome(intents.get(0), "用哪种语言？"));
        tracker.beforeStep(1, intents.get(1));
        tracker.afterStep(1, outcome(intents.get(1), "已写入 tic-tac-toe.html"));
        tracker.beforeStep(2, intents.get(2));
        tracker.afterStep(2, outcome(intents.get(2), "缺平局判定"));

        SchemeRoundPlanTracker.ReworkTicket ticket = tracker.beginRework("game_experience_check");
        assertNotNull(ticket);
        assertEquals("game_implement", ticket.reworkToKey(), "交回检查前面最近的交付者");
        assertEquals(2, ticket.reworkStepIndex(), "光标回到原计划第 2 步，不新增一行");
        assertEquals(1, ticket.round(), "第一次补课是第 1 轮回修");
        assertEquals(planId, tracker.planId(), "同一 planId 原位更新");
        assertEquals(memberCount, tracker.plan().size(), "成员数不因交回变长");
        assertEquals(2, tracker.plan().cursor().stepIndex());
        assertEquals("game_implement", tracker.plan().cursor().currentKey());
        assertEquals(1, tracker.reworkCount("game_experience_check"));

        // 补课 / 复检按 key 推进：不依赖 intents 下标，步骤仍是原来那两行
        tracker.beginStepAt("game_implement");
        assertEquals(2, tracker.plan().cursor().stepIndex());
        tracker.afterStepAt("game_implement", outcome(intents.get(1), "已补平局判定"));
        tracker.beginStepAt("game_experience_check");
        assertEquals(3, tracker.plan().cursor().stepIndex());

        // 所有计划帧都必须是同一个 planId，不能出现第二张计划卡
        assertTrue(progress.plans.stream().allMatch(view -> planId.equals(view.planId())));
        // 补课与复检都带轮次，且同一轮回修里一致
        int reworkRounds = progress.steps.stream()
                .filter(step -> "game_implement".equals(step.memberKey()))
                .mapToInt(step -> step.round() == null ? 0 : step.round())
                .max().orElse(0);
        assertEquals(1, reworkRounds, "第一次补课的步骤轮次为 1");
    }

    /**
     * 第二次回修轮次变成 2；计数可导出并按快照恢复，续跑不会把上限清零。
     */
    @Test
    void reworkCountSurvivesPauseSnapshot() {
        List<RoutedIntent> intents = roster();
        SchemeRoundPlanTracker tracker = SchemeRoundPlanTracker.start(7L, 0, "", "turn-2", intents,
                SchemePlanRoster.gatesOf(intents), new Capture());
        assertNotNull(tracker);
        tracker.start();
        tracker.beginRework("game_experience_check");
        assertEquals(1, tracker.reworkCount("game_experience_check"));

        Map<String, Integer> saved = tracker.reworkCounts();
        assertEquals(1, saved.get("game_experience_check"));

        // 模拟停等后续跑：同一 planId 重建跟踪器（已完成询问 + 待跑的交付 / 检查），再恢复计数
        SchemeRoundPlanTracker resumed = SchemeRoundPlanTracker.resume(tracker.planId(), tracker.version(),
                0, doneMembers(intents, 1), List.of(intents.get(1), intents.get(2)),
                SchemePlanRoster.gatesOf(intents), new Capture());
        assertNotNull(resumed);
        resumed.restoreReworkCounts(saved);
        assertEquals(1, resumed.reworkCount("game_experience_check"), "续跑恢复已用掉的补课次数");

        // 第二次补课变成第 2 轮
        SchemeRoundPlanTracker.ReworkTicket second = resumed.beginRework("game_experience_check");
        assertNotNull(second);
        assertEquals(2, second.round());
        assertEquals(2, resumed.reworkCount("game_experience_check"));
        assertEquals(tracker.planId(), resumed.planId(), "续跑沿用同一张计划卡");
    }

    /**
     * 到顶卡「再判一次」标记与回修计数同表落库，续跑后不会重新弹回已用过的卡。
     */
    @Test
    void capRecheckFlagSurvivesPauseSnapshot() {
        List<RoutedIntent> intents = roster();
        SchemeRoundPlanTracker tracker = SchemeRoundPlanTracker.start(7L, 0, "", "turn-cap", intents,
                SchemePlanRoster.gatesOf(intents), new Capture());
        assertNotNull(tracker);
        tracker.start();
        tracker.markCapRecheck("game_experience_check");

        Map<String, Integer> saved = tracker.reworkCounts();
        assertEquals(1, saved.get(SchemeRoundPlanTracker.CAP_RECHECK_PREFIX + "game_experience_check"),
                "标记并进同一份落库 map");

        SchemeRoundPlanTracker resumed = SchemeRoundPlanTracker.resume(tracker.planId(), tracker.version(),
                0, doneMembers(intents, 1), List.of(intents.get(1), intents.get(2)),
                SchemePlanRoster.gatesOf(intents), new Capture());
        assertNotNull(resumed);
        resumed.restoreReworkCounts(saved);
        assertTrue(resumed.capRechecked("game_experience_check"), "续跑恢复后仍认得这张到顶卡已用过");
    }

    /**
     * 计划卡不出现「待批准」：首版直接 EXECUTING。
     */
    @Test
    void planStartsWithExecutingNotPending() {
        List<RoutedIntent> intents = roster();
        Capture progress = new Capture();
        SchemeRoundPlanTracker tracker = SchemeRoundPlanTracker.start(7L, 0, "", "turn-3", intents,
                SchemePlanRoster.gatesOf(intents), progress);
        assertNotNull(tracker);
        tracker.start();
        assertEquals("EXECUTING", progress.plans.get(0).state().name());
        assertTrue(progress.plans.get(0).steps().size() == 3);
    }

    private static List<RoutedIntent> roster() {
        return List.of(
                intent("game_ask_language", 10, "询问实现语言", "只负责询问用户想用哪种语言，不写代码"),
                intent("game_implement", 20, "游戏实现", "按确认的语言写代码，输出完整可运行程序"),
                intent("game_experience_check", 30, "游戏体验检查", "按验收标准检查实现，缺项只列清单"));
    }

    private static List<MaPlanMember> doneMembers(List<RoutedIntent> intents, int count) {
        List<MaPlanMember> done = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            RoutedIntent intent = intents.get(i);
            done.add(new MaPlanMember(intent.candidate().route().getRouteKey(),
                    intent.candidate().agent().getName(), MaPlanMember.ROLE_WORK));
        }
        return done;
    }

    private static RoutedIntent intent(String key, int order, String name, String description) {
        AgentRoute route = new AgentRoute();
        route.setId((long) order);
        route.setRouteKey(key);
        route.setSortOrder(order);
        AgentDef agent = new AgentDef();
        agent.setId((long) order + 100);
        agent.setName(name);
        agent.setDescription(description);
        return new RoutedIntent(new Candidate(route, agent), "子问", "判定", null);
    }

    private static ChildOutcome outcome(RoutedIntent intent, String text) {
        TrialTurn turn = new TrialTurn();
        turn.setAssistantText(text);
        return ChildOutcome.ok(intent, List.of(), turn);
    }

    /**
     * 只收集计划与步骤的进度出口；不参与出站。
     */
    private static final class Capture implements TrialProgress {
        private final List<PlanView> plans = new ArrayList<>();
        private final List<StepView> steps = new ArrayList<>();

        @Override
        public void phase(String phase) {
        }

        @Override
        public void route(String summary) {
        }

        @Override
        public void reasoning(String delta) {
        }

        @Override
        public void tool(String name, String arguments, String result, boolean success) {
        }

        @Override
        public void assistant(String delta) {
        }

        @Override
        public void plan(PlanView plan) {
            plans.add(plan);
        }

        @Override
        public void step(StepView step) {
            steps.add(step);
        }
    }
}
