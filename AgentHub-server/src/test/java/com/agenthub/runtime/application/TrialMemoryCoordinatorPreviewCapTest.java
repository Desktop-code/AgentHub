package com.agenthub.runtime.application;

import com.agenthub.memory.application.ContextWindowFacade;
import com.agenthub.memory.application.ExplicitMemoryExtractor;
import com.agenthub.memory.application.LongExtractService;
import com.agenthub.memory.application.MemoryPolicyAppService;
import com.agenthub.memory.application.MemoryRecallFacade;
import com.agenthub.memory.application.RollingSummaryService;
import com.agenthub.memory.domain.model.ContextTurn;
import com.agenthub.memory.domain.model.MemoryPolicy;
import com.agenthub.memory.domain.model.WindowState;
import com.agenthub.memory.domain.service.ContextWindowStore;
import com.agenthub.memory.domain.service.SessionTurnSource;
import com.agenthub.runtime.application.router.SchemeSessionFacts;
import com.agenthub.runtime.domain.model.RunSession;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 方案会话只读前文上限。所属域：runtime。
 *
 * <p>验收：连续多轮后【最近对话】有上限；超限用已有摘要或收口结论代替旧轮；
 * 不写窗口、不调滚动摘要模型。单 Agent 的 prepareUser 不在本测范围。
 */
@ExtendWith(MockitoExtension.class)
class TrialMemoryCoordinatorPreviewCapTest {

    @Mock
    private MemoryPolicyAppService policies;
    @Mock
    private ContextWindowStore store;
    @Mock
    private SessionTurnSource events;
    @Mock
    private RollingSummaryService summaries;
    @Mock
    private MemoryRecallFacade recall;
    @Mock
    private LongExtractService extracts;
    @Mock
    private ExplicitMemoryExtractor explicitMemory;
    @Mock
    private SchemeSessionFacts schemeFacts;

    private ContextWindowFacade windows;
    private TrialMemoryCoordinator memory;

    @BeforeEach
    void setUp() {
        windows = new ContextWindowFacade(store, events, summaries);
        memory = new TrialMemoryCoordinator(policies, windows, recall, extracts, explicitMemory, events, schemeFacts);
    }

    /**
     * 超过策略轮数后，最早一轮不得再进入【最近对话】；最近一轮问与答仍在。
     */
    @Test
    void previewCapsRecentTurnsAndKeepsLastRound() {
        when(policies.effective(null)).thenReturn(policy(4, 16000));
        when(store.readTurns(9L)).thenReturn(java.util.Optional.empty());
        when(events.replayForModel(9L)).thenReturn(manyRounds());
        when(store.readSummary(9L)).thenReturn("");
        when(schemeFacts.collect(9L)).thenReturn(List.of());

        String preview = memory.previewUser(schemeSession(), "本轮继续");

        assertTrue(preview.contains("【最近对话】"), preview);
        assertFalse(preview.contains("最早那一问"), preview);
        assertTrue(preview.contains("上一轮问技术栈"), preview);
        assertTrue(preview.contains("已按 Vue 交付"), preview);
        assertTrue(preview.contains("【当前用户】\n本轮继续"), preview);
        verify(summaries, never()).shrink(any(), any(), anyLong(), anyLong(), any());
        verify(store, never()).save(anyLong(), any(), any(), anyInt());
        verify(explicitMemory, never()).dispatch(any(), any(), any(), any(), any());
    }

    /**
     * 超限且没有已有摘要时，用收口结构化结论填摘要段；有结论也不调模型。
     */
    @Test
    void overflowUsesClosingFactsWhenSummaryMissing() {
        when(policies.effective(null)).thenReturn(policy(4, 16000));
        when(store.readTurns(9L)).thenReturn(java.util.Optional.empty());
        when(events.replayForModel(9L)).thenReturn(manyRounds());
        when(store.readSummary(9L)).thenReturn("");
        when(schemeFacts.collect(9L)).thenReturn(List.of("成员结论：已完成登录页"));

        String preview = memory.previewUser(schemeSession(), "本轮继续");

        assertTrue(preview.contains("【会话摘要】"), preview);
        assertTrue(preview.contains("成员结论：已完成登录页"), preview);
        assertFalse(preview.contains("最早那一问"), preview);
        verify(summaries, never()).shrink(any(), any(), anyLong(), anyLong(), any());
    }

    /**
     * 窗口里已有摘要时直接沿用，不再用收口结论覆盖。
     */
    @Test
    void existingSummaryWinsOverFacts() {
        when(policies.effective(null)).thenReturn(policy(4, 16000));
        when(store.readTurns(9L)).thenReturn(java.util.Optional.empty());
        when(events.replayForModel(9L)).thenReturn(manyRounds());
        when(store.readSummary(9L)).thenReturn("已有滚动摘要：登录页做完了");

        String preview = memory.previewUser(schemeSession(), "本轮继续");

        assertTrue(preview.contains("已有滚动摘要：登录页做完了"), preview);
        verify(schemeFacts, never()).collect(any());
        verify(summaries, never()).shrink(any(), any(), anyLong(), anyLong(), any());
    }

    /**
     * 单 Agent 写窗口路径仍走 onUser，不因方案预览加上限而改掉。
     */
    @Test
    void prepareUserStillWritesSingleAgentWindow() {
        ContextWindowFacade agentWindows = org.mockito.Mockito.mock(ContextWindowFacade.class);
        TrialMemoryCoordinator coordinator = new TrialMemoryCoordinator(
                policies, agentWindows, recall, extracts, explicitMemory, events, schemeFacts);
        MemoryPolicy policy = policy(12, 16000);
        WindowState state = new WindowState();
        state.setTurns(new ArrayList<>(List.of(ContextTurn.of("user", "单 Agent 本轮"))));
        when(policies.effective(4L)).thenReturn(policy);
        when(agentWindows.onUser(policy, 4L, 7L, 3L, "单 Agent 本轮")).thenReturn(state);
        when(recall.shorts(policy, 4L, 3L)).thenReturn(List.of());
        when(agentWindows.renderUser(state, "单 Agent 本轮", List.of())).thenReturn("rendered-single-agent");

        String rendered = coordinator.prepareUser(agentSession(), "单 Agent 本轮");

        assertTrue(rendered.contains("rendered-single-agent"), rendered);
        verify(agentWindows).onUser(policy, 4L, 7L, 3L, "单 Agent 本轮");
        verify(agentWindows, never()).previewWindow(anyLong());
        verify(summaries, never()).shrink(any(), any(), anyLong(), anyLong(), any());
    }

    private static List<ContextTurn> manyRounds() {
        List<ContextTurn> turns = new ArrayList<>();
        turns.add(ContextTurn.of("user", "最早那一问"));
        turns.add(ContextTurn.of("assistant", "最早那一答"));
        turns.add(ContextTurn.of("user", "中间问"));
        turns.add(ContextTurn.of("assistant", "中间答"));
        turns.add(ContextTurn.of("user", "上一轮问技术栈"));
        turns.add(ContextTurn.of("assistant", "已按 Vue 交付"));
        turns.add(ContextTurn.of("user", "本轮继续"));
        return turns;
    }

    private static MemoryPolicy policy(int turns, int chars) {
        MemoryPolicy policy = new MemoryPolicy();
        policy.setCtxMaxTurns(turns);
        policy.setCtxMaxChars(chars);
        return policy;
    }

    private static RunSession schemeSession() {
        RunSession session = new RunSession();
        session.setId(9L);
        session.setUserId(7L);
        session.setMaDefId(2L);
        return session;
    }

    private static RunSession agentSession() {
        RunSession session = new RunSession();
        session.setId(3L);
        session.setAgentId(4L);
        session.setUserId(7L);
        return session;
    }
}
