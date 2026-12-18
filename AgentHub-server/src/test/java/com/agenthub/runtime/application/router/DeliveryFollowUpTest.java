package com.agenthub.runtime.application.router;

import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.agent.domain.model.AgentRoute;
import com.agenthub.runtime.domain.model.AgentChoice;
import com.agenthub.runtime.domain.model.GeneratedFile;
import com.agenthub.runtime.domain.model.MaPauseMember;
import com.agenthub.runtime.domain.model.MaPauseSnapshot;
import com.agenthub.runtime.domain.model.MaPlanGate;
import com.agenthub.runtime.domain.model.TrialTurn;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 只选定交付方式之后的续跑计划。所属域：runtime 的 application（MA 专用）。
 *
 * <p>不按会话、成员名或选项文案分支。结构化不通过走原有交回；还没有结论时用本轮交付继续检查。
 */
class DeliveryFollowUpTest {

    /** 检查已记下不通过时，交付里即使有一段非空自述，也交回修复，不重跑同一位。 */
    @Test
    void recordedFailHandsBackEvenWhenASummaryExists() {
        String summary = "已经改过一版，请再看。";
        MaPauseSnapshot state = pausedFail("缺少可核对正文");
        state.setDone(List.of(done("writer", summary)));
        state.setChoice(AgentChoice.of("材料怎么交？",
                List.of(new AgentChoice.Option("paste", "选项甲乙丙"))));

        DeliveryFollowUp.ResumePlan plan = DeliveryFollowUp.plan(
                state, policy(), null, Map.of(), List.of(intent("gate", "检查", false)), List.of());

        assertEquals(DeliveryFollowUp.Kind.REWORK, plan.kind());
        assertEquals("writer", keyOf(plan.intents().get(0)));
        assertEquals("gate", keyOf(plan.intents().get(1)));
        assertEquals("REWORK", plan.sources().get(0).getStepKind());
        assertTrue(plan.sources().get(0).getPreviousGateText().contains(summary));
        assertEquals("", plan.modelText());
        assertFalse(plan.modelText().contains("选项甲乙丙"));
    }

    /** 还没有结构化结论、本轮已有正文：用这份正文继续检查，不带刚才的选项。 */
    @Test
    void existingDeliveryContinuesTheCheckWhenNoVerdictWasRecorded() {
        String body = "这里是已经写出的说明正文。";
        MaPauseSnapshot state = pausedWithoutVerdict();
        state.setDone(List.of(done("writer", body)));
        state.setChoice(AgentChoice.of("材料怎么交？",
                List.of(new AgentChoice.Option("paste", "选项甲乙丙"))));

        DeliveryFollowUp.ResumePlan plan = DeliveryFollowUp.plan(
                state, policy(), null, Map.of(), List.of(intent("gate", "检查", true)), List.of());

        assertEquals(DeliveryFollowUp.Kind.CONTINUE, plan.kind());
        assertTrue(plan.modelText().contains(body));
        assertTrue(plan.modelText().contains("继续原来的检查"));
        assertFalse(plan.modelText().contains("选项甲乙丙"));
        assertFalse(plan.modelText().contains("不要再重复同一个问题"));
    }

    /** 还没有结论、也没有正文或产物：继续检查并标明没有可核对正文，不停等用户。 */
    @Test
    void missingBodyStillContinuesInsteadOfWaiting() {
        MaPauseSnapshot state = pausedWithoutVerdict();
        state.setDone(List.of(done("writer", "")));

        DeliveryFollowUp.ResumePlan plan = DeliveryFollowUp.plan(
                state, policy(), null, Map.of(), List.of(), List.of());

        assertEquals(DeliveryFollowUp.Kind.CONTINUE, plan.kind());
        assertTrue(plan.modelText().contains("没有可核对正文"));
    }

    /** 只有产物、没有正文，也算本轮已有交付，继续检查。 */
    @Test
    void artifactAloneContinuesTheCheck() {
        MaPauseMember writer = done("writer", "");
        TrialTurn turn = writer.getTurn();
        turn.getFiles().add(new GeneratedFile("notes/spec.md", 12));
        MaPauseSnapshot state = pausedWithoutVerdict();
        state.setDone(List.of(writer));

        DeliveryFollowUp.ResumePlan plan = DeliveryFollowUp.plan(
                state, policy(), null, Map.of(), List.of(), List.of());

        assertEquals(DeliveryFollowUp.Kind.CONTINUE, plan.kind());
        assertTrue(plan.modelText().contains("notes/spec.md"));
    }

    /** 上一步留下的缺口不是这次的结论：没有这次记下的结论时不交回。 */
    @Test
    void previousUnmetWithoutARecordedVerdictDoesNotRework() {
        MaPauseSnapshot state = pausedWithoutVerdict();
        state.getPausedMember().setUnmet(List.of("上一步的缺口"));
        state.setDone(List.of(done("writer", "已有正文")));

        DeliveryFollowUp.ResumePlan plan = DeliveryFollowUp.plan(
                state, policy(), null, Map.of(), List.of(), List.of());

        assertEquals(DeliveryFollowUp.Kind.CONTINUE, plan.kind());
        assertTrue(DeliveryFollowUp.recordedOf(state.getPausedMember()) == null);
    }

    /** 结构化已经通过且后面还有成员：检查不再重跑。 */
    @Test
    void recordedPassSkipsTheGateAndKeepsTheRest() {
        MaPauseMember paused = new MaPauseMember();
        paused.setRouteKey("gate");
        paused.setSubQuery("整理一份说明");
        paused.setRecordedVerdict("PASS");
        paused.setRecordedReason("内容可核对");
        MaPauseSnapshot state = new MaPauseSnapshot();
        state.setPausedMember(paused);
        RoutedIntent later = intent("later", "后续", false);

        DeliveryFollowUp.ResumePlan plan = DeliveryFollowUp.plan(
                state, policy(), null, Map.of(),
                List.of(intent("gate", "检查", true), later),
                List.of(new MaPauseMember(), new MaPauseMember()));

        assertEquals(DeliveryFollowUp.Kind.SKIP_GATE, plan.kind());
        assertEquals(1, plan.intents().size());
        assertEquals("later", keyOf(plan.intents().get(0)));
    }

    /** 回修到顶仍是原来的停等，不改成等用户贴正文，也不再交回。 */
    @Test
    void exhaustedReworkStillPauses() {
        List<RoutedIntent> roster = List.of(intent("writer", "交付", false), intent("gate", "检查", true));
        SchemeRoundPlanTracker tracker = SchemeRoundPlanTracker.start(
                1L, 0, "", "turn", roster,
                List.of(new MaPlanGate("gate", "writer", 1, MaPlanGate.ON_EXHAUST_STOP)), null);
        tracker.restoreReworkCounts(Map.of("gate", 1));
        MaPauseSnapshot state = pausedFail("仍不通过");
        state.setDone(List.of(done("writer", "已有正文")));

        DeliveryFollowUp.ResumePlan plan = DeliveryFollowUp.plan(
                state, GateReworkPolicy.ofLocked(
                        List.of(new MaPlanGate("gate", "writer", 1, MaPlanGate.ON_EXHAUST_STOP)), roster),
                tracker, Map.of(), roster, List.of());

        assertEquals(DeliveryFollowUp.Kind.PAUSE, plan.kind());
        assertEquals(MaDynamicAddTexts.TRIGGER_GATE_EXHAUSTED_NOTE, plan.note());
        assertTrue(plan.pauseChoice() != null);
    }

    /** 已经答过的询问型成员不在交回队列里再问一遍。 */
    @Test
    void answeredAskOnlyMemberIsNotAskedAgain() {
        RoutedIntent ask = intent("ask", "询问范围", false);
        List<RoutedIntent> roster = List.of(
                intent("writer", "交付", false), ask, intent("gate", "检查", true));
        SchemeRoundPlanTracker tracker = SchemeRoundPlanTracker.start(
                1L, 0, "", "turn", roster,
                List.of(new MaPlanGate("gate", "writer", 2, "")), null);
        MaPauseSnapshot state = pausedFail("缺少条目");
        state.setDone(List.of(done("writer", "上一版"), done("ask", "已经问过")));
        Map<String, Candidate> byKey = new LinkedHashMap<>();
        byKey.put("ask", ask.candidate());

        DeliveryFollowUp.ResumePlan plan = DeliveryFollowUp.plan(
                state, GateReworkPolicy.ofLocked(
                        List.of(new MaPlanGate("gate", "writer", 2, "")), roster),
                tracker, byKey, List.of(intent("gate", "检查", true)), List.of());

        assertEquals(DeliveryFollowUp.Kind.REWORK, plan.kind());
        List<String> keys = plan.intents().stream().map(DeliveryFollowUpTest::keyOf).toList();
        assertEquals(List.of("writer", "gate"), keys);
    }

    private static MaPauseSnapshot pausedFail(String unmet) {
        MaPauseMember paused = new MaPauseMember();
        paused.setRouteKey("gate");
        paused.setSubQuery("整理一份说明");
        paused.setRecordedVerdict("FAIL");
        paused.setRecordedReason(unmet);
        paused.setRecordedUnmet(List.of(unmet));
        MaPauseSnapshot state = new MaPauseSnapshot();
        state.setPausedMember(paused);
        return state;
    }

    private static MaPauseSnapshot pausedWithoutVerdict() {
        MaPauseMember paused = new MaPauseMember();
        paused.setRouteKey("gate");
        paused.setSubQuery("整理一份说明");
        MaPauseSnapshot state = new MaPauseSnapshot();
        state.setPausedMember(paused);
        return state;
    }

    private static MaPauseMember done(String routeKey, String answer) {
        MaPauseMember member = new MaPauseMember();
        member.setRouteKey(routeKey);
        TrialTurn turn = new TrialTurn();
        turn.setAssistantText(answer);
        member.setTurn(turn);
        return member;
    }

    private static GateReworkPolicy policy() {
        return GateReworkPolicy.ofLocked(
                List.of(new MaPlanGate("gate", "writer", 2, "")),
                List.of(intent("writer", "交付", false), intent("gate", "检查", true)));
    }

    private static RoutedIntent intent(String routeKey, String name, boolean gate) {
        AgentRoute route = new AgentRoute();
        route.setRouteKey(routeKey);
        AgentDef agent = new AgentDef();
        agent.setName(name);
        agent.setDescription("负责" + name);
        return new RoutedIntent(new Candidate(route, agent, null, null, gate), "整理一份说明", "判定", null);
    }

    private static String keyOf(RoutedIntent intent) {
        return intent.candidate().route().getRouteKey();
    }
}
