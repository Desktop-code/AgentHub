package com.agenthub.runtime.application;

import com.agenthub.agent.application.ReceptionSchemeResolver;
import com.agenthub.agent.domain.repository.AgentDefRepository;
import com.agenthub.runtime.application.router.MaWaitStopJudge;
import com.agenthub.runtime.domain.model.AgentChoice;
import com.agenthub.runtime.domain.model.EventType;
import com.agenthub.runtime.domain.model.MaPauseSnapshot;
import com.agenthub.runtime.domain.model.RunEvent;
import com.agenthub.runtime.domain.model.RunSession;
import com.agenthub.runtime.domain.repository.MaRunWaitRepository;
import com.agenthub.runtime.domain.repository.RunEventRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 方案停等：回执之后补上的内容要落成 USER，第一句回执原文不能被改写。所属域：runtime。
 *
 * <p>不起服务，不出站模型。
 */
class MaReplyResumerBroughtContentTest {

    private MaReplyResumer resumer;
    private TrialEventWriter writer;
    private RunSession session;

    @BeforeEach
    void setUp() {
        writer = mock(TrialEventWriter.class);
        when(writer.append(anyLong(), anyInt(), any(), anyString(), nullable(String.class),
                nullable(Integer.class), nullable(Integer.class)))
                .thenAnswer(invocation -> event(invocation.getArgument(1), invocation.getArgument(2),
                        invocation.getArgument(3), invocation.getArgument(4)));
        when(writer.append(anyLong(), anyInt(), any(), anyString(),
                nullable(Integer.class), nullable(Integer.class)))
                .thenAnswer(invocation -> event(invocation.getArgument(1), invocation.getArgument(2),
                        invocation.getArgument(3), invocation.getArgument(3)));

        MaRunWaitRepository waits = mock(MaRunWaitRepository.class);
        when(waits.markDone(anyLong())).thenReturn(true);
        RunEventRepository events = mock(RunEventRepository.class);
        when(events.nextSeq(anyLong())).thenReturn(20);
        MaTrialSpecLoader specs = mock(MaTrialSpecLoader.class);
        when(specs.requireForWorkbench(anyLong()))
                .thenThrow(new IllegalStateException("方案已停用或删除"));

        resumer = new MaReplyResumer(waits, writer, events, mock(RouterTrialExecutor.class),
                specs, mock(AgentDefRepository.class), mock(ReceptionSchemeResolver.class),
                mock(MaWaitStopJudge.class));

        session = new RunSession();
        session.setId(51L);
        session.setUserId(7L);
    }

    /** 自填留下回执后，补上的内容先落 USER，回执仍是原来的承诺。 */
    @Test
    void typedReceiptThenContentPersistsUserAndKeepsFirstReceipt() {
        MaPauseSnapshot state = promisedState("语言我下一条再告诉你");

        MaReplyResumer.Resumed resumed = resumer.resumeWaiting(session, state, "用 Python 写", null)
                .orElseThrow();

        RunEvent user = resumed.events().stream()
                .filter(item -> EventType.USER.code().equals(item.getEventType()))
                .findFirst()
                .orElseThrow();
        assertEquals("用 Python 写", user.getContentText());
        RunEvent receipt = resumed.events().stream()
                .filter(item -> EventType.CHOICE.code().equals(item.getEventType()))
                .findFirst()
                .orElseThrow();
        assertTrue(receipt.getContentText().contains("语言我下一条再告诉你"), receipt.getContentText());
        assertFalse(receipt.getContentText().contains("用 Python 写"), receipt.getContentText());
        assertFalse(receipt.getContentText().contains("\"waiting\":true"), receipt.getContentText());
    }

    /** 点选留下回执后，同样把补上的内容落成 USER，第一句回执不被第二句覆盖。 */
    @Test
    void clickedReceiptThenContentPersistsUserAndKeepsFirstReceipt() {
        MaPauseSnapshot state = promisedState("下一条再给");

        MaReplyResumer.Resumed resumed = resumer.resumeWaiting(session, state, "材料在这里", null)
                .orElseThrow();

        RunEvent user = resumed.events().stream()
                .filter(item -> EventType.USER.code().equals(item.getEventType()))
                .findFirst()
                .orElseThrow();
        assertEquals("材料在这里", user.getContentText());
        RunEvent receipt = resumed.events().stream()
                .filter(item -> EventType.CHOICE.code().equals(item.getEventType()))
                .findFirst()
                .orElseThrow();
        assertTrue(receipt.getContentText().contains("下一条再给"), receipt.getContentText());
        assertFalse(receipt.getContentText().contains("材料在这里"), receipt.getContentText());
    }

    /** @return 已写下「下一条」回执、仍在等待补内容的快照 */
    private static MaPauseSnapshot promisedState(String receipt) {
        MaPauseSnapshot state = new MaPauseSnapshot();
        state.setSessionId(51L);
        state.setMaDefId(9L);
        state.setSchemeName("游戏研发团队");
        state.setDepth(1);
        state.setParentKey("game_team");
        state.setChoice(AgentChoice.of("用哪种语言实现？",
                List.of(new AgentChoice.Option("py", "Python"),
                        new AgentChoice.Option("js", "JavaScript")))
                .repliedAwaitingContent(receipt));
        return state;
    }

    /** 最小事件替身：序号、类型、摘要与正文都取自调用参数。 */
    private static RunEvent event(int seq, EventType type, String summary, String content) {
        RunEvent event = new RunEvent();
        event.setSessionId(51L);
        event.setSeq(seq);
        event.setEventType(type.code());
        event.setSummary(summary);
        event.setContentText(content);
        return event;
    }
}
