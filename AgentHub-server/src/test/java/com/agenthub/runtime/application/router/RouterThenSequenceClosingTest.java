package com.agenthub.runtime.application.router;

import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.agent.domain.model.AgentRoute;
import com.agenthub.agent.domain.model.AgentRuntimeConfig;
import com.agenthub.runtime.domain.model.ParticipantView;
import com.agenthub.runtime.domain.model.TrialTurn;
import com.agenthub.runtime.domain.service.TrialProgress;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 路由后串行的收口分叉。所属域：runtime。
 *
 * <p>未开本轮计划仍走原来的终答；开了本轮计划就不再调终答模型，成功时只出一次平台汇总。
 */
class RouterThenSequenceClosingTest {

    private AnswerAggregator answers;
    private RouterThenSequenceTopology topology;
    private TrialProgress progress;

    @BeforeEach
    void setUp() {
        answers = mock(AnswerAggregator.class);
        progress = mock(TrialProgress.class);
        topology = new RouterThenSequenceTopology(
                mock(RouterCandidateLoader.class),
                mock(ChildRunner.class),
                answers,
                mock(RouterOutcomeAssembler.class),
                source -> source,
                () -> false,
                mock(RouterThenSequenceTopology.OrderedChooser.class));
        RoundPlanClosing.beginRequest();
    }

    @AfterEach
    void tearDown() {
        RoundPlanClosing.clearRequest();
    }

    @Test
    void withoutRoundPlanStillUsesFinishAnswer() {
        TrialTurn turn = new TrialTurn();
        turn.setAssistantText("拼接稿");
        when(answers.finishAnswer(any(), any(), any(), any(), any(), any(), any(),
                anyLong(), anyLong(), anyLong(), any(), any(), any()))
                .thenReturn(new AggregateOutcome(turn, List.of(), null, -1));

        AggregateOutcome out = topology.finishSerial(null, "旧方案", List.of(), List.of(), List.of(),
                null, null, null, null, "问", 1L, 2L, 3L, progress, null, null);

        assertEquals("拼接稿", out.turn().getAssistantText());
        assertFalse(out.turn().isAssistantSuppressed());
        assertNull(out.conclusionName());
        verify(answers).finishAnswer(any(), any(), any(), any(), any(), any(), any(),
                anyLong(), anyLong(), anyLong(), any(), any(), any());
        assertTrue(RoundPlanClosing.drain().isEmpty());
    }

    @Test
    void roundPlanSkipsFinishAnswerAndEmitsOnce() {
        RoutedIntent impl = intent("game_implement", "游戏实现", "按规则写代码");
        List<RoutedIntent> roster = List.of(impl);
        ChildOutcome outcome = done(impl, "已写好");
        SchemeRoundPlanTracker tracker = SchemeRoundPlanTracker.start(3L, 0, "", "1", roster, progress);
        tracker.finish(List.of(outcome));

        AggregateOutcome first = topology.finishSerial(tracker, "游戏研发团队", roster, List.of(outcome),
                List.of(outcome), null, null, null, null, "问", 1L, 2L, 3L, progress, null, null);
        AggregateOutcome second = topology.finishSerial(tracker, "游戏研发团队", roster, List.of(outcome),
                List.of(outcome), null, null, null, null, "问", 1L, 2L, 3L, progress, null, null);

        assertTrue(first.turn().isAssistantSuppressed());
        assertEquals("", first.turn().getAssistantText());
        assertNull(first.conclusionName());
        assertTrue(second.turn().isAssistantSuppressed());
        verify(answers, never()).finishAnswer(any(), any(), any(), any(), any(), any(), any(),
                anyLong(), anyLong(), anyLong(), any(), any(), any());
        verify(progress, times(1)).assistant(anyString());
        List<RoundPlanClosing.Document> docs = RoundPlanClosing.drain();
        assertEquals(1, docs.size());
        assertTrue(docs.get(0).text().contains("游戏实现：已写好"));
        assertFalse(docs.get(0).text().contains("方案主"));
        // 开关未打开：收口只有平台拼接与产物，没有综述正文，也没有综述思考
        assertFalse(docs.get(0).bodyJson().contains("modelSummary"), docs.get(0).bodyJson());
        assertFalse(docs.get(0).bodyJson().contains("modelThinking"), docs.get(0).bodyJson());
        // 开关未打开：一次综述模型调用都不该发生
        verify(answers, never()).summarizeRoundClosing(any(), any(), anyString(), anyLong(), anyLong(), anyLong());
    }

    @Test
    void modelSummarySwitchOnKeepsClosingAndAppendsSummary() {
        RoutedIntent impl = intent("game_implement", "游戏实现", "按规则写代码");
        List<RoutedIntent> roster = List.of(impl);
        ChildOutcome outcome = done(impl, "已写好");
        SchemeRoundPlanTracker tracker = SchemeRoundPlanTracker.start(3L, 0, "", "1", roster, progress);
        tracker.finish(List.of(outcome));
        when(answers.summarizeRoundClosing(any(), any(), anyString(), anyLong(), anyLong(), anyLong()))
                .thenReturn(Optional.of(new AnswerAggregator.RoundSummary(
                        "本轮已完成实现，检查通过。", "先看结论，再写综述。")));

        AgentRuntimeConfig runtime = new AgentRuntimeConfig();
        runtime.setMaModelSummaryEnabled(true);
        topology.finishSerial(tracker, "游戏研发团队", roster, List.of(outcome), List.of(outcome),
                null, null, null, runtime, "问", 1L, 2L, 3L, progress, null, null);

        // 综述返回之前不推平台拼接；返回之后只推带综述的那一张
        ArgumentCaptor<String> pushed = ArgumentCaptor.forClass(String.class);
        InOrder order = inOrder(answers, progress);
        order.verify(answers).summarizeRoundClosing(any(), any(), anyString(), anyLong(), anyLong(), anyLong());
        order.verify(progress).assistant(pushed.capture());
        verify(progress, times(1)).assistant(anyString());
        verify(progress, never()).assistantRetracted(anyString());
        assertTrue(pushed.getValue().contains("\"modelSummary\":\"本轮已完成实现，检查通过。\""));
        assertTrue(pushed.getValue().contains("\"modelThinking\":\"先看结论，再写综述。\""));
        List<RoundPlanClosing.Document> docs = RoundPlanClosing.drain();
        assertEquals(1, docs.size());
        assertTrue(docs.get(0).bodyJson().contains("\"roundClosing\":true"), docs.get(0).bodyJson());
        assertTrue(docs.get(0).bodyJson().contains("\"modelSummary\":\"本轮已完成实现，检查通过。\""),
                docs.get(0).bodyJson());
        assertTrue(docs.get(0).bodyJson().contains("\"modelThinking\":\"先看结论，再写综述。\""),
                docs.get(0).bodyJson());
        // 平台拼接仍留在 JSON / text 里：降级与旧读取路径还要用
        assertTrue(docs.get(0).bodyJson().contains("\"text\""), docs.get(0).bodyJson());
        assertTrue(docs.get(0).text().contains("游戏实现：已写好"));
        // 直播推出的那一帧就是落库的最终那一份
        assertEquals(docs.get(0).bodyJson(), pushed.getValue());
    }

    @Test
    void modelSummaryWithoutThinkingStillKeepsTheCard() {
        RoutedIntent impl = intent("game_implement", "游戏实现", "按规则写代码");
        List<RoutedIntent> roster = List.of(impl);
        ChildOutcome outcome = done(impl, "已写好");
        SchemeRoundPlanTracker tracker = SchemeRoundPlanTracker.start(3L, 0, "", "1", roster, progress);
        tracker.finish(List.of(outcome));
        // 这次调用没有思考文本：综述照挂，但不写 modelThinking，前端因此不画空折叠
        when(answers.summarizeRoundClosing(any(), any(), anyString(), anyLong(), anyLong(), anyLong()))
                .thenReturn(Optional.of(new AnswerAggregator.RoundSummary("本轮已完成实现。", "")));

        AgentRuntimeConfig runtime = new AgentRuntimeConfig();
        runtime.setMaModelSummaryEnabled(true);
        topology.finishSerial(tracker, "游戏研发团队", roster, List.of(outcome), List.of(outcome),
                null, null, null, runtime, "问", 1L, 2L, 3L, progress, null, null);

        ArgumentCaptor<String> pushed = ArgumentCaptor.forClass(String.class);
        InOrder order = inOrder(answers, progress);
        order.verify(answers).summarizeRoundClosing(any(), any(), anyString(), anyLong(), anyLong(), anyLong());
        order.verify(progress).assistant(pushed.capture());
        verify(progress, times(1)).assistant(anyString());
        verify(progress, never()).assistantRetracted(anyString());
        List<RoundPlanClosing.Document> docs = RoundPlanClosing.drain();
        assertEquals(1, docs.size());
        assertTrue(docs.get(0).bodyJson().contains("\"modelSummary\":\"本轮已完成实现。\""),
                docs.get(0).bodyJson());
        assertFalse(docs.get(0).bodyJson().contains("modelThinking"), docs.get(0).bodyJson());
        assertFalse(pushed.getValue().contains("modelThinking"), pushed.getValue());
        assertTrue(docs.get(0).text().contains("游戏实现：已写好"));
        assertEquals(docs.get(0).bodyJson(), pushed.getValue());
    }

    @Test
    void modelSummaryFailureStillKeepsPlatformClosing() {
        RoutedIntent impl = intent("game_implement", "游戏实现", "按规则写代码");
        List<RoutedIntent> roster = List.of(impl);
        ChildOutcome outcome = done(impl, "已写好");
        SchemeRoundPlanTracker tracker = SchemeRoundPlanTracker.start(3L, 0, "", "1", roster, progress);
        tracker.finish(List.of(outcome));
        // 综述失败 / 模型空回复：聚合器按降级返回空，整轮仍是成功收口
        when(answers.summarizeRoundClosing(any(), any(), anyString(), anyLong(), anyLong(), anyLong()))
                .thenReturn(Optional.empty());

        AgentRuntimeConfig runtime = new AgentRuntimeConfig();
        runtime.setMaModelSummaryEnabled(true);
        topology.finishSerial(tracker, "游戏研发团队", roster, List.of(outcome), List.of(outcome),
                null, null, null, runtime, "问", 1L, 2L, 3L, progress, null, null);

        // 综述先返回空，之后才推平台拼接；不能在调用综述之前就把拼接推出去
        ArgumentCaptor<String> pushed = ArgumentCaptor.forClass(String.class);
        InOrder order = inOrder(answers, progress);
        order.verify(answers).summarizeRoundClosing(any(), any(), anyString(), anyLong(), anyLong(), anyLong());
        order.verify(progress).assistant(pushed.capture());
        verify(progress, times(1)).assistant(anyString());
        verify(progress, never()).assistantRetracted(anyString());
        List<RoundPlanClosing.Document> docs = RoundPlanClosing.drain();
        assertEquals(1, docs.size());
        assertFalse(docs.get(0).bodyJson().contains("modelSummary"), docs.get(0).bodyJson());
        assertFalse(docs.get(0).bodyJson().contains("modelThinking"), docs.get(0).bodyJson());
        assertFalse(pushed.getValue().contains("modelSummary"), pushed.getValue());
        assertTrue(docs.get(0).text().contains("游戏实现：已写好"));
        assertEquals(docs.get(0).bodyJson(), pushed.getValue());
    }

    @Test
    void modelSummarySwitchOffPushesPlatformClosingWithoutWaiting() {
        RoutedIntent impl = intent("game_implement", "游戏实现", "按规则写代码");
        List<RoutedIntent> roster = List.of(impl);
        ChildOutcome outcome = done(impl, "已写好");
        SchemeRoundPlanTracker tracker = SchemeRoundPlanTracker.start(3L, 0, "", "1", roster, progress);
        tracker.finish(List.of(outcome));

        AgentRuntimeConfig runtime = new AgentRuntimeConfig();
        runtime.setMaModelSummaryEnabled(false);
        topology.finishSerial(tracker, "游戏研发团队", roster, List.of(outcome), List.of(outcome),
                null, null, null, runtime, "问", 1L, 2L, 3L, progress, null, null);

        verify(progress, times(1)).assistant(anyString());
        verify(answers, never()).summarizeRoundClosing(any(), any(), anyString(), anyLong(), anyLong(), anyLong());
        verify(progress, never()).assistantRetracted(anyString());
        List<RoundPlanClosing.Document> docs = RoundPlanClosing.drain();
        assertEquals(1, docs.size());
        assertFalse(docs.get(0).bodyJson().contains("modelSummary"), docs.get(0).bodyJson());
        assertTrue(docs.get(0).text().contains("游戏实现：已写好"));
    }

    @Test
    void modelSummaryJsonCarriesThinkingAndKeepsPlatformFields() {
        String body = "{\"roundClosing\":true,\"planId\":\"p1\",\"text\":\"游戏实现：已写好\","
                + "\"lanes\":[],\"artifacts\":[]}";

        String withThinking = RoundPlanClosing.withModelSummary(body, "本轮已完成。", "先核对结论。");
        assertTrue(withThinking.contains("\"modelSummary\":\"本轮已完成。\""), withThinking);
        assertTrue(withThinking.contains("\"modelThinking\":\"先核对结论。\""), withThinking);
        // 平台字段与产物仍在：降级与旧读取路径还要用
        assertTrue(withThinking.contains("\"text\":\"游戏实现：已写好\""), withThinking);
        assertTrue(withThinking.contains("\"roundClosing\":true"), withThinking);

        // 没有思考文本时不写该字段，前端不会画空折叠
        String withoutThinking = RoundPlanClosing.withModelSummary(body, "本轮已完成。", "");
        assertFalse(withoutThinking.contains("modelThinking"), withoutThinking);
    }

    private static RoutedIntent intent(String key, String name, String description) {
        AgentRoute route = new AgentRoute();
        route.setRouteKey(key);
        AgentDef agent = new AgentDef();
        agent.setName(name);
        agent.setDescription(description);
        return new RoutedIntent(new Candidate(route, agent), "做一局井字棋", "判定", null);
    }

    private static ChildOutcome done(RoutedIntent intent, String conclusion) {
        TrialTurn turn = new TrialTurn();
        turn.setMemberConclusion(conclusion);
        turn.setAssistantText("全文不进汇总");
        return ChildOutcome.ok(intent, List.of(), turn)
                .withParticipant(ParticipantView.agent("p-impl", "游戏实现", "game_implement", 0));
    }
}
