package com.agenthub.runtime.application.router;

import com.agenthub.runtime.domain.model.EventType;
import com.agenthub.runtime.domain.model.RunEvent;
import com.agenthub.runtime.domain.repository.RunEventRepository;
import com.agenthub.runtime.domain.service.MemberConclusionJson;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 方案主规划用会话事实的窄测。所属域：runtime（方案主规划）。
 *
 * <p>只从已落库事件摘要取已答复询问与成员结论；思考、工具日志、正文摘要都不进规划上下文。
 */
class SchemeSessionFactsTest {

    private final RunEventRepository events = mock(RunEventRepository.class);

    /**
     * CHOICE + 后一条 USER 组成「已答复询问」，结论文本从 memberConclusion 摘要里取。
     */
    @Test
    void collectsAnsweredChoiceAndMemberConclusion() {
        when(events.listSummariesBySessionId(9L)).thenReturn(List.of(
                event(EventType.CHOICE, "这局井字棋你想用哪种语言实现？"),
                event(EventType.USER, "HTML/CSS/JavaScript 单页"),
                event(EventType.ASSISTANT, MemberConclusionJson.summary("已实现井字棋主流程")),
                event(EventType.ASSISTANT, "这是一段普通截断正文，不应进规划事实")));

        List<String> facts = new SchemeSessionFacts(events).collect(9L);

        assertEquals(2, facts.size(), facts.toString());
        assertTrue(facts.get(0).contains("已答复询问"), facts.get(0));
        assertTrue(facts.get(0).contains("HTML/CSS/JavaScript 单页"), facts.get(0));
        assertTrue(facts.get(1).contains("已实现井字棋主流程"), facts.get(1));
        assertFalse(facts.stream().anyMatch(f -> f.contains("普通截断正文")), facts.toString());
    }

    /**
     * 没有用户答复的询问不构成事实；事件类型为空也不应把整行塞进上下文。
     */
    @Test
    void ignoresUnansweredChoiceAndBlankRows() {
        when(events.listSummariesBySessionId(10L)).thenReturn(java.util.Arrays.asList(
                event(EventType.CHOICE, "还没回答的问题"),
                event(null, "无类型的摘要"),
                null));

        assertTrue(new SchemeSessionFacts(events).collect(10L).isEmpty());
    }

    /**
     * 事实条数有硬上限，超出部分截断并保持顺序。
     */
    @Test
    void capsFactCount() {
        List<RunEvent> rows = new ArrayList<>();
        for (int i = 0; i < SchemeSessionFacts.MAX_ITEMS + 5; i++) {
            rows.add(event(EventType.CHOICE, "问题" + i));
            rows.add(event(EventType.USER, "答复" + i));
        }
        when(events.listSummariesBySessionId(11L)).thenReturn(rows);

        List<String> facts = new SchemeSessionFacts(events).collect(11L);

        assertEquals(SchemeSessionFacts.MAX_ITEMS, facts.size());
        assertTrue(facts.get(0).contains("问题0"), facts.get(0));
        assertFalse(facts.stream().anyMatch(f -> f.contains("问题" + SchemeSessionFacts.MAX_ITEMS)),
                facts.toString());
    }

    /**
     * 单条事实超长时截断，避免把一段成员正文灌进规划。
     */
    @Test
    void clipsSingleFact() {
        when(events.listSummariesBySessionId(12L)).thenReturn(List.of(
                event(EventType.CHOICE, "实现语言？"),
                event(EventType.USER, "HTML".repeat(120))));

        List<String> facts = new SchemeSessionFacts(events).collect(12L);

        assertEquals(1, facts.size());
        assertTrue(facts.get(0).length() <= SchemeSessionFacts.MAX_ITEM_CHARS, facts.get(0));
        assertTrue(facts.get(0).endsWith("…"), facts.get(0));
    }

    /**
     * 读事实只是规划增强，仓储异常不能把本轮主链拖死。
     */
    @Test
    void returnsEmptyWhenRepositoryFails() {
        when(events.listSummariesBySessionId(13L)).thenThrow(new IllegalStateException("db down"));

        assertTrue(new SchemeSessionFacts(events).collect(13L).isEmpty());
    }

    /**
     * @param sessionId 会话主键为空时不查库
     */
    @Test
    void skipsNullSession() {
        assertTrue(new SchemeSessionFacts(events).collect(null).isEmpty());
    }

    /**
     * 造一条事件行。
     *
     * @param type    事件类型；可空
     * @param summary 摘要
     * @return 事件
     */
    private static RunEvent event(EventType type, String summary) {
        RunEvent row = new RunEvent();
        row.setSessionId(1L);
        row.setEventType(type == null ? null : type.code());
        row.setSummary(summary);
        return row;
    }
}
