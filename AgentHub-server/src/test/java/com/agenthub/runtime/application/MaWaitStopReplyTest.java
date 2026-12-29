package com.agenthub.runtime.application;

import com.agenthub.agent.application.ReceptionSchemeResolver;
import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.agent.domain.repository.AgentDefRepository;
import com.agenthub.runtime.application.router.GateReworkPolicy;
import com.agenthub.runtime.application.router.MaWaitStopJudge;
import com.agenthub.runtime.domain.model.AgentChoice;
import com.agenthub.runtime.domain.model.EventType;
import com.agenthub.runtime.domain.model.MaPauseSnapshot;
import com.agenthub.runtime.domain.model.MaRunSpec;
import com.agenthub.runtime.domain.model.RunEvent;
import com.agenthub.runtime.domain.model.RunSession;
import com.agenthub.runtime.domain.repository.MaRunWaitRepository;
import com.agenthub.runtime.domain.repository.RunEventRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 等待卡回复分流（自己打字明确停止 / 按答复继续）与停止收口的事件形状。所属域：runtime 的 application。
 *
 * <p>锁定开场要求：
 * <ul>
 *   <li>点所列选项、点原有「先停在这里」仍走现有逻辑；</li>
 *   <li>自己打字「不做了，停止吧」结束本轮：等待卡收成已答复、方案主一句机械收口、
 *       <b>不写 ERROR</b>、不拉下一位；</li>
 *   <li>规则吃不准才走一次模型；模型失败 / 抛错按答复继续，避免误杀。</li>
 * </ul>
 */
class MaWaitStopReplyTest {

    private MaReplyResumer resumer;
    private MaRunWaitRepository waits;
    private MaWaitStopJudge judge;
    private RunSession session;

    @BeforeEach
    void setUp() {
        TrialEventWriter writer = mock(TrialEventWriter.class);
        // 两个重载都按调用参数回填类型与正文：断言只关心写了哪些帧
        when(writer.append(anyLong(), anyInt(), any(), anyString(), nullable(String.class),
                nullable(Integer.class), nullable(Integer.class)))
                .thenAnswer(invocation -> event(invocation.getArgument(1), invocation.getArgument(2),
                        invocation.getArgument(4)));
        when(writer.append(anyLong(), anyInt(), any(), anyString(),
                nullable(Integer.class), nullable(Integer.class)))
                .thenAnswer(invocation -> event(invocation.getArgument(1), invocation.getArgument(2),
                        invocation.getArgument(3)));

        waits = mock(MaRunWaitRepository.class);
        when(waits.markCancelled(anyLong())).thenReturn(true);
        RunEventRepository events = mock(RunEventRepository.class);
        when(events.nextSeq(anyLong())).thenReturn(10);
        judge = mock(MaWaitStopJudge.class);

        resumer = new MaReplyResumer(waits, writer, events, mock(RouterTrialExecutor.class),
                mock(MaTrialSpecLoader.class), mock(AgentDefRepository.class),
                mock(ReceptionSchemeResolver.class), judge);

        session = new RunSession();
        session.setId(51L);
        session.setUserId(7L);
    }

    /** 自己打字明确停止：已答复 CHOICE + 方案主收口 + 空正文收口帧，且没有 ERROR。 */
    @Test
    void typedStopEndsRoundWithSchemeMainLineNotError() {
        when(waits.findWaiting(51L)).thenReturn(Optional.of(state()));

        Optional<MaReplyResumer.Resumed> stopped = resumer.stopWaitingAsUserStop(51L, 7L, "不做了，停止吧");

        assertTrue(stopped.isPresent());
        List<RunEvent> written = stopped.get().events();
        assertEquals("已按你的意思结束本轮", stopped.get().turn().getAssistantText());
        // 等待卡收成已答复：选项清空、保留用户原话
        RunEvent choice = written.get(0);
        assertEquals(EventType.CHOICE.code(), choice.getEventType());
        assertTrue(choice.getContentText().contains("不做了，停止吧"));
        assertTrue(choice.getContentText().contains("\"options\":[]"));
        // 方案主短交接身份 + 一句机械收口
        RunEvent schemeMain = written.get(1);
        assertEquals(EventType.PARTICIPANT.code(), schemeMain.getEventType());
        assertTrue(schemeMain.getContentText().contains("\"kind\":\"scheme-main\""));
        RunEvent line = written.get(2);
        assertEquals(EventType.ROUTE.code(), line.getEventType());
        assertEquals("已按你的意思结束本轮", line.getContentText());
        // 末尾空正文助手帧让本轮正常收口，不产生第二条可见气泡
        RunEvent close = written.get(written.size() - 1);
        assertEquals(EventType.ASSISTANT.code(), close.getEventType());
        assertTrue(close.getContentText() == null || close.getContentText().isBlank());
        // 用户主动停止不是运行失败
        assertTrue(written.stream().noneMatch(item -> EventType.ERROR.code().equals(item.getEventType())));
    }

    /** 点所列选项且判定认为内容已经在这次选择里：按答复继续，不当作停止。 */
    @Test
    void listedOptionClickKeepsExistingFlow() {
        MaPauseSnapshot state = state();
        state.setChoice(AgentChoice.of("用哪种语言实现？",
                List.of(new AgentChoice.Option("ts", "TypeScript 实现"),
                        new AgentChoice.Option("py", "Python 实现"))));
        when(judge.arrival(nullable(AgentDef.class), nullable(MaRunSpec.class), anyLong(), anyLong(),
                nullable(String.class), anyList(), anyString()))
                .thenReturn(com.agenthub.runtime.application.router.MaWaitStopTexts.AnswerArrival.CONTENT);

        assertEquals(MaReplyResumer.ReplyIntent.ANSWER, resumer.replyIntent(session, state, "ts", ""));
        // 回传文案（前端自填同文案）同样视为点选
        assertEquals(MaReplyResumer.ReplyIntent.ANSWER,
                resumer.replyIntent(session, state, "", "Python 实现"));
    }

    /** 用户明确承诺下一条自己给：停住等那条消息，不把选项文案当成已经送到。 */
    @Test
    void listedOptionWaitsWhenUserPromisesTheNextMessage() {
        MaPauseSnapshot state = state();
        state.setChoice(AgentChoice.of("材料怎么给我？",
                List.of(new AgentChoice.Option("later", "下一条再给"),
                        new AgentChoice.Option("channel", "选一种交付方式"))));
        when(judge.arrival(nullable(AgentDef.class), nullable(MaRunSpec.class), anyLong(), anyLong(),
                nullable(String.class), anyList(), anyString()))
                .thenReturn(com.agenthub.runtime.application.router.MaWaitStopTexts.AnswerArrival.NEXT_MESSAGE);

        assertEquals(MaReplyResumer.ReplyIntent.WAIT, resumer.replyIntent(session, state, "later", ""));
    }

    /** 只选定交付方式：不暂停等用户贴正文，也不把这次选择当成内容已经送到。 */
    @Test
    void listedOptionUsesRoundWhenOnlyTheDeliveryMethodWasChosen() {
        MaPauseSnapshot state = state();
        state.setChoice(AgentChoice.of("材料怎么给我？",
                List.of(new AgentChoice.Option("later", "下一条再给"),
                        new AgentChoice.Option("channel", "选一种交付方式"))));
        when(judge.arrival(nullable(AgentDef.class), nullable(MaRunSpec.class), anyLong(), anyLong(),
                nullable(String.class), anyList(), anyString()))
                .thenReturn(com.agenthub.runtime.application.router.MaWaitStopTexts.AnswerArrival.ROUND);

        assertEquals(MaReplyResumer.ReplyIntent.ROUND, resumer.replyIntent(session, state, "channel", ""));
    }

    /** 内容到达判定抛错：不能降级成已带来内容，必须停住等下一条。 */
    @Test
    void listedOptionWaitsWhenContentJudgeFails() {
        MaPauseSnapshot state = state();
        // 少于两个选项会被整份作废，这里必须给足，才能走到内容到达判定
        state.setChoice(AgentChoice.of("材料怎么给我？",
                List.of(new AgentChoice.Option("later", "下一条再给"),
                        new AgentChoice.Option("now", "这次就带上"))));
        when(judge.arrival(nullable(AgentDef.class), nullable(MaRunSpec.class), anyLong(), anyLong(),
                nullable(String.class), anyList(), anyString()))
                .thenThrow(new IllegalStateException("系统提示词未带平台前缀"));

        assertEquals(MaReplyResumer.ReplyIntent.WAIT, resumer.replyIntent(session, state, "later", ""));
    }

    /** 点选带 CONTENT 标记的选项：直接当内容已到，不再调用到达判定模型。 */
    @Test
    void markedContentOptionSkipsArrivalJudge() {
        MaPauseSnapshot state = state();
        state.setChoice(AgentChoice.of("用哪种语言实现？",
                List.of(new AgentChoice.Option("ts", "TypeScript 实现", AgentChoice.Option.ARRIVAL_CONTENT),
                        new AgentChoice.Option("py", "Python 实现", AgentChoice.Option.ARRIVAL_CONTENT))));

        assertEquals(MaReplyResumer.ReplyIntent.ANSWER, resumer.replyIntent(session, state, "ts", ""));
        verify(judge, never()).arrival(nullable(AgentDef.class), nullable(MaRunSpec.class), anyLong(),
                anyLong(), nullable(String.class), anyList(), anyString());
    }

    /** 点选带 NEXT_MESSAGE 标记的选项：直接停等下一条，不再调用到达判定模型。 */
    @Test
    void markedNextMessageOptionSkipsArrivalJudge() {
        MaPauseSnapshot state = state();
        state.setChoice(AgentChoice.of("材料怎么给我？",
                List.of(new AgentChoice.Option("later", "下一条再给", AgentChoice.Option.ARRIVAL_NEXT_MESSAGE),
                        new AgentChoice.Option("now", "这次就带上", AgentChoice.Option.ARRIVAL_CONTENT))));

        assertEquals(MaReplyResumer.ReplyIntent.WAIT, resumer.replyIntent(session, state, "later", ""));
        verify(judge, never()).arrival(nullable(AgentDef.class), nullable(MaRunSpec.class), anyLong(),
                anyLong(), nullable(String.class), anyList(), anyString());
    }

    /** 点选带 ROUND 标记的选项：直接按只选定交付方式继续，不再调用到达判定模型。 */
    @Test
    void markedRoundOptionSkipsArrivalJudge() {
        MaPauseSnapshot state = state();
        state.setChoice(AgentChoice.of("材料怎么给我？",
                List.of(new AgentChoice.Option("later", "下一条再给", AgentChoice.Option.ARRIVAL_NEXT_MESSAGE),
                        new AgentChoice.Option("channel", "选一种交付方式", AgentChoice.Option.ARRIVAL_ROUND))));

        assertEquals(MaReplyResumer.ReplyIntent.ROUND, resumer.replyIntent(session, state, "channel", ""));
        verify(judge, never()).arrival(nullable(AgentDef.class), nullable(MaRunSpec.class), anyLong(),
                anyLong(), nullable(String.class), anyList(), anyString());
    }

    /**
     * 判定只看结构化标记，不看选项文字。
     *
     * <p>文案写着「下一条再给」，标记却是 CONTENT：必须按标记继续，不能按字样停等。
     */
    @Test
    void arrivalMarkWinsOverOptionLabelText() {
        MaPauseSnapshot state = state();
        state.setChoice(AgentChoice.of("材料怎么给我？",
                List.of(new AgentChoice.Option("later", "下一条再给", AgentChoice.Option.ARRIVAL_CONTENT),
                        new AgentChoice.Option("now", "这次就带上", AgentChoice.Option.ARRIVAL_NEXT_MESSAGE))));

        assertEquals(MaReplyResumer.ReplyIntent.ANSWER, resumer.replyIntent(session, state, "later", ""));
        verify(judge, never()).arrival(nullable(AgentDef.class), nullable(MaRunSpec.class), anyLong(),
                anyLong(), nullable(String.class), anyList(), anyString());
    }

    /** 点选没有语义标记的选项：仍调用模型判定内容是否已到。 */
    @Test
    void unmarkedListedOptionStillCallsArrivalJudge() {
        MaPauseSnapshot state = state();
        state.setChoice(AgentChoice.of("用哪种语言实现？",
                List.of(new AgentChoice.Option("ts", "TypeScript 实现"),
                        new AgentChoice.Option("py", "Python 实现"))));
        when(judge.arrival(nullable(AgentDef.class), nullable(MaRunSpec.class), anyLong(), anyLong(),
                nullable(String.class), anyList(), anyString()))
                .thenReturn(com.agenthub.runtime.application.router.MaWaitStopTexts.AnswerArrival.CONTENT);

        assertEquals(MaReplyResumer.ReplyIntent.ANSWER, resumer.replyIntent(session, state, "ts", "TypeScript 实现"));
        verify(judge).arrival(nullable(AgentDef.class), nullable(MaRunSpec.class), anyLong(),
                anyLong(), nullable(String.class), anyList(), anyString());
    }

    /** 标记认不出时视为没有标记，仍调用模型判定。 */
    @Test
    void unknownArrivalMarkStillCallsArrivalJudge() {
        MaPauseSnapshot state = state();
        state.setChoice(AgentChoice.of("用哪种语言实现？",
                List.of(new AgentChoice.Option("ts", "TypeScript 实现", "MAYBE"),
                        new AgentChoice.Option("py", "Python 实现", "MAYBE"))));
        when(judge.arrival(nullable(AgentDef.class), nullable(MaRunSpec.class), anyLong(), anyLong(),
                nullable(String.class), anyList(), anyString()))
                .thenReturn(com.agenthub.runtime.application.router.MaWaitStopTexts.AnswerArrival.CONTENT);

        assertEquals(MaReplyResumer.ReplyIntent.ANSWER, resumer.replyIntent(session, state, "ts", ""));
        verify(judge).arrival(nullable(AgentDef.class), nullable(MaRunSpec.class), anyLong(),
                anyLong(), nullable(String.class), anyList(), anyString());
    }

    /** 平台自建的重检选项不走内容到达判定，结构化回修仍按原逻辑继续。 */
    @Test
    void platformRetryStillAnswersWithoutContentJudge() {
        MaPauseSnapshot state = state();
        state.setChoice(AgentChoice.of("检查还缺未满足条件，怎么办？",
                List.of(new AgentChoice.Option(GateReworkPolicy.OPTION_RETRY, "让检查重新检查"),
                        new AgentChoice.Option(GateReworkPolicy.OPTION_HOLD, "先停在这里"))));

        assertEquals(MaReplyResumer.ReplyIntent.ANSWER,
                resumer.replyIntent(session, state, GateReworkPolicy.OPTION_RETRY, ""));
        verify(judge, never()).arrival(nullable(AgentDef.class), nullable(MaRunSpec.class), anyLong(),
                anyLong(), nullable(String.class), anyList(), anyString());
    }

    /** 原有「先停在这里」仍走 hold 收口，不升级成「用户自己打字停止」。 */
    @Test
    void holdOptionStillUsesExistingHoldClosure() {
        MaPauseSnapshot state = state();
        state.setChoice(AgentChoice.of("检查还缺未满足条件，怎么办？",
                List.of(new AgentChoice.Option(GateReworkPolicy.OPTION_HOLD, "先停在这里"),
                        new AgentChoice.Option(GateReworkPolicy.OPTION_RETRY, "让检查重新检查"))));

        assertEquals(MaReplyResumer.ReplyIntent.HOLD, resumer.replyIntent(session, state, "hold", ""));
        assertEquals(MaReplyResumer.ReplyIntent.HOLD,
                resumer.replyIntent(session, state, "", "先停在这里"));
    }

    /** 明显是在回答当前问题：直接当答复，连模型都不调。 */
    @Test
    void clearAnswerContinuesWithoutModel() {
        MaPauseSnapshot state = state();
        state.setChoice(AgentChoice.of("要不要加音效？",
                List.of(new AgentChoice.Option("yes", "加音效"),
                        new AgentChoice.Option("no", "不要音效"))));

        assertEquals(MaReplyResumer.ReplyIntent.ANSWER,
                resumer.replyIntent(session, state, "", "用 TypeScript 实现"));
        // 带具体改动的句子不能因为出现「不做」被判成停止
        assertEquals(MaReplyResumer.ReplyIntent.ANSWER,
                resumer.replyIntent(session, state, "", "先不做音效，加悔棋"));
        // 整句都是停用句才结束本轮
        assertEquals(MaReplyResumer.ReplyIntent.STOP,
                resumer.replyIntent(session, state, "", "不做了，停止吧"));
        // 自己打字不走「内容是否已到」判定，即使卡上的选项带了标记
        verify(judge, never()).arrival(nullable(AgentDef.class), nullable(MaRunSpec.class), anyLong(),
                anyLong(), nullable(String.class), anyList(), anyString());
    }

    /**
     * 输入框自填「下一条再给内容」：仍按已经答复继续，不改成等待下一条。
     *
     * <p>点选同一句选项文案才会走 WAIT。自填这句不是已列选项的原文，也不进入停用判定。
     */
    @Test
    void typedNextMessagePromiseStillAnswers() {
        MaPauseSnapshot state = state();
        state.setChoice(AgentChoice.of("材料怎么给我？",
                List.of(new AgentChoice.Option("later", "下一条再给"),
                        new AgentChoice.Option("now", "这次就带上"))));

        assertEquals(MaReplyResumer.ReplyIntent.ANSWER,
                resumer.replyIntent(session, state, "", "下一条再给内容"));
        verify(judge, never()).arrival(nullable(AgentDef.class), nullable(MaRunSpec.class), anyLong(),
                anyLong(), nullable(String.class), anyList(), anyString());
    }

    /** 规则吃不准才走模型；模型判停就结束，判继续 / 抛错都按答复继续。 */
    @Test
    void ambiguousReplyFallsBackToBoundModelAndFailsOpen() {
        MaPauseSnapshot state = state();
        state.setChoice(AgentChoice.of("要不要加音效？",
                List.of(new AgentChoice.Option("yes", "加音效"),
                        new AgentChoice.Option("no", "不要音效"))));
        when(judge.shouldStop(nullable(AgentDef.class), nullable(MaRunSpec.class), anyLong(), anyLong(),
                nullable(String.class), anyList(), anyString())).thenReturn(true);

        assertEquals(MaReplyResumer.ReplyIntent.STOP,
                resumer.replyIntent(session, state, "", "嗯"));

        when(judge.shouldStop(nullable(AgentDef.class), nullable(MaRunSpec.class), anyLong(), anyLong(),
                nullable(String.class), anyList(), anyString())).thenReturn(false);
        assertEquals(MaReplyResumer.ReplyIntent.ANSWER,
                resumer.replyIntent(session, state, "", "嗯"));

        // 模型不可用 / 抛错：按答复继续，不误杀
        when(judge.shouldStop(nullable(AgentDef.class), nullable(MaRunSpec.class), anyLong(), anyLong(),
                nullable(String.class), anyList(), anyString()))
                .thenThrow(new IllegalStateException("model down"));
        assertEquals(MaReplyResumer.ReplyIntent.ANSWER,
                resumer.replyIntent(session, state, "", "嗯"));
    }

    /** 一层嵌套的等待快照：收口身份取方案名，且与方案 id 绑定。 */
    private static MaPauseSnapshot state() {
        MaPauseSnapshot state = new MaPauseSnapshot();
        state.setSessionId(51L);
        state.setMaDefId(9L);
        state.setSchemeName("游戏研发团队");
        state.setDepth(1);
        state.setParentKey("game_team");
        state.setChoice(AgentChoice.of("要不要加音效？",
                List.of(new AgentChoice.Option("yes", "加音效"),
                        new AgentChoice.Option("no", "不要音效"))).awaiting());
        return state;
    }

    /** 最小事件替身：只回填序号、类型与正文，供断言使用。 */
    private static RunEvent event(int seq, EventType type, String content) {
        RunEvent event = new RunEvent();
        event.setSessionId(51L);
        event.setSeq(seq);
        event.setEventType(type.code());
        event.setContentText(content);
        return event;
    }
}
