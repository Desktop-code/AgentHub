package com.agenthub.runtime.domain.service;

import com.agenthub.memory.domain.model.ContextTurn;
import com.agenthub.memory.domain.model.WindowState;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 方案会话只读窗口裁剪。所属域：runtime。
 * 验收：超出策略轮数后旧轮不再留下；最近一轮用户问和其后答复必须还在。
 */
class SchemeHistoryWindowTest {

    /**
     * 未超限时原样保留，不误裁短会话。
     */
    @Test
    void keepsAllTurnsWhenUnderCap() {
        WindowState state = window(
                turn("user", "第一问"),
                turn("assistant", "第一答"),
                turn("user", "本轮"));

        SchemeHistoryWindow.Result result = SchemeHistoryWindow.cap(state, "本轮", 12, 16000);

        assertFalse(result.overflow());
        assertEquals(3, result.state().getTurns().size());
    }

    /**
     * 连续多轮后只留尾巴；最早那一问不得再出现。
     */
    @Test
    void dropsOldestTurnsWhenOverTurnCap() {
        WindowState state = new WindowState();
        List<ContextTurn> turns = new ArrayList<>();
        for (int i = 1; i <= 8; i++) {
            turns.add(turn("user", "问" + i));
            turns.add(turn("assistant", "答" + i));
        }
        turns.add(turn("user", "本轮"));
        state.setTurns(turns);

        SchemeHistoryWindow.Result result = SchemeHistoryWindow.cap(state, "本轮", 6, 16000);

        assertTrue(result.overflow());
        String rendered = join(result.state().getTurns());
        assertFalse(rendered.contains("问1"), rendered);
        assertTrue(rendered.contains("问8"), rendered);
        assertTrue(rendered.contains("答8"), rendered);
        assertTrue(rendered.contains("本轮"), rendered);
    }

    /**
     * 一轮里成员答复很多时，条数尾巴可能不含上一问；必须把上一问补回来。
     */
    @Test
    void keepsLastUserQuestionWhenAssistantsOverflow() {
        WindowState state = new WindowState();
        List<ContextTurn> turns = new ArrayList<>();
        turns.add(turn("user", "上一轮问技术栈"));
        for (int i = 1; i <= 10; i++) {
            turns.add(turn("assistant", "成员答复" + i));
        }
        turns.add(turn("user", "本轮选1"));
        state.setTurns(turns);

        SchemeHistoryWindow.Result result = SchemeHistoryWindow.cap(state, "本轮选1", 4, 16000);

        String rendered = join(result.state().getTurns());
        assertTrue(rendered.contains("上一轮问技术栈"), rendered);
        assertTrue(rendered.contains("成员答复10"), rendered);
        assertTrue(rendered.contains("本轮选1"), rendered);
    }

    private static WindowState window(ContextTurn... turns) {
        WindowState state = new WindowState();
        state.setTurns(new ArrayList<>(List.of(turns)));
        return state;
    }

    private static ContextTurn turn(String role, String text) {
        return ContextTurn.of(role, text);
    }

    private static String join(List<ContextTurn> turns) {
        StringBuilder text = new StringBuilder();
        for (ContextTurn turn : turns) {
            text.append(turn.getText()).append('\n');
        }
        return text.toString();
    }
}
