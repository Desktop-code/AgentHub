package com.agenthub.runtime.domain.service;

import com.agenthub.runtime.domain.model.MaPlanCursor;
import com.agenthub.runtime.domain.model.MaPlanGate;
import com.agenthub.runtime.domain.model.MaPlanJoin;
import com.agenthub.runtime.domain.model.MaPlanMember;
import com.agenthub.runtime.domain.model.MaRoundPlan;
import com.agenthub.runtime.domain.model.PlanState;
import com.agenthub.runtime.domain.model.PlanStep;
import com.agenthub.runtime.domain.model.PlanView;
import com.agenthub.runtime.domain.model.StepState;
import com.agenthub.runtime.domain.model.StepView;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 计划事件正文的形状：落库与出站必须同一套字段。
 */
class PlanJsonTest {

    @Test
    void planRoundTripKeepsStepsAndState() {
        PlanView view = new PlanView("plan-abc", PlanState.PENDING,
                List.of(new PlanStep(1, "查天气", "北京"), new PlanStep(2, "给建议", "")));
        String json = PlanJson.planPayload(view);
        PlanView parsed = PlanJson.parsePlan(json).orElseThrow();
        assertEquals("plan-abc", parsed.planId());
        assertEquals(PlanState.PENDING, parsed.state());
        assertEquals(2, parsed.steps().size());
        assertEquals("查天气", parsed.steps().get(0).title());
        assertEquals("北京", parsed.steps().get(0).detail());
    }

    @Test
    void stateOnlyPlanHasNoSteps() {
        PlanView view = new PlanView("plan-abc", PlanState.EXECUTING, List.of());
        PlanView parsed = PlanJson.parsePlan(PlanJson.planPayload(view)).orElseThrow();
        assertEquals(PlanState.EXECUTING, parsed.state());
        assertTrue(parsed.steps().isEmpty());
    }

    @Test
    void stepPayloadCarriesStateAndText() {
        String json = PlanJson.stepPayload(new StepView(2, "查天气", StepState.DONE, "晴 25℃"));
        assertTrue(json.contains("\"seq\":2"));
        assertTrue(json.contains("\"state\":\"DONE\""));
        assertTrue(json.contains("晴 25℃"));
    }

    @Test
    void unknownStateIsNotReportedAsDone() {
        // 状态缺失按失败处理：伪装成完成会让界面给出错误结论
        PlanView parsed = PlanJson.parsePlan("{\"planId\":\"p\",\"steps\":[]}").orElseThrow();
        assertEquals(PlanState.FAILED, parsed.state());
    }

    /**
     * 方案本轮计划：全模型字段一次写全并回读，旧单 Agent 计划仍是三列 + 步骤。
     */
    @Test
    void roundPlanRoundTripKeepsFullModel() {
        MaRoundPlan plan = new MaRoundPlan("ma-7-0-root-12", 2,
                List.of(new MaPlanMember("game_implement", "游戏实现", MaPlanMember.ROLE_WORK),
                        new MaPlanMember("game_experience_check", "体验检查", MaPlanMember.ROLE_GATE),
                        new MaPlanMember("play_review", "游戏点评", MaPlanMember.ROLE_WORK)),
                List.of(new MaPlanGate("game_experience_check", "game_implement", 3,
                        MaPlanGate.ON_EXHAUST_ACCEPT_CURRENT)),
                new MaPlanJoin("WAIT_ALL", "TIMEOUT_DEGRADE", "PARTIAL_SUCCESS"),
                new MaPlanCursor(2, "game_experience_check", 2, MaPlanCursor.STATE_EXECUTING));
        PlanView view = new PlanView("ma-7-0-root-12", PlanState.EXECUTING,
                List.of(new PlanStep(1, "游戏实现", "角色：执行 · 顺序 1/3")), plan);

        PlanView parsed = PlanJson.parsePlan(PlanJson.planPayload(view)).orElseThrow();
        MaRoundPlan back = parsed.maPlan();
        assertNotNull(back);
        assertEquals(2, back.version());
        assertEquals(3, back.members().size());
        assertEquals("game_experience_check", back.members().get(1).key());
        assertEquals(MaPlanMember.ROLE_GATE, back.members().get(1).role());
        assertEquals(1, back.gates().size());
        assertEquals("game_implement", back.gates().get(0).reworkToKey());
        assertEquals(3, back.gates().get(0).maxRounds());
        assertEquals("WAIT_ALL", back.join().policy());
        assertEquals(2, back.cursor().stepIndex());
        assertEquals(2, back.cursor().round());
        assertEquals(MaPlanCursor.STATE_EXECUTING, back.cursor().state());
        // 派工身份稳定：同一步同一轮重入不变
        assertEquals("ma-7-0-root-12#2@2", back.dispatchId(2, 2));
    }

    /**
     * 动态补人展示：重排路线与补人键随计划落库，回读后能画出规划条下面那一小行。
     *
     * <p>旧单 Agent 计划不写这两个字段，回放形状不变。
     */
    @Test
    void replannedRouteAndAddedKeysRoundTripForDynamicAdd() {
        MaRoundPlan plan = new MaRoundPlan("ma-10-0-root-12", 2,
                List.of(new MaPlanMember("design", "游戏玩法设计", MaPlanMember.ROLE_WORK),
                        new MaPlanMember("check", "游戏体验检查", MaPlanMember.ROLE_GATE),
                        new MaPlanMember("implement", "游戏实现", MaPlanMember.ROLE_WORK)),
                List.of(new MaPlanGate("check", "design", 2, MaPlanGate.ON_EXHAUST_STOP)),
                MaPlanJoin.DEFAULT, null);
        PlanView view = new PlanView("ma-10-0-root-12", PlanState.EXECUTING, List.of(), plan,
                List.of(plan.members().get(0), plan.members().get(2), plan.members().get(1)),
                List.of("implement"));

        String payload = PlanJson.planPayload(view);
        assertTrue(payload.contains("\"replannedRoute\""), payload);
        assertTrue(payload.contains("\"addedKeys\":[\"implement\"]"), payload);
        PlanView parsed = PlanJson.parsePlan(payload).orElseThrow();
        assertEquals(List.of("design", "implement", "check"), parsed.replannedRoute().stream()
                .map(MaPlanMember::key).toList(), "路线顺序要原样回读");
        assertEquals("游戏实现", parsed.replannedRoute().get(1).title());
        assertEquals(List.of("implement"), parsed.addedKeys());

        PlanView plain = new PlanView("ma-10-0-root-13", PlanState.EXECUTING, List.of(), plan);
        String plainPayload = PlanJson.planPayload(plain);
        assertTrue(!plainPayload.contains("replannedRoute"), "未补人的计划不写路线字段");
        assertTrue(!plainPayload.contains("addedKeys"), "未补人的计划不写补人键");
    }

    /**
     * 按依赖派工标记随计划卡落库：新计划回读仍是 true，旧计划 / 旧事件缺省 false。
     * 前端据此区分「画多路」与「按当时的一条队回放」。
     */
    @Test
    void dependencyDispatchFlagRoundTripsOnlyForNewPlans() {
        MaRoundPlan newPlan = new MaRoundPlan("ma-8-0-root-13", 1,
                List.of(new MaPlanMember("draft", "文稿起草", MaPlanMember.ROLE_WORK,
                                "写文案", List.of(), true),
                        new MaPlanMember("design", "玩法设计", MaPlanMember.ROLE_WORK)),
                List.of(), MaPlanJoin.DEFAULT, null, true);
        PlanView parsedNew = PlanJson.parsePlan(PlanJson.planPayload(
                new PlanView("ma-8-0-root-13", PlanState.EXECUTING, List.of(), newPlan))).orElseThrow();
        assertTrue(parsedNew.maPlan().dependencyDispatch());
        assertTrue(parsedNew.maPlan().members().get(0).barrier(),
                "屏障标记要随计划落库，回放才能把屏障与普通成员分开");
        String newPayload = PlanJson.planPayload(
                new PlanView("ma-8-0-root-13", PlanState.EXECUTING, List.of(), newPlan));
        assertTrue(newPayload.contains("\"dependsOn\":[]"),
                "无依赖成员也要写出空列表，不能省略字段：" + newPayload);
        assertEquals(List.of(), parsedNew.maPlan().members().get(0).dependsOn(),
                "无依赖成员回读仍是空列表，不能被补成别的依赖");

        MaRoundPlan oldPlan = new MaRoundPlan("ma-8-0-root-12", 1,
                List.of(new MaPlanMember("draft", "文稿起草", MaPlanMember.ROLE_WORK)),
                List.of(), MaPlanJoin.DEFAULT, null);
        String oldPayload = PlanJson.planPayload(
                new PlanView("ma-8-0-root-12", PlanState.EXECUTING, List.of(), oldPlan));
        assertTrue(!oldPayload.contains("dependencyDispatch"), "旧计划不写新字段，回放形状不变");
        PlanView parsedOld = PlanJson.parsePlan(oldPayload).orElseThrow();
        assertTrue(!parsedOld.maPlan().dependencyDispatch());
    }

    /**
     * 用户中断的计划：落库回读仍是 CANCELLED，文案是「已结束」，
     * 不能被当成执行中或执行失败。
     */
    @Test
    void cancelledPlanRoundTripKeepsEndedState() {
        MaRoundPlan plan = new MaRoundPlan("ma-9-0-root-12", 1,
                List.of(new MaPlanMember("game_play", "游戏玩法设计", MaPlanMember.ROLE_WORK)),
                List.of(), MaPlanJoin.DEFAULT,
                new MaPlanCursor(1, "game_play", 1, MaPlanCursor.STATE_CANCELLED));
        PlanView view = new PlanView("ma-9-0-root-12", PlanState.CANCELLED, List.of(), plan);

        PlanView parsed = PlanJson.parsePlan(PlanJson.planPayload(view)).orElseThrow();
        assertEquals(PlanState.CANCELLED, parsed.state());
        assertNotNull(parsed.maPlan());
        assertEquals(MaPlanCursor.STATE_CANCELLED, parsed.maPlan().cursor().state());
        assertEquals("已结束", parsed.stateText());
        assertTrue(parsed.summary().contains("已结束"), parsed.summary());
        assertTrue(!parsed.summary().contains("执行中"), parsed.summary());
    }

    /**
     * 单步坐标落库后可回读；单 Agent 计划不写这些字段，旧事件形状不变。
     */
    @Test
    void stepPayloadCarriesDispatchIdentityOnlyWhenPresent() {
        String json = PlanJson.stepPayload(new StepView(2, "体验检查", StepState.RUNNING, "",
                "ma-7-0-root-12", "game_experience_check", 1,
                "ma-7-0-root-12#2@1"));
        assertTrue(json.contains("\"planId\":\"ma-7-0-root-12\""), json);
        assertTrue(json.contains("\"memberKey\":\"game_experience_check\""), json);
        assertTrue(json.contains("\"round\":1"), json);
        assertTrue(json.contains("\"dispatchId\":\"ma-7-0-root-12#2@1\""), json);

        String legacy = PlanJson.stepPayload(new StepView(1, "旧步", StepState.DONE, "完成"));
        assertTrue(!legacy.contains("planId"), legacy);
        assertTrue(!legacy.contains("dispatchId"), legacy);
    }

    @Test
    void blankOrGarbageReturnsEmpty() {
        assertTrue(PlanJson.parsePlan(null).isEmpty());
        assertTrue(PlanJson.parsePlan("not json").isEmpty());
    }
}
