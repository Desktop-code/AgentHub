package com.agenthub.runtime.application.router;

import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.agent.domain.model.AgentRoute;
import com.agenthub.runtime.domain.model.ParticipantView;
import com.agenthub.runtime.domain.model.TrialTurn;
import com.agenthub.runtime.domain.service.TrialProgress;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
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
