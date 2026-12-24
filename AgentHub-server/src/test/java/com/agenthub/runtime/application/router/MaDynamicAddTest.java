package com.agenthub.runtime.application.router;

import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.agent.domain.model.AgentRoute;
import com.agenthub.agent.domain.model.AgentRuntimeConfig;
import com.agenthub.runtime.domain.model.MaGateResult;
import com.agenthub.runtime.domain.model.MaDynamicAddPending;
import com.agenthub.runtime.domain.model.MaMainNote;
import com.agenthub.runtime.domain.model.MaPauseMember;
import com.agenthub.runtime.domain.model.MaPauseSnapshot;
import com.agenthub.runtime.domain.model.MaPlanGate;
import com.agenthub.runtime.domain.model.MaPlanMember;
import com.agenthub.runtime.domain.model.MaRunSpec;
import com.agenthub.runtime.domain.model.PlanView;
import com.agenthub.runtime.domain.model.TrialTurn;
import com.agenthub.runtime.domain.service.TrialProgress;
import com.agenthub.runtime.infra.agentscope.ReActTrialExecutor;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 方案级「动态加人」的窄测。所属域：runtime（方案主补人）。
 *
 * <p>锁住：缺字段 / 未触发时不补人；模型给出整份计划，平台只校验、不重排、不接到末尾；
 * 已有成员相对顺序不变，非法计划打回重写；确认前不改名单；确认后跳过已交卷步骤。
 */
class MaDynamicAddTest {

    private final ReActTrialExecutor react = mock(ReActTrialExecutor.class);
    private final SchemePlanPromptFactory prompts = mock(SchemePlanPromptFactory.class);
    private final SchemePlanSkillProvider skills = mock(SchemePlanSkillProvider.class);
    private final AnswerAggregator answers = mock(AnswerAggregator.class);
    private final MaDynamicAdd add = new MaDynamicAdd(react, prompts, new SchemePlanValidator(), skills, answers);

    /**
     * 开关缺字段 / 未配置时按关处理：不补人，也不产生任何模型调用。
     */
    @Test
    void defaultsOffWhenFieldMissing() {
        AgentRuntimeConfig config = new AgentRuntimeConfig();
        assertFalse(config.maDynamicAddOn());
        assertTrue(AgentRuntimeConfig.toStorageJson(config, "ROUTER_THEN_SEQUENCE")
                .contains("\"maDynamicAdd\":false"));
        // 本轮计划跟踪器同样按关锁定，关闭态与现网一致
        SchemeRoundPlanTracker plain = SchemeRoundPlanTracker.startPlanned(1L, 0, "", "t1",
                List.of(new MaPlanMember("impl", "游戏实现", MaPlanMember.ROLE_WORK, "实现游戏",
                        List.of(), false)), List.of(), null);
        assertFalse(plain.maDynamicAddOn());
        assertFalse(plain.dynamicAdd(false).maDynamicAddOn());
        assertTrue(plain.dynamicAdd(true).maDynamicAddOn());
    }

    /**
     * 停等没有「缺人走不下去」触发标记时（成员提问 / 缺结论）一律不补人。
     */
    @Test
    void skipsWithoutExhaustedTrigger() {
        MaPauseSnapshot pause = pause("", "", List.of(member("impl", "实现", "已交卷")));

        assertTrue(add.attempt(pause, tracker(), spec(), runtime(), null, candidates(), roster(),
                "做个井字棋", "上下文", 7L, 9L, deadline(), null, 5).isEmpty());
        verify(react, never()).plan(any(), anyString(), anyString(), any(), any());
    }

    /**
     * 触发成立但没有「尚未上场」的候选时不补人：不能拉方案外的人，也不能补检查 / 询问角色。
     */
    @Test
    void skipsWhenNoUnfieldedCandidate() {
        MaPauseSnapshot pause = pause(MaDynamicAddTexts.TRIGGER_GATE_EXHAUSTED, "缺少兼容性验证",
                List.of(member("impl", "实现", "已交卷")));

        assertTrue(add.attempt(pause, tracker(), spec(), runtime(), null, candidates(), roster(),
                "做个井字棋", "上下文", 7L, 9L, deadline(), null, 5).isEmpty());
        verify(react, never()).plan(any(), anyString(), anyString(), any(), any());
    }

    /**
     * 触发成立且模型给出整份新计划：新人插在模型选定的位置，planId 不变、版本 +1。
     *
     * <p>平台不把新人接到原顺序末尾。检查交回谁，跟着模型写的 dependsOn 走。
     */
    @Test
    void addsOneMemberKeepingPlanIdentity() {
        stubModel();
        when(react.plan(any(), any(), anyString(), any(), any())).thenReturn(planInsertingQa2());
        MaPauseSnapshot pause = pause(MaDynamicAddTexts.TRIGGER_GATE_EXHAUSTED, "缺少兼容性验证",
                List.of(member("impl", "实现", "已交卷")));

        MaDynamicAdd.Revision revision = add.attempt(pause, tracker(), spec(), runtime(), null,
                candidatesWithSpare(), roster(), "做个井字棋", "上下文", 7L, 9L, deadline(), null, 5)
                .orElseThrow();

        ArgumentCaptor<String> payloads = ArgumentCaptor.forClass(String.class);
        verify(react, times(1)).plan(any(), any(), payloads.capture(), any(), any());
        // 第一次动态加人判定只用原来的完整输入，不带上一次输出
        assertFalse(payloads.getValue().contains("上一次的计划"), payloads.getValue());
        assertFalse(payloads.getValue().contains("上一次计划不合法"), payloads.getValue());
        assertEquals(List.of("qa2"), revision.addedKeys());
        assertEquals(List.of("impl", "qa2", "check"), revision.members().stream()
                .map(MaPlanMember::key).toList());
        assertEquals(List.of("impl", "qa2", "check"), revision.replannedRoute().stream()
                .map(MaPlanMember::key).toList());
        assertEquals("qa2", revision.gates().get(0).reworkToKey());
        assertEquals(1, revision.gates().get(0).maxRounds());
        // 同一 planId 版本 +1：计划卡原位升版，不另开时间线
        SchemeRoundPlanTracker tracker = tracker();
        String planId = tracker.planId();
        int version = tracker.revise(revision.members(), revision.gates());
        assertEquals(planId, tracker.planId());
        assertEquals(2, version);
        assertEquals(3, tracker.plan().size());
        assertTrue(revision.noteLine().contains("第 2 版"), revision.noteLine());
    }

    /**
     * 模型原样交回当前计划、没有新人：按不补收口，不重试，也不改名单。
     */
    @Test
    void skipsWhenModelKeepsCurrentPlan() {
        stubModel();
        when(react.plan(any(), any(), anyString(), any(), any())).thenReturn(currentPlan());
        MaPauseSnapshot pause = pause(MaDynamicAddTexts.TRIGGER_GATE_EXHAUSTED, "缺少兼容性验证",
                List.of(member("impl", "实现", "已交卷")));

        assertTrue(add.attempt(pause, tracker(), spec(), runtime(), null, candidatesWithSpare(), roster(),
                "做个井字棋", "上下文", 7L, 9L, deadline(), null, 5).isEmpty());
        verify(react, times(1)).plan(any(), any(), anyString(), any(), any());
    }

    /**
     * 确认后续跑：已交卷的步骤跳过，下一步从模型插进来的那位开始，检查仍排在后面。
     */
    @Test
    void pendingAfterAddStartsAtInsertedMember() {
        List<MaPlanMember> plan = List.of(
                new MaPlanMember("impl", "游戏实现", MaPlanMember.ROLE_WORK, "实现游戏", List.of(), false),
                new MaPlanMember("qa2", "兼容性验证", MaPlanMember.ROLE_WORK, "补做兼容性验证",
                        List.of("impl"), false),
                new MaPlanMember("check", "质量守门人", MaPlanMember.ROLE_GATE, "验收交付",
                        List.of("qa2"), true));

        List<MaPlanMember> pending = RouterThenSequenceTopology.pendingAfterAdd(plan, Set.of("impl"));

        assertEquals(List.of("qa2", "check"), pending.stream().map(MaPlanMember::key).toList());
        assertEquals(List.of("qa2"), RouterThenSequenceTopology.pendingAfterAdd(plan, Set.of("IMPL", "check"))
                .stream().map(MaPlanMember::key).toList());
    }

    /**
     * 方案外的 key 被平台打回给方案主重写：不静默改名单，重写到硬顶仍未合法就不补人。
     */
    @Test
    void rejectsCandidateOutsideScheme() {
        stubModel();
        when(react.plan(any(), any(), anyString(), any(), any()))
                .thenReturn("{\"members\":["
                        + "{\"key\":\"impl\",\"task\":\"实现游戏\",\"dependsOn\":[]},"
                        + "{\"key\":\"ghost\",\"task\":\"方案外的人\",\"dependsOn\":[\"impl\"]},"
                        + "{\"key\":\"check\",\"task\":\"验收交付\",\"dependsOn\":[\"impl\"]}"
                        + "]}");
        MaPauseSnapshot pause = pause(MaDynamicAddTexts.TRIGGER_GATE_EXHAUSTED, "缺少兼容性验证",
                List.of(member("impl", "实现", "已交卷")));

        assertTrue(add.attempt(pause, tracker(), spec(), runtime(), null, candidatesWithSpare(), roster(),
                "做个井字棋", "上下文", 7L, 9L, deadline(), null, 5).isEmpty());
        ArgumentCaptor<String> payloads = ArgumentCaptor.forClass(String.class);
        verify(react, times(MaDynamicAddTexts.MAX_REVISIONS + 1))
                .plan(any(), any(), payloads.capture(), any(), any());
        String firstInvalid = payloads.getAllValues().get(0);
        assertFalse(firstInvalid.contains("上一次的计划"), firstInvalid);
        String rewrite = payloads.getAllValues().get(1);
        assertTrue(rewrite.contains("上一次计划不合法"), rewrite);
        assertTrue(rewrite.contains("上一次的计划"), rewrite);
        assertTrue(rewrite.contains("\"ghost\""), rewrite);
        assertTrue(rewrite.contains("不在本轮启用候选内"), rewrite);
        assertTrue(rewrite.contains("在上一次计划的基础上修正"), rewrite);
    }

    /**
     * 动态加人判定失败后的重写带上一次输出；第二次合法即收下，平台不改名单。
     */
    @Test
    void rewriteCarriesPreviousDynamicAddOutput() {
        stubModel();
        String firstInvalid = "{\"members\":["
                + "{\"key\":\"impl\",\"task\":\"实现游戏\",\"dependsOn\":[]},"
                + "{\"key\":\"ghost\",\"task\":\"方案外的人\",\"dependsOn\":[\"impl\"]},"
                + "{\"key\":\"check\",\"task\":\"验收交付\",\"dependsOn\":[\"impl\"]}"
                + "]}";
        when(react.plan(any(), any(), anyString(), any(), any()))
                .thenReturn(firstInvalid)
                .thenReturn(planInsertingQa2());
        MaPauseSnapshot pause = pause(MaDynamicAddTexts.TRIGGER_GATE_EXHAUSTED, "缺少兼容性验证",
                List.of(member("impl", "实现", "已交卷")));

        MaDynamicAdd.Revision revision = add.attempt(pause, tracker(), spec(), runtime(), null,
                candidatesWithSpare(), roster(), "做个井字棋", "上下文", 7L, 9L, deadline(), null, 5)
                .orElseThrow();

        assertEquals(List.of("qa2"), revision.addedKeys());
        ArgumentCaptor<String> payloads = ArgumentCaptor.forClass(String.class);
        verify(react, times(2)).plan(any(), any(), payloads.capture(), any(), any());
        String rewrite = payloads.getAllValues().get(1);
        assertTrue(rewrite.contains(firstInvalid), rewrite);
        assertTrue(rewrite.contains("不在本轮启用候选内"), rewrite);
    }

    /**
     * 动态加人上一次没有输出时，重写仍能进行，只带错误原因。
     */
    @Test
    void rewriteWithoutPreviousOutputStillRetries() {
        stubModel();
        when(react.plan(any(), any(), anyString(), any(), any()))
                .thenReturn("")
                .thenReturn(planInsertingQa2());
        MaPauseSnapshot pause = pause(MaDynamicAddTexts.TRIGGER_GATE_EXHAUSTED, "缺少兼容性验证",
                List.of(member("impl", "实现", "已交卷")));

        MaDynamicAdd.Revision revision = add.attempt(pause, tracker(), spec(), runtime(), null,
                candidatesWithSpare(), roster(), "做个井字棋", "上下文", 7L, 9L, deadline(), null, 5)
                .orElseThrow();

        assertEquals(List.of("qa2"), revision.addedKeys());
        ArgumentCaptor<String> payloads = ArgumentCaptor.forClass(String.class);
        verify(react, times(2)).plan(any(), any(), payloads.capture(), any(), any());
        String rewrite = payloads.getAllValues().get(1);
        assertTrue(rewrite.contains("上一次计划不合法"), rewrite);
        assertTrue(rewrite.contains("请整份重写"), rewrite);
        assertFalse(rewrite.contains("上一次的计划"), rewrite);
    }

    /**
     * 一次想补多人属于「范围明显变大」：本刀直接不补（硬顶 1 位），不改名单。
     */
    @Test
    void rejectsMoreThanOneAddition() {
        stubModel();
        when(react.plan(any(), any(), anyString(), any(), any()))
                .thenReturn("{\"members\":["
                        + "{\"key\":\"impl\",\"task\":\"实现游戏\",\"dependsOn\":[]},"
                        + "{\"key\":\"qa2\",\"task\":\"补兼容\",\"dependsOn\":[\"impl\"]},"
                        + "{\"key\":\"perf\",\"task\":\"补性能\",\"dependsOn\":[\"impl\"]},"
                        + "{\"key\":\"check\",\"task\":\"验收交付\",\"dependsOn\":[\"qa2\"]}"
                        + "]}");
        MaPauseSnapshot pause = pause(MaDynamicAddTexts.TRIGGER_GATE_EXHAUSTED, "缺少兼容性验证",
                List.of(member("impl", "实现", "已交卷")));

        assertTrue(add.attempt(pause, tracker(), spec(), runtime(), null, candidatesWithSpare(), roster(),
                "做个井字棋", "上下文", 7L, 9L, deadline(), null, 5).isEmpty());
    }

    /**
     * 依赖指向更晚出现的成员：校验不通过，打回重写，平台不改顺序。
     */
    @Test
    void rejectsDependencyOnLaterMember() {
        stubModel();
        when(react.plan(any(), any(), anyString(), any(), any()))
                .thenReturn("{\"members\":["
                        + "{\"key\":\"impl\",\"task\":\"实现游戏\",\"dependsOn\":[]},"
                        + "{\"key\":\"qa2\",\"task\":\"补兼容\",\"dependsOn\":[\"check\"]},"
                        + "{\"key\":\"check\",\"task\":\"验收交付\",\"dependsOn\":[\"impl\"]}"
                        + "]}");
        MaPauseSnapshot pause = pause(MaDynamicAddTexts.TRIGGER_GATE_EXHAUSTED, "缺少兼容性验证",
                List.of(member("impl", "实现", "已交卷")));

        assertTrue(add.attempt(pause, tracker(), spec(), runtime(), null, candidatesWithSpare(), roster(),
                "做个井字棋", "上下文", 7L, 9L, deadline(), null, 5).isEmpty());
        ArgumentCaptor<String> payloads = ArgumentCaptor.forClass(String.class);
        verify(react, times(MaDynamicAddTexts.MAX_REVISIONS + 1))
                .plan(any(), any(), payloads.capture(), any(), any());
        assertTrue(payloads.getAllValues().get(1).contains("必须指向计划中更早出现的成员"),
                payloads.getAllValues().get(1));
    }

    /**
     * 对调已有成员：校验不通过，打回重写，平台不把顺序改回去。
     */
    @Test
    void rejectsShuffledOriginalOrder() {
        stubModel();
        when(react.plan(any(), any(), anyString(), any(), any()))
                .thenReturn("{\"members\":["
                        + "{\"key\":\"qa2\",\"task\":\"补兼容\",\"dependsOn\":[]},"
                        + "{\"key\":\"check\",\"task\":\"验收交付\",\"dependsOn\":[\"qa2\"]},"
                        + "{\"key\":\"impl\",\"task\":\"实现游戏\",\"dependsOn\":[]}"
                        + "]}");
        MaPauseSnapshot pause = pause(MaDynamicAddTexts.TRIGGER_GATE_EXHAUSTED, "缺少兼容性验证",
                List.of(member("impl", "实现", "已交卷")));

        assertTrue(add.attempt(pause, tracker(), spec(), runtime(), null, candidatesWithSpare(), roster(),
                "做个井字棋", "上下文", 7L, 9L, deadline(), null, 5).isEmpty());
        ArgumentCaptor<String> payloads = ArgumentCaptor.forClass(String.class);
        verify(react, times(MaDynamicAddTexts.MAX_REVISIONS + 1))
                .plan(any(), any(), payloads.capture(), any(), any());
        assertTrue(payloads.getAllValues().get(1).contains("已有成员必须按原来的相对顺序保留"),
                payloads.getAllValues().get(1));
    }

    /**
     * 整轮补人次数到硬顶后不再补：按现有停等路径收口，不无限加人。
     */
    @Test
    void skipsAfterPlanAdditionCap() {
        SchemeRoundPlanTracker tracker = tracker();
        List<MaPlanMember> once = new java.util.ArrayList<>(tracker.plan().members());
        once.add(new MaPlanMember("qa2", "兼容性验证", MaPlanMember.ROLE_WORK, "补兼容", List.of("impl"), false));
        tracker.revise(once, tracker.plan().gates());
        List<MaPlanMember> twice = new java.util.ArrayList<>(once);
        twice.add(new MaPlanMember("perf", "性能验证", MaPlanMember.ROLE_WORK, "补性能", List.of("impl"), false));
        tracker.revise(twice, tracker.plan().gates());
        assertEquals(3, tracker.version());
        MaPauseSnapshot pause = pause(MaDynamicAddTexts.TRIGGER_GATE_EXHAUSTED, "缺少兼容性验证",
                List.of(member("impl", "实现", "已交卷")));

        assertTrue(add.attempt(pause, tracker, spec(), runtime(), null, candidatesWithSpare(), roster(),
                "做个井字棋", "上下文", 7L, 9L, deadline(), null, 5).isEmpty());
        verify(react, never()).plan(any(), anyString(), anyString(), any(), any());
    }

    /**
     * 闸门「回修轮次到顶」必须与执行侧打触发标记用同一份说明，避免漏打标记。
     */
    @Test
    void gateExhaustedNoteMatchesTrigger() {
        GateReworkPolicy policy = GateReworkPolicy.ofLocked(
                List.of(new MaPlanGate("check", "impl", 1, MaPlanGate.ON_EXHAUST_STOP)), roster());

        GateReworkPolicy.Decision decision = policy.decide("check",
                new MaGateResult(MaGateResult.FAIL, List.of("缺少兼容性验证"), "兼容性没过"), 1, 0);

        assertEquals(GateReworkPolicy.Action.PAUSE, decision.action());
        assertEquals(MaDynamicAddTexts.TRIGGER_GATE_EXHAUSTED_NOTE, decision.note());
    }

    /**
     * 缺结构化结论 / 需用户确认这类停等不是「缺人走不下去」：不满足触发标记，
     * 因此执行侧不会改名单（出字中途、补一句结论就能继续的都不补人）。
     */
    @Test
    void missingVerdictPauseIsNotADynamicAddTrigger() {
        GateReworkPolicy policy = GateReworkPolicy.ofLocked(
                List.of(new MaPlanGate("check", "impl", 1, MaPlanGate.ON_EXHAUST_STOP)), roster());

        GateReworkPolicy.Decision decision = policy.decide("check", null, 0, 0);

        assertEquals(GateReworkPolicy.Action.PAUSE, decision.action());
        assertFalse(MaDynamicAddTexts.TRIGGER_GATE_EXHAUSTED_NOTE.equals(decision.note()));
    }

    /**
     * 投影口径：v1 计划卡只含开跑名单；升版另发同 planId 的新卡，历史那版不被改写。
     */
    @Test
    void revisionEmitsNewPlanVersionWithoutRewritingHistory() {
        TrialProgress progress = mock(TrialProgress.class);
        SchemeRoundPlanTracker tracker = SchemeRoundPlanTracker.startPlanned(1L, 0, "", "t1",
                List.of(new MaPlanMember("impl", "游戏实现", MaPlanMember.ROLE_WORK, "实现游戏",
                                List.of(), false),
                        new MaPlanMember("check", "质量守门人", MaPlanMember.ROLE_GATE, "验收交付",
                                List.of("impl"), true)),
                List.of(new MaPlanGate("check", "impl", 1, MaPlanGate.ON_EXHAUST_STOP)), progress)
                .dynamicAdd(true);
        tracker.start();
        List<MaPlanMember> next = new java.util.ArrayList<>(tracker.plan().members());
        next.add(new MaPlanMember("qa2", "兼容性验证", MaPlanMember.ROLE_WORK, "补兼容", List.of("impl"), false));
        tracker.revise(next, tracker.plan().gates());

        ArgumentCaptor<PlanView> views = ArgumentCaptor.forClass(PlanView.class);
        verify(progress, times(2)).plan(views.capture());
        PlanView first = views.getAllValues().get(0);
        PlanView second = views.getAllValues().get(1);
        // 开跑那版仍是两人，回放不会把新人算进「一开跑就有」
        assertEquals(2, first.steps().size());
        assertEquals(3, second.steps().size());
        assertEquals(first.planId(), second.planId());
        assertEquals(2, second.maPlan().version());
        assertEquals(List.of("impl", "check", "qa2"), second.maPlan().members().stream()
                .map(MaPlanMember::key).toList());
    }

    /**
     * 补人后续跑：闸门没等到新交付者交卷前不能先复检；新交付者交卷后即可复检。
     */
    @Test
    void gateWaitsForAddedDeliverer() {
        Map<String, Set<String>> blockedUntil = new LinkedHashMap<>();
        blockedUntil.put("check", new LinkedHashSet<>(List.of("qa2")));
        MaPlanContinuation continuation = new MaPlanContinuation(
                new LinkedHashSet<>(List.of("impl")), List.of(), blockedUntil);

        assertTrue(continuation.blocked("check", new LinkedHashSet<>(List.of("impl"))));
        assertFalse(continuation.blocked("check",
                new LinkedHashSet<>(List.of("impl", "qa2"))));
        assertFalse(continuation.blocked("qa2", new LinkedHashSet<>(List.of("impl"))));
    }

    /**
     * 主纠错短交接的身份在直播与回放必须同一份（方案主，不是被补的成员）。
     */
    @Test
    void noteIsSignedBySchemeMain() {
        MaMainNote note = new MaMainNote("ma-1-0-root-t1-add-2", "游戏研发",
                "现有名单补不上缺口，补上「兼容性验证」，计划升到第 2 版；已上场的成员不重跑。", null);
        assertEquals("ma-1-0-root-t1-add-2", MaMainCorrection.noteParticipant(note).id());
        assertEquals("游戏研发", MaMainCorrection.noteParticipant(note).name());
        assertNull(note.reasoning());
    }

    /**
     * 停等恢复后的续跑到了补人落定点：先出确认卡停等，**不**直接补人。
     *
     * <p>锁住确认前纪律：到顶卡撤回、名单不改、版本不升、新人没写进计划；
     * 提议随快照挂起（刷新 / 回放读同一份），确认卡只问补不补。
     */
    @Test
    void resumeProposesBeforeAddingMember() {
        SchemeRoundPlanTracker tracker = tracker();
        TrialProgress progress = mock(TrialProgress.class);
        MaPauseSnapshot state = pause(MaDynamicAddTexts.TRIGGER_GATE_EXHAUSTED, "缺少兼容性验证",
                List.of(member("impl", "实现", "已交卷")));
        MaPauseSignal pause = assertThrows(MaPauseSignal.class,
                () -> topology(stubResumeAdd(tracker)).attemptDynamicAddOnResume(signal(state),
                        tracker, candidatesWithSpare(), spec(), runtime(), null, roster(),
                        "做个井字棋", "上下文", 7L, 9L, deadline(), progress, null));
        // 补人没有真正发生：到顶卡撤回，换成「要不要补人」的确认卡
        verify(progress).choiceRetract();
        assertEquals(1, tracker.version());
        assertEquals(2, tracker.plan().size());
        MaPauseSnapshot paused = pause.state();
        MaDynamicAddPending pending = paused.getMaDynamicAddPending();
        assertTrue(pending != null && pending.usable());
        assertEquals(List.of("qa2"), pending.addedKeys());
        assertEquals(MaDynamicAddTexts.TRIGGER_GATE_EXHAUSTED, pending.trigger());
        // 原到顶询问原样挂起：用户选「不补」时交回，不偷偷补人
        assertNull(pending.originalChoice());
        assertEquals(MaDynamicAddTexts.OPTION_CONFIRM_ADD,
                paused.getChoice().find(MaDynamicAddTexts.OPTION_CONFIRM_ADD).orElseThrow().id());
        assertEquals(MaDynamicAddTexts.OPTION_REJECT_ADD,
                paused.getChoice().find(MaDynamicAddTexts.OPTION_REJECT_ADD).orElseThrow().id());
        // 加人环节先出「准备补谁 + 这一版名单」，且没写成已经补上
        ArgumentCaptor<String> lines = ArgumentCaptor.forClass(String.class);
        verify(progress).route(lines.capture());
        String text = lines.getValue();
        assertTrue(text.contains("准备补上「兼容性验证」"), text);
        assertTrue(text.contains("这一版准备采用的名单"), text);
        assertTrue(text.contains("（准备补上）"), text);
        assertFalse(text.contains("已补上"), text);
    }

    /**
     * 用户在确认卡上点了「补上并继续」：这时才改名单，同一 planId 版本 +1。
     */
    @Test
    void confirmedAddAppliesRevisionOnce() {
        SchemeRoundPlanTracker tracker = tracker();
        MaPauseSnapshot paused = pauseAfterProposal(tracker);
        RouterThenSequenceTopology topology = topology(stubResumeAdd(tracker));

        RouterThenSequenceTopology.ConfirmedAdd add = topology.applyConfirmedAdd(paused, tracker,
                candidatesWithSpare(), "做个井字棋").orElseThrow();

        assertEquals(2, add.version());
        assertEquals(2, tracker.version());
        assertEquals(List.of("impl", "qa2", "check"), tracker.plan().members().stream()
                .map(MaPlanMember::key).toList());
        assertEquals("qa2", tracker.plan().gates().get(0).reworkToKey());
        assertTrue(add.gateTrigger());
        assertEquals(List.of("qa2"), add.addedKeys());
        assertEquals(1, add.addedIntents().size());
        // 提议只应用一次：清掉挂起项后不会重复升版
        assertNull(paused.getMaDynamicAddPending());
        assertTrue(topology.applyConfirmedAdd(paused, tracker, candidatesWithSpare(), "做个井字棋").isEmpty());
        assertEquals(2, tracker.version());
    }

    /**
     * 确认卡只认「补上并继续」：点「不补」或含糊自填都不补人，回到原来的到顶路径。
     */
    @Test
    void onlyConfirmOptionCountsAsAdd() {
        MaPauseSnapshot paused = new MaPauseSnapshot();
        paused.setMaDynamicAddPending(new MaDynamicAddPending(
                MaDynamicAddTexts.TRIGGER_GATE_EXHAUSTED, 2,
                List.of(new MaPlanMember("impl", "游戏实现", MaPlanMember.ROLE_WORK),
                        new MaPlanMember("qa2", "兼容性验证", MaPlanMember.ROLE_WORK)),
                List.of(), List.of("qa2"), null));
        paused.setChoice(MaDynamicAddTexts.confirmChoice(List.of("兼容性验证")));

        assertTrue(RouterThenSequenceTopology.dynamicAddConfirmed(paused, "补上「兼容性验证」并继续"));
        assertFalse(RouterThenSequenceTopology.dynamicAddConfirmed(paused, "不补"));
        assertFalse(RouterThenSequenceTopology.dynamicAddConfirmed(paused, "先不补"));
        // 没有挂起提议时永远按不补处理：普通停等不会被当成补人确认
        assertFalse(RouterThenSequenceTopology.dynamicAddConfirmed(new MaPauseSnapshot(), "补上"));
    }

    /**
     * 开关关：续跑到顶仍按现网停等，不补人、不抛确认卡。
     */
    @Test
    void resumeSkipsWhenDynamicAddOff() {
        SchemeRoundPlanTracker tracker = tracker().dynamicAdd(false);
        TrialProgress progress = mock(TrialProgress.class);
        topology(stubResumeAdd(tracker)).attemptDynamicAddOnResume(signal(pause(
                        MaDynamicAddTexts.TRIGGER_GATE_EXHAUSTED, "缺少兼容性验证",
                        List.of(member("impl", "实现", "已交卷")))),
                tracker, candidatesWithSpare(), spec(), runtime(), null, roster(),
                "做个井字棋", "上下文", 7L, 9L, deadline(), progress, null);
        assertEquals(1, tracker.version());
        verify(progress, never()).choiceRetract();
    }

    /**
     * 缺结论 / 普通询问没有「缺人走不下去」触发：续跑同样不补人。
     */
    @Test
    void resumeSkipsWithoutExhaustedTrigger() {
        SchemeRoundPlanTracker tracker = tracker();
        topology(stubResumeAdd(tracker)).attemptDynamicAddOnResume(signal(pause("", "",
                        List.of(member("impl", "实现", "已交卷")))),
                tracker, candidatesWithSpare(), spec(), runtime(), null, roster(),
                "做个井字棋", "上下文", 7L, 9L, deadline(), null, null);
        assertEquals(1, tracker.version());
    }

    /**
     * 补人条件不成立（平台判定返回空）：续跑保持现网停等，到顶询问仍可出现。
     */
    @Test
    void resumeKeepsExistingPauseWhenNoRevision() {
        SchemeRoundPlanTracker tracker = tracker();
        TrialProgress progress = mock(TrialProgress.class);
        RouterThenSequenceTopology topology = topology(mock(MaDynamicAdd.class));
        topology.attemptDynamicAddOnResume(signal(pause(
                        MaDynamicAddTexts.TRIGGER_GATE_EXHAUSTED, "缺少兼容性验证",
                        List.of(member("impl", "实现", "已交卷")))),
                tracker, candidatesWithSpare(), spec(), runtime(), null, roster(),
                "做个井字棋", "上下文", 7L, 9L, deadline(), progress, null);
        assertEquals(1, tracker.version());
        verify(progress, never()).choiceRetract();
    }

    /**
     * 走一遍「提议 → 停等」，拿到挂着待确认提议的快照。
     *
     * @param tracker 本轮计划
     * @return 停等快照（含 pending 提议与确认卡）
     */
    private MaPauseSnapshot pauseAfterProposal(SchemeRoundPlanTracker tracker) {
        MaPauseSignal pause = assertThrows(MaPauseSignal.class,
                () -> topology(stubResumeAdd(tracker)).attemptDynamicAddOnResume(signal(pause(
                                MaDynamicAddTexts.TRIGGER_GATE_EXHAUSTED, "缺少兼容性验证",
                                List.of(member("impl", "实现", "已交卷")))),
                        tracker, candidatesWithSpare(), spec(), runtime(), null, roster(),
                        "做个井字棋", "上下文", 7L, 9L, deadline(), null, null));
        return pause.state();
    }

    /**
     * @param state 停等快照
     * @return 停等信号
     */
    private static MaPauseSignal signal(MaPauseSnapshot state) {
        return new MaPauseSignal(state);
    }

    /**
     * 组一个只用于续跑补人判定的拓扑：补人顾问用替身，其余构造参数不参与本用例。
     *
     * @param dynamicAdd 补人顾问替身
     * @return 拓扑
     */
    private static RouterThenSequenceTopology topology(MaDynamicAdd dynamicAdd) {
        SchemePlanCoordinator coordinator = mock(SchemePlanCoordinator.class);
        when(coordinator.dynamicAddAdvisor(any())).thenReturn(dynamicAdd);
        return new RouterThenSequenceTopology(mock(RouterCandidateLoader.class),
                mock(ChildRunner.class), mock(AnswerAggregator.class),
                mock(RouterOutcomeAssembler.class), progress -> progress, () -> true,
                mock(RouterThenSequenceTopology.OrderedChooser.class), coordinator);
    }

    /**
     * 让补人顾问返回一次合法的追加结果，验证续跑包装器把结果翻成版本 +1。
     *
     * @param tracker 本轮计划
     * @return 补人顾问替身
     */
    private static MaDynamicAdd stubResumeAdd(SchemeRoundPlanTracker tracker) {
        MaDynamicAdd dynamicAdd = mock(MaDynamicAdd.class);
        MaPlanMember added = new MaPlanMember("qa2", "兼容性验证", MaPlanMember.ROLE_WORK,
                "补做兼容性验证", List.of("impl"), false);
        List<MaPlanMember> current = tracker.plan().members();
        List<MaPlanMember> members = new java.util.ArrayList<>();
        members.add(current.get(0));
        members.add(added);
        if (current.size() > 1) {
            members.addAll(current.subList(1, current.size()));
        }
        List<MaPlanMember> plan = List.copyOf(members);
        List<MaPlanGate> gates = List.of(new MaPlanGate("check", "qa2", 1, MaPlanGate.ON_EXHAUST_STOP));
        RoutedIntent intent = intent(candidate("qa2", 30, "兼容性验证", "补做兼容性验证", null));
        when(dynamicAdd.attempt(any(), any(), any(), any(), any(), anyList(), anyList(),
                anyString(), anyString(), org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.nullable(TrialProgress.class), anyInt()))
                .thenReturn(Optional.of(new MaDynamicAdd.Revision(plan, gates, List.of(intent), List.of("qa2"),
                        List.of("兼容性验证"), MaDynamicAddTexts.noteLine(List.of("兼容性验证"), 2), null, plan)));
        return dynamicAdd;
    }

    /**
     * @return 模型把新人插在实现和检查之间的整份计划
     */
    private static String planInsertingQa2() {
        return "{\"members\":["
                + "{\"key\":\"impl\",\"task\":\"实现游戏\",\"dependsOn\":[]},"
                + "{\"key\":\"qa2\",\"task\":\"补做兼容性验证\",\"dependsOn\":[\"impl\"]},"
                + "{\"key\":\"check\",\"task\":\"验收交付\",\"dependsOn\":[\"qa2\"]}"
                + "]}";
    }

    /**
     * @return 与当前计划相同、没有新人的整份计划
     */
    private static String currentPlan() {
        return "{\"members\":["
                + "{\"key\":\"impl\",\"task\":\"实现游戏\",\"dependsOn\":[]},"
                + "{\"key\":\"check\",\"task\":\"验收交付\",\"dependsOn\":[\"impl\"]}"
                + "]}";
    }

    /**
     * 桩：模型解析、提示装配与出站前缀都走窄测替身，不碰真实平台模板。
     */
    private void stubModel() {
        when(answers.resolveRouterModel(any(), any())).thenReturn(Optional.of(44L));
        when(prompts.systemPrompt(any(), any(), anyList(), anyString(), anyInt())).thenReturn("首次计划系统提示");
        when(skills.requireText()).thenReturn("协调规划正文");
    }

    /**
     * @return 本轮业务方案执行来源
     */
    private static MaRunSpec spec() {
        return new MaRunSpec(1L, "ma_game", "游戏研发", "做小游戏", "ROUTER_THEN_SEQUENCE",
                runtime(), List.of(), null, 44L, false);
    }

    /**
     * @return 运行配置：本轮计划 + 动态加人都打开
     */
    private static AgentRuntimeConfig runtime() {
        AgentRuntimeConfig config = AgentRuntimeConfig.defaultsFor("ROUTER_THEN_SEQUENCE");
        config.setMaRoundPlanEnabled(true);
        config.setMaDynamicAdd(true);
        return config;
    }

    /**
     * @return 本轮计划跟踪器：实现 + 检查，动态加人打开
     */
    private static SchemeRoundPlanTracker tracker() {
        SchemeRoundPlanTracker tracker = SchemeRoundPlanTracker.startPlanned(1L, 0, "", "t1",
                List.of(new MaPlanMember("impl", "游戏实现", MaPlanMember.ROLE_WORK, "实现游戏",
                                List.of(), false),
                        new MaPlanMember("check", "质量守门人", MaPlanMember.ROLE_GATE, "验收交付",
                                List.of("impl"), true)),
                List.of(new MaPlanGate("check", "impl", 1, MaPlanGate.ON_EXHAUST_STOP)), null);
        return tracker.dynamicAdd(true);
    }

    /**
     * @return 当前名单的执行意图
     */
    private static List<RoutedIntent> roster() {
        return List.of(intent(candidate("impl", 10, "游戏实现", "写完整程序", null)),
                intent(candidate("check", 20, "质量守门人", "验收交付", Boolean.TRUE)));
    }

    /**
     * @return 本轮已启用候选：实现 + 闸门（没有可补的人）
     */
    private static List<Candidate> candidates() {
        return List.of(candidate("impl", 10, "游戏实现", "写完整程序", null),
                candidate("check", 20, "质量守门人", "验收交付", Boolean.TRUE));
    }

    /**
     * @return 本轮已启用候选 + 一位尚未上场的执行候选
     */
    private static List<Candidate> candidatesWithSpare() {
        return List.of(candidate("impl", 10, "游戏实现", "写完整程序", null),
                candidate("check", 20, "质量守门人", "验收交付", Boolean.TRUE),
                candidate("qa2", 30, "兼容性验证", "补做兼容性验证", null),
                candidate("perf", 40, "性能验证", "补做性能验证", null));
    }

    /**
     * @param trigger 触发类型
     * @param reason  触发原因
     * @param done    已交卷成员
     * @return 停等快照
     */
    private static MaPauseSnapshot pause(String trigger, String reason, List<MaPauseMember> done) {
        MaPauseSnapshot pause = new MaPauseSnapshot();
        pause.setSessionId(9L);
        pause.setSchemeName("游戏研发");
        pause.setMaPlanId("ma-1-0-root-t1");
        pause.setMaPlanVersion(1);
        pause.setDone(done);
        pause.setPausedMember(member("check", "质量守门人", null));
        pause.setMaDynamicAddTrigger(trigger);
        pause.setMaDynamicAddReason(reason);
        return pause;
    }

    /**
     * @param key   路由键
     * @param label 展示名
     * @param text  终稿正文；null 表示没有终稿
     * @return 停等快照成员
     */
    private static MaPauseMember member(String key, String label, String text) {
        MaPauseMember member = new MaPauseMember();
        member.setRouteKey(key);
        member.setParticipantId("p-0-" + key);
        member.setParticipantName(label);
        if (text != null) {
            TrialTurn turn = new TrialTurn();
            turn.setAssistantText(text);
            member.setTurn(turn);
        }
        return member;
    }

    /**
     * @param candidate 候选
     * @return 执行意图
     */
    private static RoutedIntent intent(Candidate candidate) {
        return new RoutedIntent(candidate, "任务", "方案主本轮计划", "本轮计划 " + candidate.route().getRouteKey());
    }

    /**
     * 造候选。
     *
     * @param routeKey    路由键
     * @param sortOrder   排序
     * @param name        展示名
     * @param description 职责简介
     * @param gate        显式闸门标记
     * @return 候选
     */
    private static Candidate candidate(String routeKey, int sortOrder, String name, String description,
                                       Boolean gate) {
        AgentRoute route = new AgentRoute();
        route.setId((long) sortOrder);
        route.setRouteKey(routeKey);
        route.setSortOrder(sortOrder);
        AgentDef agent = new AgentDef();
        agent.setId((long) sortOrder + 100);
        agent.setName(name);
        agent.setDescription(description);
        return new Candidate(route, agent, null, null, gate);
    }

    /**
     * @return 远未结束的墙钟
     */
    private static long deadline() {
        return System.nanoTime() + 60_000L * 1_000_000L;
    }
}
