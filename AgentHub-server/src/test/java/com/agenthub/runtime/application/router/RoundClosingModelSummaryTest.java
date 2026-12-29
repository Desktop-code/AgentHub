package com.agenthub.runtime.application.router;

import com.agenthub.agent.domain.model.AgentRuntimeConfig;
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
 * 收口后挂模型综述的共用实现。所属域：runtime。
 *
 * <p>钉住开关关闭、综述成功、综述没有挂上三种情况：首跑和续跑都走这一处，结果与拆前相同。
 */
class RoundClosingModelSummaryTest {

    private AnswerAggregator answers;
    private TrialProgress progress;

    @BeforeEach
    void setUp() {
        answers = mock(AnswerAggregator.class);
        progress = mock(TrialProgress.class);
        RoundPlanClosing.beginRequest();
    }

    @AfterEach
    void tearDown() {
        RoundPlanClosing.clearRequest();
    }

    /** 开关关闭：不调综述模型，也不再推一帧。平台拼接已在 emit 时推过。 */
    @Test
    void switchOffDoesNotCallSummary() {
        RoundPlanClosing.Document closing = heldClosing();
        AgentRuntimeConfig runtime = new AgentRuntimeConfig();
        runtime.setMaModelSummaryEnabled(false);

        RoundClosingModelSummary.append(answers, closing, null, null, runtime, 1L, 2L, deadline(), progress);

        verify(answers, never()).summarizeRoundClosing(any(), any(), anyString(), anyLong(), anyLong(), anyLong());
        verify(progress, never()).assistant(anyString());
        List<RoundPlanClosing.Document> docs = RoundPlanClosing.drain();
        assertEquals(1, docs.size());
        assertFalse(docs.get(0).bodyJson().contains("modelSummary"), docs.get(0).bodyJson());
    }

    /** 综述成功：先调综述，再只推带综述的那一张。 */
    @Test
    void successAttachesSummaryThenPublishesOnce() {
        RoundPlanClosing.Document closing = heldClosing();
        AgentRuntimeConfig runtime = new AgentRuntimeConfig();
        runtime.setMaModelSummaryEnabled(true);
        when(answers.summarizeRoundClosing(any(), any(), anyString(), anyLong(), anyLong(), anyLong()))
                .thenReturn(Optional.of(new AnswerAggregator.RoundSummary(
                        "本轮已完成实现，检查通过。", "先看结论，再写综述。")));

        RoundClosingModelSummary.append(answers, closing, null, null, runtime, 1L, 2L, deadline(), progress);

        ArgumentCaptor<String> pushed = ArgumentCaptor.forClass(String.class);
        InOrder order = inOrder(answers, progress);
        order.verify(answers).summarizeRoundClosing(any(), any(), anyString(), anyLong(), anyLong(), anyLong());
        order.verify(progress).assistant(pushed.capture());
        verify(progress, times(1)).assistant(anyString());
        assertTrue(pushed.getValue().contains("\"modelSummary\":\"本轮已完成实现，检查通过。\""));
        assertTrue(pushed.getValue().contains("\"modelThinking\":\"先看结论，再写综述。\""));
        List<RoundPlanClosing.Document> docs = RoundPlanClosing.drain();
        assertEquals(1, docs.size());
        assertEquals(docs.get(0).bodyJson(), pushed.getValue());
    }

    /** 综述没有挂上：综述返回空之后才推平台拼接。 */
    @Test
    void missingSummaryPublishesHeldPlatformClosing() {
        RoundPlanClosing.Document closing = heldClosing();
        AgentRuntimeConfig runtime = new AgentRuntimeConfig();
        runtime.setMaModelSummaryEnabled(true);
        when(answers.summarizeRoundClosing(any(), any(), anyString(), anyLong(), anyLong(), anyLong()))
                .thenReturn(Optional.empty());

        RoundClosingModelSummary.append(answers, closing, null, null, runtime, 1L, 2L, deadline(), progress);

        ArgumentCaptor<String> pushed = ArgumentCaptor.forClass(String.class);
        InOrder order = inOrder(answers, progress);
        order.verify(answers).summarizeRoundClosing(any(), any(), anyString(), anyLong(), anyLong(), anyLong());
        order.verify(progress).assistant(pushed.capture());
        verify(progress, times(1)).assistant(anyString());
        assertFalse(pushed.getValue().contains("modelSummary"), pushed.getValue());
        List<RoundPlanClosing.Document> docs = RoundPlanClosing.drain();
        assertEquals(1, docs.size());
        assertFalse(docs.get(0).bodyJson().contains("modelSummary"), docs.get(0).bodyJson());
        assertEquals(docs.get(0).bodyJson(), pushed.getValue());
    }

    /**
     * 造一份开关打开时压住未推的平台收口。
     *
     * @return 已记入待落库槽、尚未推直播的收口
     */
    private RoundPlanClosing.Document heldClosing() {
        com.agenthub.agent.domain.model.AgentRoute route = new com.agenthub.agent.domain.model.AgentRoute();
        route.setRouteKey("game_implement");
        com.agenthub.agent.domain.model.AgentDef agent = new com.agenthub.agent.domain.model.AgentDef();
        agent.setName("游戏实现");
        RoutedIntent impl = new RoutedIntent(new Candidate(route, agent), "按规则写代码", "", null);
        com.agenthub.runtime.domain.model.TrialTurn turn = new com.agenthub.runtime.domain.model.TrialTurn();
        turn.setMemberConclusion("已写好");
        turn.setAssistantText("全文不进汇总");
        ChildOutcome outcome = ChildOutcome.ok(impl, List.of(), turn)
                .withParticipant(com.agenthub.runtime.domain.model.ParticipantView.agent(
                        "p-impl", "游戏实现", "game_implement", 0));
        SchemeRoundPlanTracker tracker = SchemeRoundPlanTracker.start(3L, 0, "", "1", List.of(impl), progress);
        tracker.finish(List.of(outcome));
        return RoundPlanClosing.emit(tracker, "游戏研发团队",
                RoundPlanClosing.fromIntents(List.of(impl), List.of(outcome)), progress, false);
    }

    /** @return 足够一次综述的父墙钟 */
    private static long deadline() {
        return System.nanoTime() + 30_000_000_000L;
    }
}
